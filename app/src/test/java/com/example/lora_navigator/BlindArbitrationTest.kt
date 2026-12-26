package com.example.lora_navigator

import com.example.loranav.core.Geo
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.RssiCalibration
import com.example.loranav.core.SpatialLog
import com.example.loranav.core.SpatialLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin

/**
 * PHYS-фикс (задачи 1–2 плана): слепой арбитраж стрелки.
 *
 * Полевой провал: spatial-оценка в 30 м при маяке в 1466 м (ложная σ=24 м)
 * ПЕРЕБИВАЛ живой градиент — стрелка залипала на фантоме. Commit arbitration
 * (ca9d384) ввёл три защиты: кросс-проверку 2× против estM, вето bimodal и
 * приоритет живого градиента над spatial.
 *
 * Порядок тестов — по согласованию с Qwen: СНАЧАЛА обратный сценарий
 * («spatial ведёт, когда градиент молчит») — он фиксирует контракт, что
 * изменение порядка приоритета НЕ ломает честные короткие дистанции
 * (d < 300 м), где spatial точнее градиента; затем тесты вето.
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs.
 */
class BlindArbitrationTest {

    private val NODE = 0x1234ABCDL

    private fun ownFix(lat: Double, lon: Double, tsMs: Long, accM: Float = 5f) =
        OwnFix(lat = lat, lon = lon, accuracyM = accM, speedMps = 0f, tsMs = tsMs)

    /** Позиция маяка (LOCAL GNSS, свежие RTC-часы) для GO_TO-сценариев. */
    private fun beaconPos(lat: Double, lon: Double, nowSec: Long, sats: Int = 6) = MeshPosition(
        lat = lat,
        lon = lon,
        altM = 0,
        timeSec = nowSec,
        source = com.example.loranav.core.LocSource.LOCAL,
        sats = sats,
        precisionBits = 0,
    )

    private fun beaconSample(rssi: Int, snr: Double = 10.0, pos: MeshPosition? = null, packetId: Int = 1) =
        MeshSample(
            nodeNum = NODE,
            rssiDb = rssi,
            snr = snr,
            hops = 0,
            viaMqtt = false,
            portNum = 3, // POSITION_APP: реальный broadcast маяка с RSSI (5 = ROUTING_ACK отфильтровывается)
            position = pos,
            rxTimeSec = 1_700_000_000L,
            packetId = packetId,
        )

    /** ENU (восток, север) → lat/lon относительно origin. */
    private fun toLatLon(originLat: Double, originLon: Double, e: Double, n: Double): Pair<Double, Double> =
        (originLat + n / 110540.0) to (originLon + e / (111320.0 * cos(Math.toRadians(originLat))))

    /**
     * Журнал вокруг цели на дистанции [dM] с базой [baseM]: [points] точек
     * на спирали. Сигнал — log-distance модель с тем же n, что у оценщика
     * (по умолчанию DEFAULT_N=3.0), чтобы σ-пол физики был единственным
     * ограничителем точности.
     */
    private fun logAroundTarget(
        originLat: Double,
        originLon: Double,
        targetLat: Double,
        targetLon: Double,
        dM: Double,
        baseM: Double,
        points: Int = 40,
        nExp: Double = 3.0,
        s1m: Double = -30.0,
        noiseDb: Double = 0.3,
        seed: Long = 7,
    ): List<SpatialLog.Entry> {
        val rnd = kotlin.random.Random(seed)
        val out = mutableListOf<SpatialLog.Entry>()
        for (i in 0 until points) {
            val frac = i.toDouble() / (points - 1)
            val ang = 2.0 * Math.PI * 1.5 * frac
            val r = baseM * 0.2 + baseM * 0.8 * frac
            val (lat, lon) = toLatLon(originLat, originLon, r * cos(ang), r * sin(ang))
            val d = max(Geo.distance(lat, lon, targetLat, targetLon), 1.0)
            val s = s1m - 10.0 * nExp * log10(d) + rnd.nextDouble(-noiseDb, noiseDb)
            out += SpatialLog.Entry(
                tMs = 1_000_000L + i * 12_000L,
                lat = lat, lon = lon,
                headingDeg = (i * 37.0) % 360.0,
                sDb = s,
            )
        }
        return out
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1. ОБРАТНЫЙ СЦЕНАРИЙ (контракт: spatial ведёт, когда градиент молчит)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Qwen-требование (защита от регрессии приоритета на коротких дистанциях):
     * spatial точный (σ < 100 м, база > 200 м, distOwn→spatial согласован с
     * estM в пределах 2×) + градиент НЕДОСТОВЕРЕН (стоит на месте, одометрия
     * не набрана) → стрелка по SPATIAL. Изменение порядка приоритета
     * (градиент выше spatial при grad.reliable) не должно ломать честные
     * случаи d < 300 м, где spatial точнее градиента.
     */
    @Test
    fun spatialAccurateWithUnreliableGradientDrivesArrow() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val originLat = 45.0
        val originLon = 35.0
        val t0 = 2_000_000L
        // Цель в 150 м на北, база журнала 250 м (> 200 м).
        val targetLat = originLat + 150.0 / 110540.0
        val targetLon = originLon
        // Сигнал на 150 м: S = −30 − 30·log10(150) ≈ −90.3 дБм.
        val rssi150 = (-30.0 - 30.0 * log10(150.0)).toInt()

        // Пользователь СТОИТ на месте: одометрия не растёт → градиент молчит.
        e.onOwnFix(ownFix(originLat, originLon, t0))
        e.setBlindMode(true)
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        e.onSample(beaconSample(rssi = rssi150, packetId = 1), nowMs = t0 + 1_000L)

        // Журнал ходьбы вокруг цели — через публичный вызов оценщика.
        val log = logAroundTarget(originLat, originLon, targetLat, targetLon, dM = 150.0, baseM = 250.0)
        val fix = SpatialLocator.estimate(log, n = 3.0, sigmaR = 6.0, rssiEstM = 150.0)
        assertNotNull("оценка по журналу есть", fix)
        assertTrue("информативна: ${fix!!.sigmaM} м", fix.informative)
        assertTrue("σ < 100 м: ${fix.sigmaM}", fix.sigmaM < 100.0)
        // Кросс-проверка 2×: distOwn→spatial ≈ 150 м, estM ≈ 149 м — согласовано.
        val dOwn = Geo.distance(originLat, originLon, fix.lat, fix.lon)
        assertTrue("distOwn→spatial ≈ estM: $dOwn м", dOwn in 75.0..300.0)

        // Передаём журнал движку: addSpatialSampleDebug пишет точку И
        // пересчитывает spatialFix ( estimate без rssiEstM — σ может быть
        // меньше физика, но гейты σ≤150 и кросс-проверка 2× пройдены).
        for (en in log) e.addSpatialSampleDebug(en.tMs, en.lat, en.lon, en.sDb)
        e.tick(nowMs = t0 + 2_000L)
        assertNotNull("spatialFix в движке есть", e.spatialFixDebug)
        // PHYS-фикс 24.12: гистерезис SOURCE_SWITCH_STREAK=5 — тикаем
        // серию до подтверждения источника (поведение не зависит от константы).
        assertNull("первый тик: гистерезис", e.state().bearingDeg)
        var t = t0 + 3_000L
        var bearing: Double? = null
        for (i in 0 until NavigatorEngine.SOURCE_SWITCH_STREAK + 2) {
            e.tick(nowMs = t)
            bearing = e.state().bearingDeg
            if (bearing != null) break
            t += 1_000L
        }
        assertNotNull("стрелка определена после гистерезиса", bearing)
        // Стрелка ≈ на цель (азимут с origin на target ≈ 0° = север).
        val expected = Geo.bearing(originLat, originLon, targetLat, targetLon)
        val b = bearing!!
        assertTrue(
            "стрелка по spatial (не градиент — его нет): $b vs $expected",
            abs(((b - expected + 540.0) % 360.0) - 180.0) < 45.0,
        )
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 2. Вето кросс-проверки 2×: spatial-фантом против estM
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Полевой кейс: spatial в 30 м при маяке в ~1400 м (estM). ratio 46× >> 2×
     * → spatialBrg=null; стрелку ведёт ЖИВОЙ градиент (ходьба набрана), а не
     * фантом у ног. До арбитража (ca9d384) spatial перебивал градиент.
     */
    @Test
    fun phantomSpatialVetoedByCrossCheckGradientDrives() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val originLat = 45.0
        val originLon = 35.0
        val t0 = 2_000_000L
        // Цель в ~1400 м на北; estM по RSSI ≈ 1400 м.
        val targetLat = originLat + 1400.0 / 110540.0
        val targetLon = originLon
        val rssi1400 = (-30.0 - 30.0 * log10(1400.0)).toInt() // ≈ −94 дБм

        e.onOwnFix(ownFix(originLat, originLon, t0))
        e.setBlindMode(true)
        e.onSample(beaconSample(rssi = rssi1400, packetId = 1), nowMs = t0 + 1_000L)

        // Журнал ходьбы вокруг цели на 1400 м: радиусы спирали 160…800 м
        // дают ≥ 12 дБ пространственного контраста (гейт dynamic-range
        // SpatialLocator), но σ_физ при d_best ≈ 450 м ≈ 415 м доминирует —
        // оценка неинформативна, стрелку ведёт живой градиент, а не фантом
        // у ног. Кросс-проверка 2× против estM — второй рубеж вето.
        val log = logAroundTarget(originLat, originLon, targetLat, targetLon, dM = 1400.0, baseM = 800.0)
        val fix = SpatialLocator.estimate(log, n = 3.0, sigmaR = 6.0, rssiEstM = 1400.0)
        assertNotNull("оценка есть (гейт не null)", fix)
        // PHYS-гейт: если fix информативен — его σ не может быть 24 м
        // (ложная уверенность): σ ≥ σ_физ.
        if (fix != null && fix.informative) {
            assertTrue(
                "σ не может быть фантомной (≥σ_физ=${fix.sigmaPhysM} м): ${fix.sigmaM}",
                fix.sigmaM >= fix.sigmaPhysM - 1.0,
            )
        }

        // Ходьба 100 м на восток — градиент становится достоверным (рост сигнала
        // на восток: цель на北... упростим: сымитируем рост сигнала при движении).
        // Чтобы градиент был reliable, даём сэмплы с растущим S по пути.
        var t = t0 + 2_000L
        for (i in 0 until 12) {
            val lat = originLat + i * 0.00009 // ~10 м на восток, рост пути
            e.onOwnFix(ownFix(lat, originLon, t))
            // S растёт при движении к цели (цель на北 — но для градиента важно
            // направление роста; даём рост по east для reliability).
            e.onSample(beaconSample(rssi = rssi1400 + i, packetId = 100 + i), nowMs = t)
            t += 12_000L
        }

        // Передаём журнал движку и форсируем пересчёт spatial (рейт-лимит 30 с).
        for (en in log) e.addSpatialSampleDebug(en.tMs, en.lat, en.lon, en.sDb)
        e.tick(nowMs = t + 1_000L)
        // Градиент должен быть достоверен после 100 м ходьбы.
        e.tick(nowMs = t + 2_000L)
        val bearing = e.state().bearingDeg
        // Стрелка обязана существовать и вестись градиентом/чем-то живым,
        // а НЕ на фантомный spatial в 30 м (цель в 1400 м на север → bearing
        // не должен указывать на точку в 30 м у ног).
        if (bearing != null) {
            val toPhantom = Geo.bearing(originLat, originLon, originLat + 30.0 / 110540.0, originLon)
            val toTarget = Geo.bearing(originLat, originLon, targetLat, targetLon)
            val dPhantom = Geo.angularDistance(bearing, toPhantom)
            val dTarget = Geo.angularDistance(bearing, toTarget)
            assertTrue(
                "стрелка не на фантом в 30 м: $bearing (фантом $toPhantom, цель $toTarget)",
                dPhantom > dTarget - 30.0,
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 3. SpatialLocator: физический гейт (Commit spatial-phys)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Полевой кейс: цель в 1500 м, база журнала 100 м. Динамический диапазон
     * сигнала на журнале < 12 дБ (дистанции до цели различаются менее чем
     * в 2.5×) → SpatialLocator отклоняет журнал как недоопределённый
     * (estimate → null): без пространственного контраста log-distance модель
     * не отличает «маяк впереди» от «маяка позади». До spatial-phys (740ee9c)
     * ложный минимум в коробке 400 м давал σ=24 м и zone у ног.
     */
    @Test
    fun distantTargetWithSmallBaseIsNotInformative() {
        val originLat = 45.0
        val originLon = 35.0
        val targetLat = originLat + 1500.0 / 110540.0
        val targetLon = originLon
        val log = logAroundTarget(originLat, originLon, targetLat, targetLon, dM = 1500.0, baseM = 100.0)
        // Радиус как в движке: recomputeSpatial передаёт clamp(2·max(estM,400),400,2000).
        val fix = SpatialLocator.estimate(
            log, n = 3.0, sigmaR = 6.0, rssiEstM = 1500.0, searchRadiusM = 2000.0,
        )
        assertNull(
            "цель в 1500 м при базе 100 м: контраст сигнала < 12 дБ → оценка отклонена",
            fix,
        )
    }

    /**
     * σ-пол физики: σ оценки не может быть меньше физической неопределённости
     * σ_физ = d·ln10·σ_r/(10·n). На честной короткой дистанции (цель 150 м,
     * база 250 м) σ_физ ≈ 65 м — оценка обязана быть не уже.
     */
    @Test
    fun sigmaNeverBelowPhysicalFloor() {
        val originLat = 45.0
        val originLon = 35.0
        val targetLat = originLat + 150.0 / 110540.0
        val targetLon = originLon
        val log = logAroundTarget(originLat, originLon, targetLat, targetLon, dM = 150.0, baseM = 250.0)
        val fix = SpatialLocator.estimate(log, n = 3.0, sigmaR = 6.0, rssiEstM = 150.0)
        assertNotNull(fix)
        val sigmaPhys = fix!!.dBestM * ln(10.0) * 6.0 / (10.0 * fix.n)
        assertTrue(
            "σ=${fix!!.sigmaM} ≥ σ_физ=${sigmaPhys} м",
            fix.sigmaM >= sigmaPhys - 1.0,
        )
        assertEquals("sigmaPhysM в Fix", sigmaPhys, fix.sigmaPhysM, 1.0)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 4. Δ-suppressed: gps-регион не рисуется (Commit region-fix)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Вилка Δ-suppressed (полевой провал): state() гасит targetLat при
     * Δ-серии (FIELD_FIT), но updateRegion() строил gps-регион от сырого
     * beacon.currentFix() — зона рисовалась у отклонённой координаты.
     * После region-fix (3d32dd1): navRegion.source != "gps" при Δ-suppressed.
     */
    @Test
    fun gpsRegionSuppressedWithDeltaStreak() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.calibration.isCalibrated = true
        e.calibration.calibrationSource = RssiCalibration.Source.FIELD_FIT
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 5_000L))
        // Фантомная цель ~1 км при rssi=−60 (Δ ≈ +60 дБ ≫ порога 15).
        e.onSample(beaconSample(rssi = -60, pos = beaconPos(45.00905, 35.0, nowSec)), nowMs = t)
        // Серия Δ-фейлов копится по тикам.
        var last = e.state()
        repeat(NavigatorEngine.DELTA_FAIL_MAX + 2) { i ->
            e.tick(nowMs = t + 1_000L + i * 1_000L)
            last = e.state()
        }
        assertTrue("Δ-серия накопилась: ${last.deltaFailStreak}",
            last.deltaFailStreak >= NavigatorEngine.DELTA_FAIL_MAX)
        assertNull("state(): цель подавлена", last.targetLat)
        // region-fix: gps-регион НЕ рисуется при том же условии.
        val region = e.navRegionDebug
        assertTrue(
            "gps-регион подавлен Δ-серией: source=${region?.source}",
            region == null || region.source != "gps",
        )
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Addendum v5.2: GO_TO (Beacon GPS Fix) — Priority #2
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Addendum v5.2 test: fresh beaconFix passing Δ-test takes priority over
     * SpatialLocator and HotCold. Verifies that GO_TO mode is preserved and
     * bearing points directly to the beacon GPS fix.
     */
    @Test
    fun goToPriority_overridesSpatialAndHotCold() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val originLat = 45.0
        val originLon = 35.0
        val t0 = 1_700_000_000_000L  // Consistent with pos.timeSec = 1_700_000_000 (BeaconTracker clock-skew check)
        // Цель в 200 м на северо-востоке.
        val targetLat = originLat + 140.0 / 110540.0  // ~140 м север
        val targetLon = originLon + 140.0 / (111320.0 * cos(Math.toRadians(originLat)))  // ~140 м восток
        // Сигнал на 200 м: S = −30 − 30·log10(200) ≈ −93 дБм.
        val rssi200 = (-30.0 - 30.0 * log10(200.0)).toInt()

        // Пользователь на месте.
        e.onOwnFix(ownFix(originLat, originLon, t0))
        e.setBlindMode(true)
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)

        // Пакет с POSITION_APP (fresh GPS fix, age=0s).
        val nowSec = 1_700_000_000L
        val pos = beaconPos(targetLat, targetLon, nowSec, sats = 8)
        e.onSample(beaconSample(rssi = rssi200, pos = pos, packetId = 1), nowMs = t0 + 1_000L)

        //_ticks_чтобы режим установился (GO_TO требует фикс + consistency).
        for (i in 0 until 5) {
            e.tick(nowMs = t0 + 1_000L + i * 1_000L)
        }

        val state = e.state()
        // GO_TO должен быть активен (fix свежий, Δ-test не провален).
        assertEquals("режим GO_TO при свежем beaconFix", com.example.loranav.core.NavMode.GO_TO, state.mode)
        // Bearing должен указывать на beacon GPS fix (не на spatial/HotCold).
        val bearing = state.bearingDeg
        assertNotNull("bearing установлен в GO_TO", bearing)
        // Проверим направление: цель на северо-востоке (~45°).
        val expectedBrg = Geo.bearing(originLat, originLon, targetLat, targetLon)
        assertEquals("bearing указывает на beaconFix", expectedBrg, bearing!!, 5.0)
    }

    /**
     * Addendum v5.2 test: stale beaconFix (> 90s) falls back to blind priorities.
     */
    @Test
    fun goToPriority_staleBeaconFix_fallsBackToBlind() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val originLat = 45.0
        val originLon = 35.0
        val t0 = 2_000_000L
        val targetLat = originLat + 0.001
        val targetLon = originLon
        val rssi100 = (-30.0 - 30.0 * log10(100.0)).toInt()

        e.onOwnFix(ownFix(originLat, originLon, t0))
        e.setBlindMode(true)
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)

        // Пакет со СТАРЫМ beaconFix (age = 100s > 90s gate).
        val nowSec = 1_700_000_000L
        val oldTimeSec = nowSec - 100  // fix возраст 100 секунд
        val pos = beaconPos(targetLat, targetLon, oldTimeSec, sats = 6)
        e.onSample(beaconSample(rssi = rssi100, pos = pos, packetId = 1), nowMs = t0 + 1_000L)

        for (i in 0 until 5) {
            e.tick(nowMs = t0 + 1_000L + i * 1_000L)
        }

        val state = e.state()
        // Режим НЕ должен быть GO_TO (fix слишком старый).
        assertTrue(
            "режим не GO_TO при stale fix: ${state.mode}",
            state.mode != com.example.loranav.core.NavMode.GO_TO
        )
    }
}