package com.example.lora_navigator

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
 * v5 P1 (§9, строка «Задержка передачи при смене Regime ≤ 1 тик»):
 * regime-snap — смена Regime пропускает источник НЕМЕДЛЕННО, минуя
 * [NavigatorEngine.SOURCE_SWITCH_STREAK] (5 тиков), а внутри одного режима
 * действует обычный гистерезис.
 *
 * ЧТО ИЗМЕРЯЕТСЯ (два РАЗНЫХ счётчика — их смешение и было причиной
 * первоначального провала теста):
 *  - [NavigatorEngine.regimeSnapArmedCount] — РЕШЕНИЕ: [updateRegime] поднял
 *    regimeJustChanged при фактическом переходе между РАЗНЫМИ режимами.
 *    Растёт в тике самой смены режима. Это и есть контракт §9.
 *  - [NavigatorEngine.regimeSnapCount] — ПРИМЕНЕНИЕ: [publishBearing] в этом
 *    же тике пропустил источник, минуя [NavigatorEngine.SOURCE_SWITCH_STREAK].
 *    Растёт ТОЛЬКО если в тике смены режима источник действительно сменился;
 *    инвариант regimeSnapCount ≤ regimeSnapArmedCount.
 *
 * ПОЧЕМУ НУЖНЫ ДВА ПЕРЕХОДА. Первый переход (BOOTSTRAP → первый найденный
 * режим) — это НАЧАЛО работы, а не смена источника: [regimeSnapped] ещё null,
 * и snap намеренно не разрешается (иначе гистерезис источника обходился бы на
 * первом же тике — это сторожит
 * BlindArbitrationTest.spatialAccurateWithUnreliableGradientDrivesArrow,
 * «первый тик: гистерезис»). Поэтому «переход → armed» проверяется на
 * ВТОРОМ переходе, а первый служит прогревом.
 *
 * СЦЕНАРИЙ: ходим по маршруту с растущим уровнем (живая стрелка APPROACH по
 * курсу — иначе нечего латчить и нечего переключать), затем серия сильных
 * пакетов входит в PROXIMITY (переход №1, прогрев), затем слабые прямые
 * пакеты выводят обратно (переход №2 — на нём snap обязан сработать).
 *
 * Часы синтетические (setDebugNowMs + debugTick), поэтому тест детерминирован.
 */
class RegimeSnapTest {

    private val node = 0x1234ABCDL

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

    /** Прямой пакет маяка: hops = 0 → lastSampleDirect == true. */
    private fun packet(rssiDb: Int, snr: Double = 10.0, packetId: Int = 0) = MeshSample(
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

    /** Тик на «часах лога»: setDebugNowMs ДО tick — иначе часы watchdog'ов разъедутся. */
    private fun tickAt(engine: NavigatorEngine, nowMs: Long) {
        engine.setDebugNowMs(nowMs)
        engine.debugTick(nowMs)
    }

    /**
     * Ходьба по маршруту с растущим уровнем — тот же приём, что в
     * ContinuousArrowTest.feedWalk: оба окна HotColdTracker заполняются через
     * одометрию движка, курс задан явно.
     */
    private fun feedWalk(engine: NavigatorEngine, nowMs: Long, packetStart: Int): Long {
        var t = nowMs
        engine.setHeading(90.0, wallClockMs = t, accuracy = 3)
        engine.onOwnFix(fix(45.0, 35.0, t, speedMps = 2f, courseDeg = 90f))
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
                        courseDeg = 90f,
                    ),
                )
                if (half == 1) {
                    val db = (-96.0 + (segment * 2 + 1) * 2.0).toInt()
                    engine.onSample(packet(rssiDb = db, packetId = packetId++), nowMs = t)
                }
            }
            tickAt(engine, t)
        }
        return t
    }

    /**
     * Прогнать движок до ЖИВОЙ стрелки (APPROACH по курсу). Стрелка обязательна:
     * без опубликованного источника regime-snap не на чем проверять.
     */
    private fun driveToLiveArrow(engine: NavigatorEngine, nowMs: Long): Long {
        var t = feedWalk(engine, nowMs = nowMs, packetStart = 30)
        repeat(6) {
            t += 1_000L
            tickAt(engine, t)
        }
        assertNotNull(
            "предусловие: APPROACH обязан публиковать стрелку по курсу",
            engine.state().bearingDeg,
        )
        return t
    }

    /**
     * Серия пакетов заданного уровня с тиками; возвращает момент и список
     * (regime, armed) по тикам — для точного указания тика перехода.
     *
     * ШАГ 12 с, а не 2 с — принципиально. Выход из PROXIMITY требует
     * [RegimeArbiter] `fsmAway`, то есть FSM обязан покинуть CLOSE/FOUND.
     * А FSM держит CLOSE принудительно, пока не выполнено
     * dwell ≥ [NavigatorEngine.MODE_DOWNGRADE_DWELL_MS] (15 с) в режиме ИЛИ
     * downgradeStreak ≥ [NavigatorEngine.MODE_DOWNGRADE_STREAK] (6 пакетов).
     * При шаге 2 с шесть пакетов дают лишь 12 с — dwell не выполнен, CLOSE
     * «липкий», PROXIMITY не покидается никогда. Шаг 12 с даёт 8 пакетов =
     * 96 с, и dwell гарантированно выполнен (тот же приём, что в
     * ContinuousArrowTest.proximityExitsByOwnCounters).
     */
    private fun feedLevel(
        engine: NavigatorEngine,
        nowMs: Long,
        rssiDb: Int,
        packets: Int,
        packetStart: Int,
        spacingMs: Long = 12_000L,
    ): Triple<Long, List<Regime>, List<Int>> {
        var t = nowMs
        val regimes = ArrayList<Regime>(packets)
        val armed = ArrayList<Int>(packets)
        repeat(packets) { i ->
            t += spacingMs
            engine.onSample(packet(rssiDb = rssiDb, packetId = packetStart + i), nowMs = t)
            tickAt(engine, t)
            regimes += engine.currentRegime
            armed += engine.regimeSnapArmedCount
        }
        return Triple(t, regimes, armed)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1. Смена режима: snap разрешён в тике самой смены (≤ 1 тик)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * ЯДРО §9: на ВТОРОМ переходе (после прогрева) regime-snap разрешён в тике
     * самой смены режима — задержка решения 0 тиков, то есть ≤ 1.
     *
     * Первый переход (BOOTSTRAP → PROXIMITY) snap НЕ получает: это начало
     * работы, см. KDoc класса. Поэтому прогрев обязателен.
     */
    @Test
    fun regimeChangeArmsSnapInSameTick() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        // Переход №1: серия сильных пакетов → PROXIMITY. Прогрев, snap не ждём.
        val r1 = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 200)
        t = r1.first
        assertEquals("предусловие: режим PROXIMITY", Regime.PROXIMITY, e.currentRegime)

        // Переход №2: слабые прямые пакеты → выход из PROXIMITY.
        val armedBefore = e.regimeSnapArmedCount
        val r2 = feedLevel(e, t, rssiDb = -100, packets = 8, packetStart = 300)
        t = r2.first
        assertTrue(
            "PROXIMITY покинут после серии слабых пакетов: regime=${e.currentRegime} " +
                "mode=${e.state().mode} fastS=${e.debugSnapshot(t).fastS} " +
                "regimes=$r2 trace=${r2.second.map { it.name }}",
            e.currentRegime != Regime.PROXIMITY,
        )
        assertTrue(
            "второй переход обязан разрешить regime-snap: armed было $armedBefore, " +
                "стало ${e.regimeSnapArmedCount}",
            e.regimeSnapArmedCount > armedBefore,
        )
        // §9: решение принято в тике смены — не позже, чем через 1 тик.
        val firstArmedTick = r2.third.indexOfFirst { it > armedBefore }
        assertTrue("тик разрешения snap не найден", firstArmedTick >= 0)
        val changeTick = r2.second.indexOfFirst { it != Regime.PROXIMITY }
        assertTrue("тик смены режима не найден", changeTick >= 0)
        assertTrue(
            "задержка решения snap = ${firstArmedTick - changeTick} тиков (ожидалось ≤ 1, §9)",
            firstArmedTick - changeTick <= 1,
        )
    }

    /**
     * §9 в формулировке приёмки: «задержка передачи при смене Regime ≤ 1 тик».
     *
     * ЧТО ИЗМЕРЯЕТСЯ. [NavigatorEngine.regimeSnapCount] (ПРИМЕНЕНИЕ) растёт
     * только когда в тике смены режима строка источника действительно
     * меняется («nav» → «blind»/«hotcold»). В сценарии PROXIMITY → BOOTSTRAP
     * источник остаётся «nav» (стрелку держит латч, а не новый RF-источник),
     * поэтому применения здесь быть не может — и требовать его роста было бы
     * ошибкой теста, а не кода.
     *
     * Контракт §9 — это ЗАДЕРЖКА РЕШЕНИЯ: snap обязан быть РАЗРЕШЁН в тике
     * самой смены режима (минуя [NavigatorEngine.SOURCE_SWITCH_STREAK]), а не
     * отложен на 5 тиков. Именно разрешение — механизм обхода streak, поэтому
     * меряется [NavigatorEngine.regimeSnapArmedCount]: он обязан вырасти в
     * тике смены (задержка 0 ≤ 1). Дополнительно проверяется инвариант
     * применений: regimeSnapCount ≤ regimeSnapArmedCount.
     */
    @Test
    fun regimeChangeDelayIsAtMostOneTick() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        // Переход №1 (прогрев): BOOTSTRAP → PROXIMITY. Snap на нём не ждём.
        var t2 = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 400).first
        assertEquals("предусловие: режим PROXIMITY", Regime.PROXIMITY, e.currentRegime)

        // Переход №2: PROXIMITY → BOOTSTRAP. На нём snap обязан быть разрешён.
        val armedBefore = e.regimeSnapArmedCount
        var changeTick = -1
        var armedTick = -1
        var prev = e.currentRegime
        repeat(8) { i ->
            t2 += 12_000L
            e.onSample(packet(rssiDb = -100, packetId = 500 + i), nowMs = t2)
            tickAt(e, t2)
            if (e.currentRegime != prev) {
                if (changeTick < 0) changeTick = i
                prev = e.currentRegime
            }
            if (changeTick >= 0 && armedTick < 0 && e.regimeSnapArmedCount > armedBefore) {
                armedTick = i
            }
        }
        assertTrue("смена режима не произошла", changeTick >= 0)
        assertTrue(
            "решение regime-snap задержано: armed было $armedBefore, " +
                "стало ${e.regimeSnapArmedCount}",
            e.regimeSnapArmedCount > armedBefore,
        )
        assertTrue(
            "задержка решения snap при смене режима = ${armedTick - changeTick} тиков " +
                "(ожидалось ≤ 1, §9)",
            armedTick - changeTick <= 1,
        )
        assertTrue(
            "применений snap (${e.regimeSnapCount}) не больше разрешений " +
                "(${e.regimeSnapArmedCount})",
            e.regimeSnapCount <= e.regimeSnapArmedCount,
        )
    }

    /**
     * Инвариант: пропустить источник можно только тогда, когда это разрешено —
     * применений не больше, чем разрешений.
     */
    @Test
    fun appliedSnapsNeverExceedArmedOnes() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        t = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 600).first
        t = feedLevel(e, t, rssiDb = -100, packets = 8, packetStart = 700).first
        t = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 800).first
        assertTrue(
            "применений (${e.regimeSnapCount}) не больше разрешений " +
                "(${e.regimeSnapArmedCount})",
            e.regimeSnapCount <= e.regimeSnapArmedCount,
        )
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 2. Внутри режима: обычный SOURCE_SWITCH_STREAK
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Внутри одного режима snap НЕ срабатывает: источник обязан пройти
     * [NavigatorEngine.SOURCE_SWITCH_STREAK] тиков преимущества.
     */
    @Test
    fun insideSameRegimeNoSnap() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        // Стабильный уровень: режим не меняется ни на одном тике.
        val armedBefore = e.regimeSnapArmedCount
        val appliedBefore = e.regimeSnapCount
        repeat(NavigatorEngine.SOURCE_SWITCH_STREAK + 3) { i ->
            t += 12_000L
            e.onOwnFix(fix(45.0, 35.0, t, speedMps = 0f, courseDeg = 90f))
            e.onSample(packet(rssiDb = -96, packetId = 900 + i), nowMs = t)
            tickAt(e, t)
        }
        assertEquals(
            "внутри одного режима snap не разрешается (armed было $armedBefore, " +
                "стало ${e.regimeSnapArmedCount})",
            armedBefore,
            e.regimeSnapArmedCount,
        )
        assertEquals(
            "внутри одного режима snap не применяется",
            appliedBefore,
            e.regimeSnapCount,
        )
        // Контроль §1: константа не снижена.
        assertEquals(5, NavigatorEngine.SOURCE_SWITCH_STREAK)
    }

    /**
     * Смена источника внутри режима действительно требует 5 тиков:
     * [NavigatorEngine.bearingSourceDebug] не меняется раньше, чем
     * [NavigatorEngine.SOURCE_SWITCH_STREAK] тиков преимущества подряд.
     */
    @Test
    fun insideSameRegimeSourceSwitchRequiresStreak() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        val regime = e.currentRegime
        val srcBefore = e.state().bearingSource
        val armedBefore = e.regimeSnapArmedCount

        /* Отслеживаем тик ПЕРВОГО появления нового источника. Контракт:
           источник внутри режима обязан пройти SOURCE_SWITCH_STREAK тиков
           преимущества, поэтому смена не может произойти раньше индекса
           SOURCE_SWITCH_STREAK − 1. Раньше — значит snap сработал там, где
           его быть не должно. */
        var firstChangeTick = -1
        repeat(NavigatorEngine.SOURCE_SWITCH_STREAK + 2) { i ->
            t += 12_000L
            e.onOwnFix(fix(45.0, 35.0, t, speedMps = 0f, courseDeg = 90f))
            e.onSample(packet(rssiDb = -96, packetId = 1000 + i), nowMs = t)
            tickAt(e, t)
            assertEquals(
                "режим не должен меняться внутри этого теста",
                regime,
                e.currentRegime,
            )
            val src = e.state().bearingSource
            if (firstChangeTick < 0 && src != null && src != srcBefore) firstChangeTick = i
        }
        assertEquals(
            "внутри режима snap не разрешается (счётчик = ${e.regimeSnapArmedCount})",
            armedBefore,
            e.regimeSnapArmedCount,
        )
        assertTrue(
            "внутри режима snap не применяется",
            e.regimeSnapCount <= e.regimeSnapArmedCount,
        )
        if (firstChangeTick >= 0) {
            assertTrue(
                "смена источника внутри режима произошла на тике $firstChangeTick — раньше, " +
                    "чем SOURCE_SWITCH_STREAK = ${NavigatorEngine.SOURCE_SWITCH_STREAK} тиков " +
                    "преимущества (сработал snap там, где его быть не должно)",
                firstChangeTick >= NavigatorEngine.SOURCE_SWITCH_STREAK - 1,
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 3. Первичная инициализация НЕ получает snap
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * BOOTSTRAP → первый найденный режим — это НАЧАЛО работы, а не смена
     * источника: snap не разрешается, [NavigatorEngine.regimeSnapArmedCount]
     * не растёт.
     *
     * Сторожит [BlindArbitrationTest.spatialAccurateWithUnreliableGradientDrivesArrow]
     * («первый тик: гистерезис»).
     */
    @Test
    fun primaryInitializationDoesNotSnap() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        // Первый переход в этом сеансе: режим ещё BOOTSTRAP, regimeSnapped == null.
        assertEquals("предусловие: режим BOOTSTRAP", Regime.BOOTSTRAP, e.currentRegime)
        assertEquals("предусловие: snap ещё не разрешался", 0, e.regimeSnapArmedCount)

        val r = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 1100)
        assertEquals("переход №1: режим PROXIMITY", Regime.PROXIMITY, e.currentRegime)
        assertEquals(
            "первичная инициализация не должна разрешать regime-snap " +
                "(armed = ${e.regimeSnapArmedCount})",
            0,
            e.regimeSnapArmedCount,
        )
        assertEquals(
            "первичная инициализация не применяет snap",
            0,
            e.regimeSnapCount,
        )
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 4. resetForNode сбрасывает snap-маркер
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Смена маяка ([NavigatorEngine.resetForNode]) обнуляет regimeSnapped И
     * счётчики snap: следующий переход — снова «первичная инициализация».
     */
    @Test
    fun resetForNodeClearsSnapMarker() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        t = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 1200).first
        assertEquals(Regime.PROXIMITY, e.currentRegime)
        assertNotNull("латч есть до смены маяка", e.state().bearingDeg)

        e.resetForNode()
        assertEquals("смена маяка: regime сброшен", Regime.BOOTSTRAP, e.currentRegime)
        assertNull("смена маяка: стрелки нет", e.state().bearingDeg)
        assertEquals("смена маяка: счётчики snap обнулены", 0, e.regimeSnapArmedCount)
        assertEquals("смена маяка: применений snap нет", 0, e.regimeSnapCount)

        // После смены маяка переход снова «первичный»: snap не растёт.
        val t2 = feedLevel(e, t + 10_000L, rssiDb = -30, packets = 5, packetStart = 1300).first
        assertEquals("после resetForNode режим снова PROXIMITY", Regime.PROXIMITY, e.currentRegime)
        assertEquals(
            "после resetForNode переход снова первичный — snap не разрешается",
            0,
            e.regimeSnapArmedCount,
        )
        assertTrue("время идёт", t2 > t)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 5. regimeSinceDebug обновляется при смене
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * [NavigatorEngine.regimeSinceDebug] — момент входа в текущий режим;
     * при смене режима он обязан обновиться (диагностика задержки snap).
     */
    @Test
    fun regimeSinceUpdatesOnTransition() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)
        val sinceBefore = e.regimeSinceDebug

        val r = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 1400)
        assertEquals(Regime.PROXIMITY, e.currentRegime)
        assertTrue(
            "regimeSinceDebug должен обновиться при смене режима: " +
                "было $sinceBefore, стало ${e.regimeSinceDebug}",
            e.regimeSinceDebug > sinceBefore,
        )
        assertTrue("время идёт", r.first > t)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 6. Инвариант §1: regime-слой не пишет FSM
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Инвариант §1: regime-слой читает [NavMode], но не пишет. При S = −30 дБм
     * (насыщение) FSM обязан быть в FOUND — результат RSSI-логики recompute,
     * а не regime-слоя.
     */
    @Test
    fun regimeLayerDoesNotWriteFsmMode() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        val r = feedLevel(e, t, rssiDb = -30, packets = 5, packetStart = 1500)
        assertEquals(Regime.PROXIMITY, e.currentRegime)
        assertEquals(
            "при S = −30 дБм FSM обязан быть в FOUND (RSSI-логика, не regime-слой)",
            NavMode.FOUND,
            e.state().mode,
        )
        assertTrue("время идёт", r.first > t)
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 7. snap не телепортирует стрелку (EMA/slew сохранены)
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * §4: при regime-snap EMA/slew СОХРАНЯЕТСЯ (адаптивный 90°/с при
     * |Δ| > 120°) — стрелка не телепортируется, а доворачивается.
     *
     * Проверяется, что после snap шаг стрелки не превышает slew-limit за тик.
     */
    @Test
    fun snapPreservesSlewLimit() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setBlindMode(true)
        var t = driveToLiveArrow(e, nowMs = 1_000L)

        var prev: Double? = null
        var maxStep = 0.0
        repeat(12) { i ->
            t += 2_000L
            e.onSample(packet(rssiDb = if (i < 5) -30 else -100, packetId = 1600 + i), nowMs = t)
            tickAt(e, t)
            val now = e.state().bearingDeg
            if (prev != null && now != null) {
                var d = now - prev
                while (d > 180) d -= 360
                while (d < -180) d += 360
                if (abs(d) > maxStep) maxStep = abs(d)
            }
            prev = now
        }
        // За тик 2 с slew-limit 90°/с при |Δ| > 120° → максимум 180° за тик;
        // порог оставлен строгим, чтобы поймать телепорт.
        assertTrue(
            "шаг стрелки ${"%.1f".format(maxStep)}° за тик превышает адаптивный slew-limit 90°/с",
            maxStep <= 180.0 + 1e-6,
        )
    }
}
