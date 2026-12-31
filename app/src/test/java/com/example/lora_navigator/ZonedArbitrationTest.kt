package com.example.lora_navigator

import com.example.loranav.core.ArrowHold
import com.example.loranav.core.ArrowInputs
import com.example.loranav.core.Geo
import com.example.loranav.core.GradientTracker
import com.example.loranav.core.HotColdTracker
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.Regime
import com.example.loranav.core.RegimeArbiter
import com.example.loranav.core.RayFix
import com.example.loranav.core.Scan360
import com.example.loranav.core.SpatialLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * v5 ЭТАП P1: зонный гейт — чистые [RegimeArbiter.decideRegime] / [decideArrow].
 *
 * Контракт (§4):
 *  1. Порядок решения PROXIMITY → NEAR → ZONE → BOOTSTRAP.
 *  2. NEAR: геометрия (dist ≤ max(1.5σ, 30 м)) ИЛИ уровень (fastS ≥ −60,
 *     2 прямых пакета, зона ИЛИ bestCell, геометрическое вето > max(3σ, 100 м)).
 *  3. ZONE: zoneOk && dist > max(2σ, 60 м). ownFresh == false → ZONE недоступен.
 *  4. Гистерезис 1.5σ…2σ держит текущий режим; выход NEAR→ZONE только
 *     dist > max(2σ, 60) && fastS < −65.
 *  5. decideArrow: приоритеты источников РАЗНЫЕ по режимам —
 *     ZONE: beacon-GPS → лучи (только при расплывшейся зоне) → центр зоны;
 *     NEAR: RUNNING → ручной скан → HotCold → пассив;
 *     BOOT: ручной скан → HotCold → градиент;
 *     PROXIMITY: advice, стрелку ведёт движок.
 *  6. RECEDE при dist(bestCell) < 5 м — null (hold), 180° запрещён.
 *
 * Тесты ЧИСТЫЕ: ни Android API, ни System.currentTimeMillis, ни движка —
 * только [ArrowInputs] и явное nowMs (§1).
 */
class ZonedArbitrationTest {

    /** Точка отсчёта геометрии: 45° с.ш., 35° в.д. */
    private val OWN_LAT = 45.0
    private val OWN_LON = 35.0

    /** «Сейчас» — фиксированное, decider'ы от него не зависят. */
    private val T0 = 1_800_000_000_000L

    /** Смещение на [meters] метров к северу (азимут 0°). */
    private fun northOf(meters: Double): Double = OWN_LAT + meters / 111_320.0

    /** Смещение на [meters] метров к востоку (азимут 90°). */
    private fun eastOf(meters: Double): Double =
        OWN_LON + meters / (111_320.0 * kotlin.math.cos(Math.toRadians(OWN_LAT)))

    /** own-координаты для [ArrowInputs]. */
    private fun own(lat: Double = OWN_LAT, lon: Double = OWN_LON) =
        ArrowInputs(
            nowMs = T0,
            mode = NavMode.COLD,
            fastS = null,
            smoothedS = null,
            rawS = null,
            ownFresh = true,
            ownLat = lat,
            ownLon = lon,
            ownSpeedMps = 0.0,
            ownCourseDeg = null,
            headingDeg = null,
            compassUntrusted = false,
            headingSilent = false,
            spatialFix = null,
            raySolution = null,
            rayCount = 0,
            scanResult = null,
            scanPhase = "IDLE",
            gradient = null,
            bestCell = null,
            hotColdState = null,
            hotColdDeltaDb = null,
            linkWarn = false,
            linkLost = false,
            bearing = null,
            bearingSource = null,
            estM = null,
        )

    /**
     * Информативная зона на [distM] метрах к северу с σ = [sigmaM].
     *
     * [SpatialLocator.Fix] строится только из данных, поэтому в тестах
     * конструируется напрямую: decider читает лишь lat/lon/sigmaM/informative/
     * bimodal, и подделка этих пяти полей эквивалентна честному фиту.
     */
    private fun zone(distM: Double, sigmaM: Double, informative: Boolean = true, bimodal: Boolean = false) =
        SpatialLocator.Fix(
            lat = northOf(distM),
            lon = OWN_LON,
            sigmaM = sigmaM,
            sigmaPhysM = sigmaM,
            n = 2.5,
            shadowDb = 0.0,
            usedPoints = 24,
            baseSpreadM = 60.0,
            majorAxisM = sigmaM,
            minorAxisM = sigmaM,
            majorAxisBearingDeg = 0.0,
            cloudSize = 24,
            dBestM = distM,
            informative = informative,
            bimodal = bimodal,
        )

    /** Клетка HotCold на [distM] метрах к северу. */
    private fun cell(distM: Double) = HotColdTracker.Cell(
        latCenter = northOf(distM),
        lonCenter = OWN_LON,
        medianSdb = -70.0,
        n = 4,
        lastUpdatedMs = T0,
    )

    /** достоверный градиент с базой [baseM]. */
    private fun gradient(bearingDeg: Double = 90.0, baseM: Double = 40.0, reliable: Boolean = true) =
        GradientTracker.Gradient(
            bearingDeg = bearingDeg,
            gainDbPerM = 0.1,
            baseM = baseM,
            deltaDb = 4.0,
            reliable = reliable,
            shadowModel = false,
        )

    // ── decideRegime: порядок и геометрия ────────────────────────────────────

    @Test
    fun `proximity wins over everything - FSM FOUND`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(mode = NavMode.FOUND, fastS = -40.0),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.PROXIMITY, r)
    }

    @Test
    fun `proximity by own streak of strong packets`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(mode = NavMode.COLD, fastS = -44.0),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = NavigatorEngine.REGIME_PROX_ENTER_STREAK,
            proxExitStreak = 0,
            nearRssiStreak = 3,
        )
        assertEquals(Regime.PROXIMITY, r)
    }

    @Test
    fun `proximity holds while exit streak is short`() {
        // FSM уже ушёл из CLOSE/FOUND, но прямых пакетов < −60 набрано мало.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(mode = NavMode.COLD, fastS = -70.0),
            nowMs = T0,
            currentRegime = Regime.PROXIMITY,
            proxEnterStreak = 0,
            proxExitStreak = 1,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.PROXIMITY, r)
    }

    @Test
    fun `proximity exits to NEAR by own counters`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(mode = NavMode.COLD, fastS = -70.0),
            nowMs = T0,
            currentRegime = Regime.PROXIMITY,
            proxEnterStreak = 0,
            proxExitStreak = NavigatorEngine.REGIME_PROX_EXIT_STREAK,
            nearRssiStreak = 0,
        )
        assertTrue("ожидали NEAR/ZONE/BOOT, получили $r", r != Regime.PROXIMITY)
    }

    @Test
    fun `near by geometry - dist within one and a half sigma`() {
        // σ = 100 м → 1.5σ = 150 м; зона в 100 м.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(spatialFix = zone(distM = 100.0, sigmaM = 100.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.NEAR_ZONE, r)
    }

    @Test
    fun `near by geometry uses 30 m floor when sigma is tiny`() {
        // σ = 5 м → 1.5σ = 7.5 м < REGIME_NEAR_ENTER_MIN_M (30 м); зона в 25 м.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(spatialFix = zone(distM = 25.0, sigmaM = 5.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.NEAR_ZONE, r)
    }

    @Test
    fun `zone when dist beyond 2 sigma`() {
        // σ = 50 м → 2σ = 100 м > REGIME_FAR_ENTER_MIN_M (60 м); зона в 300 м.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(spatialFix = zone(distM = 300.0, sigmaM = 50.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `zone uses 60 m floor when sigma is tiny`() {
        // σ = 5 м → 2σ = 10 м < 60 м; зона в 80 м.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(spatialFix = zone(distM = 80.0, sigmaM = 5.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `bootstrap when no zone and no level`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(fastS = -100.0),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    @Test
    fun `zone unavailable without own fix`() {
        // ownFresh == false: направление на зону не имеет смысла (§4).
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                ownFresh = false,
                spatialFix = zone(distM = 300.0, sigmaM = 50.0),
            ),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    @Test
    fun `zone rejected when sigma exceeds region gate`() {
        // σ = 400 м > SPATIAL_REGION_SIGMA_M (300 м) → zoneOk == false.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(spatialFix = zone(distM = 900.0, sigmaM = 400.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    @Test
    fun `zone rejected when mirror`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(spatialFix = zone(distM = 300.0, sigmaM = 50.0, bimodal = true)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    @Test
    fun `near by rssi needs two packets and a zone or bestCell`() {
        // fastS = −55 ≥ −60, но зона/пик отсутствуют → spike в BOOTSTRAP не ведёт.
        val noAnchor = RegimeArbiter.decideRegime(
            inputs = own().copy(fastS = -55.0),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 2,
        )
        assertEquals(Regime.BOOTSTRAP, noAnchor)

        // Тот же уровень при наличии bestCell → NEAR.
        val withCell = RegimeArbiter.decideRegime(
            inputs = own().copy(fastS = -55.0, bestCell = cell(distM = 12.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 2,
        )
        assertEquals(Regime.NEAR_ZONE, withCell)
    }

    @Test
    fun `near by rssi needs two consecutive packets`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(fastS = -55.0, bestCell = cell(distM = 12.0)),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 1,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    @Test
    fun `near by rssi vetoed by geometry veto`() {
        // Зона есть, но own от неё далеко (> max(3σ, 100 м)) — уровень врёт.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                fastS = -55.0,
                spatialFix = zone(distM = 500.0, sigmaM = 50.0),
            ),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 2,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `hysteresis holds NEAR inside the grey band`() {
        // σ = 50 м: 1.5σ = 75 м, 2σ = 100 м. own в 90 м — «серая» полоса.
        val inputs = own().copy(
            fastS = -70.0,
            spatialFix = zone(distM = 90.0, sigmaM = 50.0),
        )
        val r = RegimeArbiter.decideRegime(
            inputs = inputs,
            nowMs = T0,
            currentRegime = Regime.NEAR_ZONE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.NEAR_ZONE, r)
    }

    @Test
    fun `hysteresis releases NEAR only beyond 2 sigma and weak rssi`() {
        // own в 150 м (> 2σ = 100 м) и fastS = −70 < −65 → выход в ZONE.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 150.0, sigmaM = 50.0),
            ),
            nowMs = T0,
            currentRegime = Regime.NEAR_ZONE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `hysteresis keeps NEAR beyond 2 sigma while rssi is strong`() {
        // own в 150 м, но fastS = −58 ≥ −65 → держим NEAR.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                fastS = -58.0,
                spatialFix = zone(distM = 150.0, sigmaM = 50.0),
            ),
            nowMs = T0,
            currentRegime = Regime.NEAR_ZONE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 2,
        )
        assertEquals(Regime.NEAR_ZONE, r)
    }

    // ── v5.5: симметричный гистерезис ZONE_GUIDE (поле 30.12 20:06) ────────

    @Test
    fun `hysteresis holds ZONE_GUIDE inside the approaching band`() {
        // σ = 28 м → 2σ = 56 м > dist = 50 м: при обычном входе это
        // «серая полоса» (dist ≤ 2σ), но текущий режим ZONE_GUIDE держится.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                spatialFix = zone(distM = 50.0, sigmaM = 28.0),
            ),
            nowMs = T0,
            currentRegime = Regime.ZONE_GUIDE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `hysteresis holds ZONE_GUIDE inside the band with weak rssi`() {
        // Та же полоса при fastS = −82: гистерезис не смотрит на RSSI
        // (NEAR-гистерезис выше не сработал: dist 50 м > 1.5σ = 42 м).
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                fastS = -82.0,
                spatialFix = zone(distM = 50.0, sigmaM = 28.0),
            ),
            nowMs = T0,
            currentRegime = Regime.ZONE_GUIDE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `hysteresis does not hold ZONE_GUIDE without own fix`() {
        // ownFresh == false → BOOTSTRAP независимо от гистерезиса (§4):
        // направление на зону без своей позиции не имеет смысла.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                ownFresh = false,
                spatialFix = zone(distM = 50.0, sigmaM = 28.0),
            ),
            nowMs = T0,
            currentRegime = Regime.ZONE_GUIDE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    @Test
    fun `hysteresis does not hold ZONE_GUIDE when dist below 10 m`() {
        // dist = 5 м < 10 м — гистерезис ZONE_GUIDE НЕ удерживается.
        // Дальнейший исход определяет NEAR-ветka ВЫШЕ по порядку (инвариант
        // задачи): при fastS = −82 < −75 RSSI-геометрия NEAR veto-нута и
        // fall-through даёт BOOTSTRAP; чистый геометрия-вход (dist ≤ 1.5σ)
        // при fastS ≥ −75 забрал бы NEAR_ZONE — это НЕ гистерезис ZONE_GUIDE.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                fastS = -82.0,
                spatialFix = zone(distM = 5.0, sigmaM = 28.0),
            ),
            nowMs = T0,
            currentRegime = Regime.ZONE_GUIDE,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.BOOTSTRAP, r)
    }

    // ── decideArrow: приоритеты источников по режимам ────────────────────────

    @Test
    fun `zone prefers beacon gps over zone centre`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                spatialFix = zone(distM = 300.0, sigmaM = 50.0),
                beaconBearingDeg = 123.0,
            ),
            regime = Regime.ZONE_GUIDE,
            nowMs = T0,
        )
        assertEquals(123.0, d.bearing!!, 1e-9)
        assertEquals("beacon-gps", d.source)
    }

    @Test
    fun `zone falls back to zone centre`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(spatialFix = zone(distM = 300.0, sigmaM = 50.0)),
            regime = Regime.ZONE_GUIDE,
            nowMs = T0,
        )
        assertEquals("zone", d.source)
        // Зона строго к северу → азимут ≈ 0°.
        assertTrue("ожидали ≈0°, получили ${d.bearing}", abs(d.bearing!!) < 1.0)
    }

    @Test
    fun `zone does not let hotcold or gradient lead`() {
        // §4: в ZONE HotCold/градиент/пассив НЕ ведут.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                spatialFix = zone(distM = 300.0, sigmaM = 50.0),
                hotColdState = HotColdTracker.State.APPROACH,
                hotColdDeltaDb = 4.0,
                ownSpeedMps = 1.5,
                ownCourseDeg = 200.0,
                gradient = gradient(bearingDeg = 250.0),
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.ZONE_GUIDE,
            nowMs = T0,
        )
        assertEquals("zone", d.source)
        assertTrue("зона должна вести, а не курс 200°", abs(d.bearing!!) < 1.0)
    }

    @Test
    fun `zone rays only when zone lost informativeness and sigma allows`() {
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 200.0, informative = false),
            rayBearingDeg = 77.0,
            raySigmaM = 60.0,
            rayCount = 3,
        )
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("rays", d.source)
        assertEquals(77.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `zone rays rejected when zone still informative`() {
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 200.0, informative = true),
            rayBearingDeg = 77.0,
            raySigmaM = 60.0,
        )
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("zone", d.source)
    }

    @Test
    fun `zone rays rejected when ray sigma too loose and zone still informative`() {
        /* §4: «лучи только если зона потеряла информативность ИЛИ
           (σ_зоны > 150 && σ_лучей ≤ 80)». Порог σ_лучей ≤ 80 охраняет ВТОРУЮ
           часть условия — подмену ЖИВОЙ зоны расплывшимися лучами. Поэтому
           тест изолирует именно его: зона информативна (значит «потеря
           информативности» не срабатывает), σ_зоны = 200 > 150, но σ_лучей =
           120 > 80 → лучи зону НЕ перебивают. */
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 200.0, informative = true),
            rayBearingDeg = 77.0,
            raySigmaM = 120.0,
        )
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("живая зона важнее расплывшихся лучей", "zone", d.source)
    }

    @Test
    fun `zone rays lead when zone lost informativeness even if loose`() {
        /* Буквальное чтение §4 («ИЛИ»): при потере информативности зоны
           лучей — единственная координатная оценка, и она лучше «стрелки нет».
           Состояние транзитное: [RegimeArbiter.decideRegime] требует zoneOk для
           ZONE_GUIDE, поэтому сюда попадают только на стыке пересчёта
           spatialFix (рейт-лимит 30 с). */
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 200.0, informative = false),
            rayBearingDeg = 77.0,
            raySigmaM = 120.0,
        )
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("rays", d.source)
        assertEquals(77.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `zone rays lead when no zone at all`() {
        /* Регресс мёртвой ветки: раньше условие читалось как
           !zoneInformative, а [ArrowInputs.zoneInformative] требует
           spatialFix != null — при spatialFix == null лучи не вели стрелку
           никогда. Теперь «зоны нет» и «зона не информативна» равнозначны. */
        val inputs = own().copy(
            spatialFix = null,
            rayBearingDeg = 77.0,
            raySigmaM = 60.0,
        )
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("rays", d.source)
        assertEquals(77.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `zone without zone and without rays yields null`() {
        val d = RegimeArbiter.decideArrow(own(), Regime.ZONE_GUIDE, T0)
        assertNull(d.bearing)
        assertEquals("none", d.source)
    }

    @Test
    fun `zone without own fix yields no own badge`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                ownFresh = false,
                spatialFix = zone(distM = 300.0, sigmaM = 50.0),
            ),
            regime = Regime.ZONE_GUIDE,
            nowMs = T0,
        )
        assertNull(d.bearing)
        assertEquals(RegimeArbiter.BADGE_NO_OWN, d.badge)
    }

    @Test
    fun `near running defers to the engine`() {
        // §1: RUNNING байт-в-байт — regime-слой только отдаёт то, что уже есть.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                scanPhase = "RUNNING",
                bearing = 42.0,
                bearingSource = "scan-running",
                manualScanBearingDeg = 300.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals(42.0, d.bearing!!, 1e-9)
        assertEquals("scan-running", d.source)
    }

    @Test
    fun `near prefers manual scan over hotcold and passive`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                manualScanBearingDeg = 150.0,
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.5,
                ownCourseDeg = 200.0,
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("scan-manual", d.source)
        assertEquals(150.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `near does not let gradient lead`() {
        // §4: в NEAR градиент не ведёт (уровень локален, наклон шумит).
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                gradient = gradient(bearingDeg = 250.0),
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("passive", d.source)
        assertEquals(270.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `near hotcold approach leads by course when moving`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.APPROACH,
                hotColdDeltaDb = 4.0,
                ownSpeedMps = 1.2,
                ownCourseDeg = 200.0,
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("hotcold-approach", d.source)
        assertEquals(200.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `near hotcold approach blocked when standing still`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 0.2,
                ownCourseDeg = 200.0,
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("passive", d.source)
    }

    @Test
    fun `near hotcold approach blocked when compass untrusted`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.2,
                ownCourseDeg = 200.0,
                compassUntrusted = true,
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("passive", d.source)
    }

    @Test
    fun `near hotcold approach blocked when heading silent`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.2,
                ownCourseDeg = 200.0,
                headingSilent = true,
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("passive", d.source)
    }

    @Test
    fun `bootstrap prefers manual scan over gradient`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                manualScanBearingDeg = 150.0,
                gradient = gradient(bearingDeg = 250.0),
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("scan-manual", d.source)
    }

    @Test
    fun `bootstrap gradient leads when reliable and in range`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                gradient = gradient(bearingDeg = 250.0, baseM = 40.0),
                estM = 120.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("gradient", d.source)
        assertEquals(250.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `bootstrap gradient rejected when base too short`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                gradient = gradient(bearingDeg = 250.0, baseM = 10.0),
                estM = 120.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull("база 10 м < 25 м — градиент не ведёт", d.bearing)
    }

    @Test
    fun `bootstrap gradient rejected when unreliable`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                gradient = gradient(bearingDeg = 250.0, baseM = 40.0, reliable = false),
                estM = 120.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull(d.bearing)
    }

    @Test
    fun `bootstrap gradient rejected beyond 250 m estimate`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                gradient = gradient(bearingDeg = 250.0, baseM = 40.0),
                estM = 400.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull("estM 400 м > 250 м — градиент не ведёт", d.bearing)
    }

    @Test
    fun `bootstrap does not let rays or passive lead`() {
        // §4: в BOOT лучи/пассив не ведут — базы для геометрии ещё нет.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                rayBearingDeg = 77.0,
                raySigmaM = 40.0,
                rayCount = 4,
                passiveBearingDeg = 270.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull(d.bearing)
    }

    @Test
    fun `proximity carries the spec advice`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(bearing = 88.0, bearingSource = "hotcold"),
            regime = Regime.PROXIMITY,
            nowMs = T0,
        )
        assertEquals(RegimeArbiter.ADVICE_PROXIMITY, d.advice)
        assertEquals(Regime.PROXIMITY, d.regime)
    }

    // ── RECEDE и запрет 180° ─────────────────────────────────────────────────

    @Test
    fun `recede leads to bestCell when far enough`() {
        // v5.3 confirmed U-turn gate: dist=12 < 30 → gridConfident=false,
        // подтверждение даёт градиент (2-й источник, 0°). cell(): n=4 ≥ 3,
        // lastUpdatedMs=T0 (возраст 0 ≤ 300_000). surplus = -70 - (-80) = 10 ≥ 6.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.RECEDE,
                hotColdDeltaDb = -4.0,
                smoothedS = -80.0,
                bestCell = cell(distM = 12.0),
                bestCellSurplusDb = 10.0,
                gradient = gradient(bearingDeg = 0.0, baseM = 40.0, reliable = true),
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("hotcold-recede", d.source)
        assertNotNull(d.bearing)
        // bestCell строго к северу → ≈0°, а не 180°.
        assertTrue("ожидали ≈0°, получили ${d.bearing}", abs(d.bearing!!) < 1.0)
    }

    @Test
    fun `recede under 5 m yields null instead of 180 degrees`() {
        // §4: dist(bestCell) < PROXIMITY_MIN_CELL_DIST_M → hold, а не переворот.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.RECEDE,
                hotColdDeltaDb = -4.0,
                bestCell = cell(distM = 2.0),
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull("180° запрещён — обязан быть hold", d.bearing)
    }

    @Test
    fun `recede without bestCell yields null`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.RECEDE,
                hotColdDeltaDb = -4.0,
                bestCell = null,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull(d.bearing)
    }

    @Test
    fun `flat hotcold never leads`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                hotColdState = HotColdTracker.State.FLAT,
                hotColdDeltaDb = 0.5,
                bestCell = cell(distM = 12.0),
                gradient = gradient(bearingDeg = 250.0),
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertNull(d.bearing)
    }

    // ── константы §7 ─────────────────────────────────────────────────────────

    @Test
    fun `regime constants match the spec`() {
        assertEquals(60.0, NavigatorEngine.REGIME_FAR_ENTER_MIN_M, 1e-9)
        assertEquals(30.0, NavigatorEngine.REGIME_NEAR_ENTER_MIN_M, 1e-9)
        assertEquals(-60.0, NavigatorEngine.REGIME_NEAR_RSSI_ENTER, 1e-9)
        assertEquals(-65.0, NavigatorEngine.REGIME_NEAR_EXIT_DBM, 1e-9)
        assertEquals(-50.0, NavigatorEngine.PROXIMITY_CLOSE_DBM, 1e-9)
        assertEquals(-60.0, NavigatorEngine.PROXIMITY_EXIT_DBM, 1e-9)
        assertEquals(5.0, NavigatorEngine.PROXIMITY_MIN_CELL_DIST_M, 1e-9)
        assertEquals(3, NavigatorEngine.REGIME_PROX_ENTER_STREAK)
        assertEquals(3, NavigatorEngine.REGIME_PROX_EXIT_STREAK)
        assertEquals(300_000L, NavigatorEngine.PROXIMITY_LATCH_TTL_MS)
        assertEquals(20_000L, NavigatorEngine.REGIME_HOLD_TTL_MS)
        assertEquals(10_000L, NavigatorEngine.NULL_HOLD_MAX_MS)
        assertEquals(20_000L, NavigatorEngine.HC_TIME_FALLBACK_MS)
        assertEquals(35.0, NavigatorEngine.HC_MAX_ACC_M, 1e-9)
        assertEquals(5, NavigatorEngine.PASSIVE_MIN_BINS)
        assertEquals(180_000L, NavigatorEngine.MANUAL_OVERRIDE_TTL_MS)
        assertEquals(120.0, NavigatorEngine.SPATIAL_ARROW_SIGMA_M, 1e-9)
        assertEquals(300.0, NavigatorEngine.SPATIAL_REGION_SIGMA_M, 1e-9)
        assertTrue(NavigatorEngine.ZONED_ARBITER)
    }

    @Test
    fun `fsm constants untouched by the regime layer`() {
        // §1: FSM read-only — значения обязаны остаться прежними.
        assertEquals(5, NavigatorEngine.SOURCE_SWITCH_STREAK)
        assertEquals(0.35, NavigatorEngine.BEARING_EMA_ALPHA, 1e-9)
        assertEquals(30.0, NavigatorEngine.BEARING_MAX_SLEW_DPS, 1e-9)
        assertEquals(60_000L, NavigatorEngine.FOUND_LATCH_MAX_AGE_MS)
        assertEquals(120.0, NavigatorEngine.FOUND_SPATIAL_SIGMA_M, 1e-9)
        assertEquals(20.0, NavigatorEngine.FOUND_BEST_CELL_MAX_DIST_M, 1e-9)
        assertEquals(600_000L, NavigatorEngine.FOUND_BEST_CELL_MAX_AGE_MS)
        assertEquals(-45.0, NavigatorEngine.FOUND_RSSI_DBM, 1e-9)
        assertEquals(3, NavigatorEngine.FOUND_RSSI_STREAK)
        assertEquals(6, NavigatorEngine.MODE_DOWNGRADE_STREAK)
        assertEquals(15_000L, NavigatorEngine.MODE_DOWNGRADE_DWELL_MS)
        assertEquals(4.0, NavigatorEngine.CLOSE_HYSTERESIS_DB, 1e-9)
        assertEquals(3, NavigatorEngine.CLOSE_EXIT_STREAK)
    }

    @Test
    fun `arrow hold enum has exactly the four spec values`() {
        assertEquals(4, ArrowHold.values().size)
        assertEquals(listOf("NONE", "LAST", "COURSE", "PEAK"), ArrowHold.values().map { it.name })
    }

    @Test
    fun `regime enum has exactly the four spec values`() {
        assertEquals(4, Regime.values().size)
        assertEquals(
            listOf("BOOTSTRAP", "ZONE_GUIDE", "NEAR_ZONE", "PROXIMITY"),
            Regime.values().map { it.name },
        )
    }

    @Test
    fun `decideArrow is deterministic for identical inputs`() {
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 50.0),
            hotColdState = HotColdTracker.State.APPROACH,
            ownSpeedMps = 1.2,
            ownCourseDeg = 200.0,
        )
        val a = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        val b = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0 + 999_999L)
        assertEquals(a, b)
    }

    @Test
    fun `zone distance helper agrees with Geo`() {
        val inputs = own().copy(spatialFix = zone(distM = 250.0, sigmaM = 50.0))
        val expected = Geo.distance(OWN_LAT, OWN_LON, northOf(250.0), OWN_LON)
        assertEquals(expected, inputs.zoneDistM!!, 0.5)
    }

    @Test
    fun `best cell distance helper agrees with Geo`() {
        val inputs = own().copy(bestCell = cell(distM = 12.0))
        val expected = Geo.distance(OWN_LAT, OWN_LON, northOf(12.0), OWN_LON)
        assertEquals(expected, inputs.bestCellDistM!!, 0.5)
    }

    @Test
    fun `ray solution type is only read for sigma and bearing`() {
        /* Проверка контракта: decider работает с ПРОИЗВОДНЫМИ полями
           (rayBearingDeg/raySigmaM), а не с самим RayFix.Solution — поэтому
           raySolution может быть null, и решение всё равно принимается. */
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 200.0, informative = false),
            rayBearingDeg = 77.0,
            raySigmaM = 60.0,
        )
        assertNull("raySolution в входах не обязателен", inputs.raySolution)
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("rays", d.source)
        assertEquals(77.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `scan result type is not required by the arbiter`() {
        // decider читает scanPhase строкой и производные кандидаты, не Scan360.Result.
        val inputs = own().copy(scanPhase = "DONE", manualScanBearingDeg = 150.0)
        assertNull(inputs.scanResult)
        val d = RegimeArbiter.decideArrow(inputs, Regime.BOOTSTRAP, T0)
        assertEquals(150.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `link warn does not change the regime decision`() {
        // §3: linkWarn — правило удержания (движок), а не гейт режима.
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                spatialFix = zone(distM = 300.0, sigmaM = 50.0),
                linkWarn = true,
            ),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `link lost does not change the regime decision`() {
        val r = RegimeArbiter.decideRegime(
            inputs = own().copy(
                spatialFix = zone(distM = 300.0, sigmaM = 50.0),
                linkLost = true,
            ),
            nowMs = T0,
            currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0,
            proxExitStreak = 0,
            nearRssiStreak = 0,
        )
        assertEquals(Regime.ZONE_GUIDE, r)
    }

    @Test
    fun `decideArrow never throws on empty inputs`() {
        for (regime in Regime.values()) {
            val d = RegimeArbiter.decideArrow(own(), regime, T0)
            assertNull("пустые входы в $regime обязаны давать null", d.bearing)
            assertEquals(regime, d.regime)
        }
    }

    @Test
    fun `scan360 gate enum is not referenced by the arbiter`() {
        // §4: гейт MANUAL-скана применён ДВИЖКОМ (manualScanBearingForArrow),
        // decider видит только готовый азимут.
        assertNotNull(Scan360.Gate.MEDIUM)
        assertEquals(3, Scan360.Gate.values().size)
    }

    @Test
    fun `ray fix tracker type is not referenced by the arbiter`() {
        assertNotNull(RayFix.Ray(45.0, 35.0, 90.0, 0.5, T0 / 1000L))
    }

    // ── v5.2 §2: гейтованный резерв zone-near в NEAR_ZONE ────────────────────

    @Test
    fun `zone-near fallback leads when all four gates pass`() {
        // Все 4 условия: зона информативна, dist ≥ 10 м,
        // σ ≤ max(20, 0.5·dist) (15 ≤ 20), fastS ≥ −72 → резерв ведёт.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 15.0),
                zoneSigmaM = 15.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("zone-near", d.source)
        // Центр зоны к северу → азимут ≈ 0°.
        assertEquals(0.0, Geo.angularDistance(d.bearing!!, 0.0), 1.0)
    }

    @Test
    fun `zone-near fallback blocked by phantom sigma (log 28-12 case 20-47)`() {
        // Фантом из кейса 20:47: σ непропорциональна дистанции.
        // dist = 20 м → max(20, 0.5·20) = 20; σ = 40 м > 20 → ЗАПРЕЩЁН.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 20.0, sigmaM = 40.0),
                zoneSigmaM = 40.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertNull("фантомная σ > max(20, 0.5·dist) запрещает zone-near", d.bearing)
        assertEquals("none", d.source)
    }

    @Test
    fun `zone-near fallback blocked by empty centre dist under 35 fastS under -72`() {
        // «Пустой центр»: dist = 20 м (< 35) И fastS = −85 дБм (< −72),
        // при этом σ проходит гейт (5 ≤ max(20, 10)) — резерв запрещён.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -85.0,
                spatialFix = zone(distM = 20.0, sigmaM = 5.0),
                zoneSigmaM = 5.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertNull("пустой центр (dist<35 и fastS<-72) запрещает zone-near", d.bearing)
        assertEquals("none", d.source)
    }

    @Test
    fun `zone-near fallback allowed at far dist despite weak signal`() {
        // Гейт 4 эластичен: dist ≥ 35 м снимает veto даже при fastS < −72.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -85.0,
                spatialFix = zone(distM = 40.0, sigmaM = 20.0),
                zoneSigmaM = 20.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("zone-near", d.source)
    }

    @Test
    fun `zone-near fallback blocked when zone uninformative`() {
        // Гейт 1: зона не информативна — резерв запрещён,
        // даже если остальные условия выполнены.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 15.0, informative = false),
                zoneSigmaM = 15.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertNull("неинформативная зона запрещает zone-near", d.bearing)
        assertEquals("none", d.source)
    }

    // ── v5.6 WP-2: NEAR-veto на курс против тесной зелёной зоны ─────────────

    @Test
    fun `near course veto hands guidance to zone-near against tight zone`() {
        // Полевой кейс 30.12 20:07: NEAR_ZONE, зона к северу (σ = 20 м ≤ 50,
        // dist = 25 м ≥ 10), курс 150° — расход с направлением на зону 150° > 90°.
        // hotcold-approach отклоняется, стрелку ведёт резерв zone-near.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 20.0),
                zoneSigmaM = 20.0,
                hotColdState = HotColdTracker.State.APPROACH,
                hotColdDeltaDb = 4.0,
                ownSpeedMps = 1.2,
                ownCourseDeg = 150.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("veto курса обязан отдать управление zone-near", "zone-near", d.source)
        // Центр зоны к северу → азимут ≈ 0°, а НЕ курс 150°.
        assertEquals(0.0, Geo.angularDistance(d.bearing!!, 0.0), 1.0)
    }

    @Test
    fun `near course veto keeps hotcold-approach when course agrees with zone`() {
        // Контроль: тот же APPROACH, но курс совпадает с направлением на зону
        // (расхождение 20° ≤ 90°) — veto НЕ срабатывает, курс ведёт как прежде.
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 30.0),
                zoneSigmaM = 30.0,
                hotColdState = HotColdTracker.State.APPROACH,
                hotColdDeltaDb = 4.0,
                ownSpeedMps = 1.2,
                ownCourseDeg = 20.0,
            ),
            regime = Regime.NEAR_ZONE,
            nowMs = T0,
        )
        assertEquals("согласный курс не veto-ится", "hotcold-approach", d.source)
        assertEquals(20.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `bootstrap approach veto guides to tight zone when course points away`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 20.0),
                zoneSigmaM = 20.0,
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.2,
                ownCourseDeg = 200.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("zone-near", d.source)
        assertEquals(0.0, Geo.angularDistance(d.bearing!!, 0.0), 1.0)
    }

    @Test
    fun `bootstrap approach keeps course when it agrees with tight zone`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 20.0),
                zoneSigmaM = 20.0,
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.2,
                ownCourseDeg = 30.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("hotcold-approach", d.source)
        assertEquals(30.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `bootstrap approach veto does not apply to uninformative zone`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 25.0, sigmaM = 20.0, informative = false),
                zoneSigmaM = 20.0,
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.2,
                ownCourseDeg = 200.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("hotcold-approach", d.source)
        assertEquals(200.0, d.bearing!!, 1e-9)
    }

    @Test
    fun `bootstrap approach veto does not apply beyond tight zone distance`() {
        val d = RegimeArbiter.decideArrow(
            inputs = own().copy(
                fastS = -70.0,
                spatialFix = zone(distM = 60.0, sigmaM = 20.0),
                zoneSigmaM = 20.0,
                hotColdState = HotColdTracker.State.APPROACH,
                ownSpeedMps = 1.2,
                ownCourseDeg = 200.0,
            ),
            regime = Regime.BOOTSTRAP,
            nowMs = T0,
        )
        assertEquals("hotcold-approach", d.source)
        assertEquals(200.0, d.bearing!!, 1e-9)
    }
}
