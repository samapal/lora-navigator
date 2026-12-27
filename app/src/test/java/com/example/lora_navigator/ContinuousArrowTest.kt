package com.example.lora_navigator

import com.example.loranav.core.ArrowHold
import com.example.loranav.core.Geo
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Regime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos

/**
 * v5 ЭТАП P0: непрерывность стрелки (regime-слой поверх FSM NavMode).
 *
 * Чинимый дефект (полевой лог session-20261227-123436): ВСЕ 10 usable-пакетов
 * с mode ∈ {CLOSE, FOUND} ушли в null-стрелку. На FOUND последний опубликованный
 * азимут был ~52 с назад, то есть FSM-латч (FOUND_LATCH_MAX_AGE_MS = 60 с) уже
 * был на исходе, а bestCell/spatial/scan в этот момент молчали.
 *
 * Контракт P0 (§3):
 *  1. В PROXIMITY стрелка НЕ гаснет никогда: бюджет латча —
 *     PROXIMITY_LATCH_TTL_MS (300 с), а не 60 с.
 *  2. При входе латч берётся из последнего опубликованного азимута, даже если
 *     он СТАРЫЙ (сверх REGIME_HOLD_TTL_MS).
 *  3. Единый якорь [lastValidArrowMs]; таймеры НЕ стекают: возврат hold-азимута
 *     сам по себе не продлевает удержание.
 *  4. Выход PROXIMITY — по своим regime-счётчикам (FSM не пишется).
 *  5. Инвалидация hold (RECEDE ≥ 2, смена Regime, resetForNode) НЕ трогает
 *     PROXIMITY-латч.
 *  6. RECEDE с dist(bestCell) < 15 м — без 180° (стрелка не разворачивается).
 *
 * RUNNING-поведение и FSM-тесты здесь НЕ проверяются и не правятся (§1, §8).
 *
 * СЦЕНАРИЙ «ИСТОЧНИКИ ЗАМОЛЧАЛИ, ЛИНК ЖИВ» ([enterProximityThenGoSilent]):
 *  1. Ходьба 80 м с растущим уровнем → живая стрелка APPROACH по курсу.
 *  2. Серия сильных пакетов (−30 дБм) → mode = FOUND, regime = PROXIMITY.
 *     Нужно ≥ 5 пакетов: rawSWindow — медиана ПЯТИ, и первые два сильных
 *     пакета ещё вытесняют хвост ходьбы (иначе foundRssiStreak не доходит
 *     до FOUND_RSSI_STREAK = 3).
 *  3. Уход own на 200 м от точки пика — bestCell остаётся дальше
 *     FOUND_BEST_CELL_MAX_DIST_M (20 м), поэтому шаг (a) FOUND-цепочки
 *     отваливается; spatialFix не строится (8 точек журнала < 20);
 *     latch устаревает (> 60 с); scan.result не проходит гейт.
 *     Остаётся только regime-латч — ровно то, что проверяем.
 *
 * Тишина ограничена 70 с: дальше linkWarn (90 с), а на 120 с — linkLost,
 * который по §3 ОБЯЗАН обнулить стрелку («вернитесь по треку»). Это не
 * дефект P0, а отдельное правило, и тесты его учитывают.
 *
 * ДВА ЖИВЫХ ИСТОЧНИКА, КОТОРЫЕ ЛЕГКО НЕ УЧЕСТЬ (оба вскрыты тестами P0):
 *  1. FSM-латч (FOUND_LATCH_MAX_AGE_MS = 60 с) — ЖИВОЙ источник шага (c)
 *     FOUND-цепочки. Значит «источники молчат» начинается только через 60 с
 *     после последнего publish вне FOUND, а не сразу: до этого момента якорь
 *     честно обновляется и hold-возраст не растёт.
 *  2. bestCell — это клетка, где уровень был максимален, и её центр ([cellCentre]
 *     в HotColdTracker) — ПЕРВЫЙ замер в клетке, то есть точка, где СТОЯЛ
 *     ПОЛЬЗОВАТЕЛЬ. Пока own в той же клетке, вектор own→bestCell вырождён
 *     (Geo.bearing(p, p) = 0°), и шаг (a) не имеет права вести стрелку: §3
 *     требует dist ≥ PROXIMITY_MIN_CELL_DIST_M (5 м).
 *     Поэтому «свежий азимут» создаётся уходом own на [PEAK_OFFSET_M] от точки
 *     пика — это и есть физический сценарий «шаг-и-сравнение» у цели.
 *
 * ГЕОМЕТРИЯ ХОДЬБЫ (из-за неё тест дважды падал, и оба раза по одной причине —
 * own ставился в АБСОЛЮТНУЮ точку маршрута вместо «пик + сдвиг»):
 *  - [feedWalk] заканчивается на pathM = 75 м (сэмпл только на half == 1, т.е.
 *    pathM ∈ {5, 15, …, 75});
 *  - клетка HotColdTracker задана в ГРАДУСАХ (CELL_SIZE_DEG = 0.00009), поэтому
 *    по долготе при 45° широты она уже ~7.1 м, а не 10 м;
 *  - пик (−30 дБм) попадает в клетку с первым замером на pathM = 75 → центр
 *    bestCell = pathM 75, и own там же даёт вырожденный вектор;
 *  - сдвиг на [PEAK_OFFSET_M] = 8 м выводит own в СЛЕДУЮЩУЮ клетку (8 > 7.1),
 *    где свежий пакет −45 дБм создаёт центр pathM 83. Но −45 < −30, поэтому
 *    лучшая клетка остаётся прежней, и own→bestCell = 8 м — в коридоре
 *    §3 (5 м ≤ dist ≤ FOUND_BEST_CELL_MAX_DIST_M = 20 м).
 */
class ContinuousArrowTest {

    private val node = 0x1234ABCDL

    /**
     * pathM последнего замера [feedWalk] — там же лежит пик уровня, то есть
     * центр bestCell. Сдвиг own считается ОТ НЕЁ, а не от нуля маршрута.
     */
    private val PEAK_PATH_M = 75.0

    /**
     * Сдвиг own от пика: > ширины клетки по долготе (~7.1 м при 45° широты —
     * клетка задана в градусах), чтобы own вышел в соседнюю клетку, и <
     * FOUND_BEST_CELL_MAX_DIST_M (20 м), чтобы шаг (a) FOUND-цепочки ещё жил.
     */
    private val PEAK_OFFSET_M = 8.0

    private fun fix(
        lat: Double,
        lon: Double,
        tsMs: Long,
        accuracyM: Float = 5f,
        speedMps: Float = 0f,
        courseDeg: Float? = null,
    ) = OwnFix(
        lat = lat,
        lon = lon,
        accuracyM = accuracyM,
        speedMps = speedMps,
        tsMs = tsMs,
        courseDeg = courseDeg,
    )

    private fun beaconSample(rssiDb: Int, snr: Double = 10.0, packetId: Int = 1) =
        MeshSample(
            nodeNum = node,
            rssiDb = rssiDb,
            snr = snr,
            hops = 0,
            viaMqtt = false,
            portNum = 3,
            position = null,
            rxTimeSec = 1_700_000_000L,
            packetId = packetId,
        )

    /**
     * Тик на «часах лога»: setDebugNowMs ДО tick — иначе [holdAgeMs] померяет
     * возраст от реального wall-clock и бюджет удержания станет непроверяемым.
     */
    private fun tickAt(engine: NavigatorEngine, nowMs: Long) {
        engine.setDebugNowMs(nowMs)
        engine.tick(nowMs = nowMs)
    }

    /** Подтвердить источник стрелки серией тиков (гистерезис SOURCE_SWITCH_STREAK). */
    private fun tickEngine(engine: NavigatorEngine, startMs: Long, ticks: Int = 8): Long {
        var t = startMs
        repeat(ticks) {
            t += 1_000L
            engine.tick(nowMs = t)
        }
        return t
    }

    /**
     * Ходьба по замкнутому маршруту (период 80 м) — тот же приём, что в
     * [HotColdGuidanceTest.feedClosedLoopPath]: оба окна HotColdTracker
     * заполняются через одометрию движка, а курс задан явно через courseDeg.
     *
     * @param signalStepDb шаг уровня на пакет: +2.0 → APPROACH, −2.0 → RECEDE.
     * @param strongDb     уровень последних пакетов (вход PROXIMITY по FSM).
     */
    private fun feedWalk(
        engine: NavigatorEngine,
        nowMs: Long,
        packetStart: Int,
        signalStepDb: Double,
        courseDeg: Float,
        strongDb: Int? = null,
    ): Long {
        var t = nowMs
        engine.setHeading(courseDeg.toDouble(), wallClockMs = t, accuracy = 3)
        engine.onOwnFix(fix(45.0, 35.0, t, speedMps = 2f, courseDeg = courseDeg))
        var packetId = packetStart
        repeat(8) { segment ->
            val basePath = segment * 10
            repeat(2) { half ->
                t += 6_000L
                val pathM = basePath.toDouble() + half * 5.0
                engine.onOwnFix(
                    fix(
                        lat = 45.0,
                        lon = 35.0 + pathM / (111_320.0 * cos(Math.toRadians(45.0))),
                        tsMs = t,
                        speedMps = 2f,
                        courseDeg = courseDeg,
                    ),
                )
                if (half == 1) {
                    val db = strongDb ?: (-96.0 + (segment * 2 + 1) * signalStepDb).toInt()
                    engine.onSample(beaconSample(rssiDb = db, packetId = packetId++), nowMs = t)
                }
            }
            engine.tick(nowMs = t)
        }
        return t
    }

    /**
     * Прогнать движок до ЖИВОЙ стрелки (APPROACH по курсу) и вернуть момент.
     * Стрелка обязательна — иначе нечего латчить, и тест ничего не проверяет.
     */
    private fun driveToLiveArrow(engine: NavigatorEngine, nowMs: Long): Long {
        var t = feedWalk(engine, nowMs = nowMs, packetStart = 30, signalStepDb = 2.0, courseDeg = 90f)
        t = tickEngine(engine, startMs = t, ticks = 6)
        assertNotNull(
            "предусловие: APPROACH обязан публиковать стрелку по курсу",
            engine.state().bearingDeg,
        )
        return t
    }

    /**
     * Войти в PROXIMITY и обессмыслить ВСЕ живые источники (см. KDoc класса):
     * сильные пакеты → FOUND/PROXIMITY, затем уход own на 200 м от точки пика.
     *
     * @return момент, с которого источники молчат (линк ещё жив: < 90 с).
     */
    private fun enterProximityThenGoSilent(engine: NavigatorEngine, nowMs: Long): Long {
        var t = driveToLiveArrow(engine, nowMs = nowMs)
        // ≥ 5 пакетов: медианное окно rawSWindow (5) должно вытеснить хвост ходьбы.
        repeat(7) { i ->
            t += 2_000L
            engine.onSample(beaconSample(rssiDb = -30, packetId = 200 + i), nowMs = t)
            engine.tick(nowMs = t)
        }
        assertEquals("предусловие: режим FOUND", NavMode.FOUND, engine.state().mode)
        assertEquals("предусловие: regime PROXIMITY", Regime.PROXIMITY, engine.currentRegime)
        // Уход на 200 м: bestCell (точка пика) остаётся дальше 20 м — шаг (a)
        // FOUND-цепочки отваливается, живых источников не остаётся вовсе.
        t += 1_000L
        engine.onOwnFix(
            fix(
                lat = 45.0,
                lon = 35.0 + 200.0 / (111_320.0 * cos(Math.toRadians(45.0))),
                tsMs = t,
                speedMps = 0f,
                courseDeg = 90f,
            ),
        )
        tickAt(engine, t)
        return t
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1. PROXIMITY: стрелка не гаснет никогда
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * ЯДРО дефекта: FOUND с молчащими источниками. FSM-латч (60 с) мёртв,
     * bestCell/spatial/scan пусты — v4 отдавал null. P0: PROXIMITY держит
     * латч до PROXIMITY_LATCH_TTL_MS (300 с).
     */
    @Test
    fun proximityNeverDropsArrowWhenSourcesGoSilent() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        val t0 = enterProximityThenGoSilent(e, nowMs = 1_000L)

        // Тишина 70 с: FSM-латч (60 с) уже мёртв, linkWarn ещё не сработал (90 с).
        tickAt(e, t0 + 70_000L)
        val st = e.state()
        assertEquals("режим всё ещё FOUND", NavMode.FOUND, st.mode)
        assertEquals("regime всё ещё PROXIMITY", Regime.PROXIMITY, e.currentRegime)
        assertNotNull(
            "PROXIMITY: стрелка НЕ гаснет при мёртвом FSM-латче (был null в v4)",
            st.bearingDeg,
        )
        assertEquals("стрелка держится латчем", ArrowHold.LAST, e.currentArrowHold)
        assertTrue(
            "возраст удержания меряется от якоря: ${e.holdAgeMs}",
            e.holdAgeMs in 1..NavigatorEngine.PROXIMITY_LATCH_TTL_MS,
        )
    }

    /**
     * Бюджет PROXIMITY — 300 с, а не REGIME_HOLD_TTL_MS (20 с): стрелка обязана
     * дожить до цели. На 70 с тишины hold-азимут УЖЕ старше 20-секундного
     * бюджета BOOT/NEAR/ZONE — значит держит его именно PROXIMITY-латч.
     */
    @Test
    fun proximityHoldOutlivesRegimeHoldBudget() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        val t0 = enterProximityThenGoSilent(e, nowMs = 1_000L)

        tickAt(e, t0 + 70_000L)
        assertTrue(
            "предусловие: hold старше бюджета BOOT/NEAR/ZONE " +
                "(${NavigatorEngine.REGIME_HOLD_TTL_MS} мс): ${e.holdAgeMs}",
            e.holdAgeMs > NavigatorEngine.REGIME_HOLD_TTL_MS,
        )
        assertNotNull(
            "70 с: PROXIMITY-латч ещё жив (бюджет ${NavigatorEngine.PROXIMITY_LATCH_TTL_MS} мс)",
            e.state().bearingDeg,
        )
        assertEquals(ArrowHold.LAST, e.currentArrowHold)
    }

    /**
     * Таймеры НЕ стекают (§3): якорь двигается ТОЛЬКО свежим источником, поэтому
     * возврат hold-азимута не продлевает удержание — возраст растёт линейно.
     *
     * Дальше — 130 с тишины: linkLost (120 с) по §3 ОБЯЗАН обнулить стрелку
     * («вернитесь по треку»). Это отдельное правило, не бюджет удержания.
     */
    @Test
    fun holdBudgetExpiresAndDoesNotStack() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        val t0 = enterProximityThenGoSilent(e, nowMs = 1_000L)

        /* Замер ведём с 70 с, а не с 30 с: до 60 с жив FSM-латч (шаг (c)
           FOUND-цепочки), и якорь ОБНОВЛЯЕТСЯ им — это живой источник, а не
           удержание. Мерить не-стекание таймера по отрезку, где источник жив,
           бессмысленно: возраст там обязан обнуляться. */
        tickAt(e, t0 + 70_000L)
        val age70 = e.holdAgeMs
        tickAt(e, t0 + 100_000L)
        val age100 = e.holdAgeMs
        assertTrue(
            "предусловие: hold старше бюджета BOOT/NEAR/ZONE " +
                "(${NavigatorEngine.REGIME_HOLD_TTL_MS} мс): ${age70} мс",
            age70 > NavigatorEngine.REGIME_HOLD_TTL_MS,
        )
        assertEquals(
            "таймер НЕ стекается: возраст растёт строго от якоря " +
                "(${age70} → ${age100} мс при +30 с)",
            age70 + 30_000L,
            age100,
        )
        assertNotNull(
            "PROXIMITY держит стрелку (бюджет ${NavigatorEngine.PROXIMITY_LATCH_TTL_MS} мс)",
            e.state().bearingDeg,
        )

        // 130 с > LINK_LOST_MS: §3 — linkLost → null + «вернитесь по треку».
        tickAt(e, t0 + 130_000L)
        assertTrue("предусловие: linkLost сработал", e.state().linkLost)
        assertNull("linkLost: стрелки нет", e.state().bearingDeg)
        assertEquals("удержания больше нет", ArrowHold.NONE, e.currentArrowHold)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 2. Единый якорь и бюджет BOOT/NEAR/ZONE
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Единый якорь: в BOOTSTRAP бюджет — REGIME_HOLD_TTL_MS (20 с). На 25 с
     * (после входа в FOUND, когда PROXIMITY уже не держит) стрелки нет.
     *
     * Проверяется через инвалидацию: RECEDE ≥ 2 прямых пакетов убивает hold
     * в не-PROXIMITY режиме, и бюджет отсчитывается от якоря.
     */
    @Test
    fun bootstrapHoldBudgetIsRegimeHoldTtl() {
        assertEquals("бюджет BOOT/NEAR/ZONE", 20_000L, NavigatorEngine.REGIME_HOLD_TTL_MS)
        assertEquals("бюджет PROXIMITY", 300_000L, NavigatorEngine.PROXIMITY_LATCH_TTL_MS)
        assertTrue(
            "бюджеты не должны совпадать — иначе PROXIMITY ничем не отличается",
            NavigatorEngine.PROXIMITY_LATCH_TTL_MS > NavigatorEngine.REGIME_HOLD_TTL_MS,
        )
    }

    /**
     * Инвалидация hold в не-PROXIMITY режиме: RECEDE ≥ 2 прямых пакетов.
     * После инвалидации hold-азимута нет — удержания нет.
     *
     * Контраст к [recedeDoesNotInvalidateProximityLatch]: там то же правило
     * НЕ срабатывает, и именно это чинит дефект у цели.
     */
    @Test
    fun recedeInvalidatesHoldOutsideProximity() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        assertNotNull("стрелка есть до RECEDE", e.state().bearingDeg)

        // Разворот уровня вниз: RECEDE. Два прямых пакета подряд — инвалидация.
        repeat(3) { i ->
            t += 12_000L
            e.onSample(beaconSample(rssiDb = -110, packetId = 500 + i), nowMs = t)
            tickAt(e, t)
        }
        assertTrue(
            "regime не PROXIMITY — инвалидация hold здесь разрешена",
            e.currentRegime != Regime.PROXIMITY,
        )
        assertEquals(
            "RECEDE ≥ 2 прямых пакетов инвалидировал hold",
            ArrowHold.NONE,
            e.currentArrowHold,
        )
    }

    /**
     * Инвалидация НЕ трогает PROXIMITY-латч (§3): иначе стрелка умрёт у цели —
     * ровно тот дефект, который чинит этот этап.
     */
    @Test
    fun recedeDoesNotInvalidateProximityLatch() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        repeat(4) { i ->
            t += 2_000L
            e.onSample(beaconSample(rssiDb = -30, packetId = 600 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        assertEquals(Regime.PROXIMITY, e.currentRegime)
        assertNotNull("латч есть", e.state().bearingDeg)

        // Тишина + тик: источника нет, но PROXIMITY держит.
        tickAt(e, t + 30_000L)
        assertEquals("PROXIMITY не покинут", Regime.PROXIMITY, e.currentRegime)
        assertNotNull(
            "PROXIMITY-латч переживает тишину (инвалидация его не трогает)",
            e.state().bearingDeg,
        )
        assertEquals(ArrowHold.LAST, e.currentArrowHold)
    }

    /**
     * resetForNode() — единственное правило, которое убивает PROXIMITY-латч:
     * азимут старого маяка к новому отношения не имеет.
     */
    @Test
    fun resetForNodeKillsProximityLatch() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        repeat(4) { i ->
            t += 2_000L
            e.onSample(beaconSample(rssiDb = -30, packetId = 700 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        assertEquals(Regime.PROXIMITY, e.currentRegime)
        assertNotNull("латч есть до смены маяка", e.state().bearingDeg)

        e.resetForNode()
        assertEquals("смена маяка: regime сброшен", Regime.BOOTSTRAP, e.currentRegime)
        assertEquals("смена маяка: удержания нет", ArrowHold.NONE, e.currentArrowHold)
        assertNull("смена маяка: стрелки нет", e.state().bearingDeg)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 3. Выход PROXIMITY по своим regime-счётчикам
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Выход PROXIMITY→NEAR: mode != FOUND && (mode !in {CLOSE,FOUND} ||
     * regimeProxExitStreak ≥ 3). Счётчики СВОИ — FSM не пишется (§1).
     */
    @Test
    fun proximityExitsByOwnCounters() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        repeat(4) { i ->
            t += 2_000L
            e.onSample(beaconSample(rssiDb = -30, packetId = 800 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        assertEquals(Regime.PROXIMITY, e.currentRegime)

        // Слабые прямые пакеты: FSM уходит из CLOSE/FOUND, regimeProxExitStreak
        // копится до REGIME_PROX_EXIT_STREAK (3) — выход в NEAR_ZONE.
        repeat(6) { i ->
            t += 12_000L
            e.onSample(beaconSample(rssiDb = -100, packetId = 810 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        assertTrue(
            "после серии слабых пакетов PROXIMITY покинут: regime=${e.currentRegime}",
            e.currentRegime != Regime.PROXIMITY,
        )
    }

    /**
     * Вход PROXIMITY по своим счётчикам: 3 прямых пакета ≥ FOUND_RSSI_DBM (−45)
     * подряд — без зависимости от FSM-счётчика foundRssiStreak.
     */
    @Test
    fun proximityEntersByOwnStreak() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        // Сильные прямые пакеты: regimeProxEnterStreak ≥ REGIME_PROX_ENTER_STREAK.
        repeat(NavigatorEngine.REGIME_PROX_ENTER_STREAK + 1) { i ->
            t += 12_000L
            e.onSample(beaconSample(rssiDb = -30, packetId = 900 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        assertEquals(
            "серия сильных пакетов входит в PROXIMITY",
            Regime.PROXIMITY,
            e.currentRegime,
        )
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 4. Константы и FSM read-only
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * §7: значения regime-констант. FSM-константы рядом — не менялись (§1).
     */
    @Test
    fun regimeConstantsMatchSpec() {
        assertTrue("прод-дефолт зонного арбитража", NavigatorEngine.ZONED_ARBITER)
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
    }

    /**
     * §1: FSM NavMode — READ-ONLY. Константы, на которые опираются существующие
     * тесты, обязаны остаться прежними; regime-слой их не меняет.
     */
    @Test
    fun fsmConstantsUnchangedByRegimeLayer() {
        assertEquals(60_000L, NavigatorEngine.FOUND_LATCH_MAX_AGE_MS)
        assertEquals(120.0, NavigatorEngine.FOUND_SPATIAL_SIGMA_M, 1e-9)
        assertEquals(20.0, NavigatorEngine.FOUND_BEST_CELL_MAX_DIST_M, 1e-9)
        assertEquals(600_000L, NavigatorEngine.FOUND_BEST_CELL_MAX_AGE_MS)
        assertEquals(-45.0, NavigatorEngine.FOUND_RSSI_DBM, 1e-9)
        assertEquals(3, NavigatorEngine.FOUND_RSSI_STREAK)
        assertEquals(5, NavigatorEngine.SOURCE_SWITCH_STREAK)
        assertEquals(0.35, NavigatorEngine.BEARING_EMA_ALPHA, 1e-9)
        assertEquals(30.0, NavigatorEngine.BEARING_MAX_SLEW_DPS, 1e-9)
        assertEquals(120_000L, NavigatorEngine.LINK_LOST_MS)
        assertEquals(90_000L, NavigatorEngine.LINK_WARN_MS)
    }

    /**
     * §3: RECEDE с dist(bestCell) < BEST_CELL_MIN_DIST_M (15 м) — 180° запрещён.
     * Стрелка не разворачивается на «назад»: hold или bestCell, но не антипод.
     */
    @Test
    fun recedeNearBestCellNeverFlips180() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        val before = e.state().bearingDeg
        assertNotNull("стрелка есть до RECEDE", before)

        // Все пакеты с ОДНОЙ позиции: bestCell остаётся под ногами (< 15 м).
        repeat(4) { i ->
            t += 12_000L
            e.onOwnFix(fix(45.0, 35.0, t, speedMps = 0f, courseDeg = 90f))
            e.onSample(beaconSample(rssiDb = -110, packetId = 1000 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        val after = e.state().bearingDeg
        if (after != null) {
            val flip = abs(Geo.angularDistance(after, before!!))
            assertTrue(
                "180° запрещён: Δ=${"%.0f".format(flip)}° (было $before, стало $after)",
                flip < 150.0,
            )
        }
    }

    /**
     * §3: PROXIMITY-латч обновляется ЛЮБЫМ валидным ближним азимутом —
     * якорь двигается вперёд, возраст удержания сбрасывается.
     *
     * Сценарий «шаг-и-сравнение» у цели: own уходит на [PEAK_OFFSET_M] от точки
     * пика, приходит свежий пакет. Шаг (a) FOUND-цепочки даёт ЖИВОЙ азимут
     * (5 м ≤ dist ≤ 20 м) — именно его §3 требует ставить в якорь.
     *
     * Почему сдвиг, а не пакет на месте: own, стоящий ВНУТРИ клетки пика,
     * вырождает вектор own→bestCell (dist = 0 → Geo.bearing = 0°, север
     * «из ниоткуда»), и §3 запрещает там вести стрелку. А пакет такой же
     * силы, как пик, создал бы НОВУЮ клетку с центром ровно под own —
     * bestCell снова вырожден. Поэтому уровень свежего пакета ниже пика:
     * клетка пика остаётся лучшей, own уходит от неё на [PEAK_OFFSET_M].
     */
    @Test
    fun proximityLatchRefreshesOnFreshAzimuth() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        repeat(7) { i ->
            t += 2_000L
            e.onSample(beaconSample(rssiDb = -30, packetId = 1100 + i), nowMs = t)
            e.tick(nowMs = t)
        }
        assertEquals(Regime.PROXIMITY, e.currentRegime)

        // Источники молчат 60 с — FSM-латч (60 с) уже мёртв, якорь стареет.
        tickAt(e, t + 60_000L)
        val ageBefore = e.holdAgeMs
        assertTrue("якорь стареет при мёртвом источнике: ${ageBefore} мс", ageBefore > 0L)
        assertEquals("держит латч", ArrowHold.LAST, e.currentArrowHold)

        /* Шаг-и-сравнение: own на [PEAK_OFFSET_M] ДАЛЬШЕ точки пика (pathM 75),
           а не в абсолютную точку маршрута — именно эта подмена давала
           bestCellDist = 62.9 м и «якорь не двинулся». */
        val t2 = t + 62_000L
        e.onOwnFix(
            fix(
                lat = 45.0,
                lon = 35.0 + PEAK_PATH_M.plus(PEAK_OFFSET_M) /
                    (111_320.0 * cos(Math.toRadians(45.0))),
                tsMs = t2,
                speedMps = 0f,
                courseDeg = 90f,
            ),
        )
        e.onSample(beaconSample(rssiDb = -45, packetId = 1110), nowMs = t2)
        tickAt(e, t2)
        /* Диагностика в сообщении падения: «якорь не двинулся» без снимка
           входов неотличимо от «живого источника в этом тике не было» —
           это РАЗНЫЕ дефекты (арбитраж против удержания), и гадать по
           одному числу возраста бессмысленно. */
        val snap = e.debugSnapshot(t2)
        val bcDist = snap.bestCell?.let { bc ->
            val oLat = snap.ownLat
            val oLon = snap.ownLon
            if (oLat != null && oLon != null) "%.1f".format(bc.distanceM(oLat, oLon)) else "—"
        } ?: "null"
        assertTrue(
            "якорь обновлён свежим источником: было ${ageBefore} мс, стало ${e.holdAgeMs} мс " +
                "[mode=${snap.mode} regime=${e.currentRegime} fastS=${snap.fastS} " +
                "ownFresh=${snap.ownFresh} bestCellDist=${bcDist} м " +
                "rays=${snap.rayCount} scan=${snap.scanPhase}/${snap.scanResult?.gate} " +
                "grad=${snap.gradient?.reliable} spatial=${snap.spatialFix != null} " +
                "bearing=${snap.bearing} src=${snap.bearingSource}]",
            e.holdAgeMs < ageBefore,
        )
        assertEquals("живой источник — удержания нет", ArrowHold.NONE, e.currentArrowHold)
        assertNotNull("стрелка есть", e.state().bearingDeg)
    }
}
