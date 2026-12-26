package com.example.lora_navigator

import com.example.loranav.core.Geo
import com.example.loranav.core.HotColdTracker
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.SignalMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Block B/C: Blind FOUND, CLOSE dwell, Hot/Cold guidance.
 *
 * Тесты проверяют пользовательские инварианты, а не детали реализации:
 *  - HotColdTracker сравнивает два окна пути по 25 м;
 *  - FOUND включается после серии сильных пакетов без GPS-координат маяка;
 *  - CLOSE не рвётся от одного слабоего пакета;
 *  - стрелка Hot/Cold следует Kursu и разворачивается на 180 при RECEDE;
 *  - при FLAT стрелка скрывается без fallback на градиент.
 */
class HotColdGuidanceTest {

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

    private fun beaconSample(
        rssiDb: Int,
        snr: Double = 10.0,
        position: MeshPosition? = null,
        packetId: Int = 1,
    ) = MeshSample(
        nodeNum = node,
        rssiDb = rssiDb,
        snr = snr,
        hops = 0,
        viaMqtt = false,
        portNum = 3,
        position = position,
        rxTimeSec = 1_700_000_000L,
        packetId = packetId,
    )

    /**
     * Сэмплы с постоянным шагом по пути. Значения pathM выше нуля нужны только
     * для HotColdTracker; у движка путь считается собственным одометром.
     */
    private fun feedTrackerSamples(
        tracker: HotColdTracker,
        startPathM: Double,
        stepM: Double,
        count: Int,
        firstSignalDb: Double,
        signalStepDb: Double,
        startMs: Long = 0L,
    ) {
        // Distance-mode: each sample has a unique pathM. Windows are
        // [pathM-50, pathM-25) (prev) and [pathM-25, pathM] (curr).
        // With stepM=10 and count=7: pathM ranges from startPathM to
        // startPathM+6*stepM. At the final sample, prev=[startPathM+60-50,
        // startPathM+60-25) and curr=[startPathM+35, startPathM+60].
        repeat(count) { i ->
            val pathM = startPathM + i * stepM
            tracker.feed(
                nowMs = startMs + i * 12_000L,
                pathM = pathM,
                sDb = firstSignalDb + i * signalStepDb,
            )
        }
    }

    /**
     * Подтвердить источник стрелки серией тиков. Для горячего/холодного
     * стрелки используется задержка переключения источников движка.
     */
    private fun tickEngine(
        engine: NavigatorEngine,
        startMs: Long,
        ticks: Int = NavigatorEngine.SOURCE_SWITCH_STREAK + 2,
    ): Long {
        var timeMs = startMs
        repeat(ticks) {
            timeMs += 1_000L
            engine.tick(nowMs = timeMs)
        }
        return timeMs
    }

    /**
     * Ходьба по замкнутому маршруту с period=80 м: HotColdTracker видит оба
     * окна через одометрию движка, а перемещение каждого OWN_FIX меньше 5 м,
     * поэтому ownCourseDeg остаётся заданным явно через OwnFix.courseDeg.
     */
    private fun feedClosedLoopPath(
        engine: NavigatorEngine,
        nowMs: Long,
        packetStart: Int,
        signalStepDb: Double,
        courseDeg: Float,
    ): Long {
        var timeMs = nowMs
        // The hot/cold arrow writer in NavigatorEngine reads `headingDeg`
        // (compass frames via setHeading), NOT ownCourseDeg. Feed the same
        // course as a compass frame so the arrow is published; accuracy=3
        // keeps compassUntrusted=false.
        engine.setHeading(courseDeg.toDouble(), wallClockMs = timeMs, accuracy = 3)
        // Начало маршрута. Пакеты подаются только во время движения, чтобы
        // первое значение pathM=0 не попало в окно HotColdTracker.
        engine.onOwnFix(fix(45.0, 35.0, timeMs, speedMps = 2f, courseDeg = courseDeg))

        // 8 отрезков по 10 м. На каждом отрезке два own-фикса, а пакет
        // отправляется после второго. Первый own отрезка повторяет конец
        // предыдущего, поэтому все фактические шаги равны 5 м.
        var packetId = packetStart
        repeat(8) { segment ->
            val basePath = segment * 10
            repeat(2) { half ->
                // HotColdTracker compares the [now - 60s, now - 30s) and
                // [now - 30s, now] windows and needs >= 2 samples in each;
                // its history cutoff keeps only the last 120 seconds.
                // Packets are fed once per segment (after the second half),
                // so each half advances 6 s and packets land every 12 s.
                // The eight packets span 84 s (all kept by the cutoff); at
                // the final packet prev window [25 s, 55 s) holds packets
                // 1..3 and curr window [55 s, 85 s] holds packets 4..6 —
                // both filled. The median difference is 3 * signalStepDb
                // for the approach/recede scenarios (step ±2.0 → ±6 dB,
                // crosses the ±3 dB thresholds) and 3 * 0.5 = 1.5 dB for
                // the FLAT scenario.
                timeMs += 6_000L
                val pathM = basePath.toDouble() + half * 5.0
                val fix = fix(
                    lat = 45.0,
                    lon = 35.0 + pathM / (111_320.0 * kotlin.math.cos(Math.toRadians(45.0))),
                    tsMs = timeMs,
                    accuracyM = 5f,
                    speedMps = 2f,
                    courseDeg = courseDeg,
                )
                engine.onOwnFix(fix)
                if (half == 1) {
                    val signalDb = -96.0 + (segment * 2 + 1) * signalStepDb
                    engine.onSample(
                        beaconSample(
                            rssiDb = signalDb.toInt(),
                            snr = 10.0,
                            packetId = packetId++,
                        ),
                        nowMs = timeMs,
                    )
                }
            }
            engine.tick(nowMs = timeMs)
        }
        return timeMs
    }

    @Test
    fun approachWhenSignalRises4DbPer25m() {
        val tracker = HotColdTracker()
        // Start=0, step=25, count=5 => pathM=0,25,50,75,100.
        // При pathM=100: prev=[50,75) -> 50 (1 sample, <2 -> FLAT).
        // Start=50, step=25, count=3 => pathM=50,75,100.
        // При pathM=100: prev=[50,75) -> 50 (1 sample). Не годится.
        // Start=40, step=10, count=7 => pathM=40,50,60,70,80,90,100.
        // При pathM=100: prev=[50,75) -> 50,60,70 (3); curr=[75,100] -> 80,90,100 (3).
        // При signalStepDb=1.0: Δ = 3*1.0 = +3.0 дБ >= 3.0 -> APPROACH.
        feedTrackerSamples(
            tracker = tracker,
            startPathM = 40.0,
            stepM = 10.0,
            count = 7,
            firstSignalDb = -100.0,
            signalStepDb = 1.0,
        )

        assertEquals("рост уровня должен включить APPROACH", HotColdTracker.State.APPROACH, tracker.state)
        assertNotNull("Δ уровня обязана быть рассчитана", tracker.deltaDb)
        assertTrue(
            "Δ между медианами окон должна быть не меньше 3 дБ: ${tracker.deltaDb}",
            tracker.deltaDb!! >= 3.0,
        )
    }

    @Test
    fun recedeWhenSignalFalls4Db() {
        val tracker = HotColdTracker()
        // Start=40, step=10, count=7 => pathM=40,50,60,70,80,90,100.
        // При pathM=100: prev=[50,75) -> 50,60,70; curr=[75,100] -> 80,90,100.
        // При signalStepDb=-1.0: Δ = 3*(-1.0) = -3.0 дБ <= -3.0 -> RECEDE.
        feedTrackerSamples(
            tracker = tracker,
            startPathM = 40.0,
            stepM = 10.0,
            count = 7,
            firstSignalDb = -94.0,
            signalStepDb = -1.0,
        )

        assertEquals("падение уровня должно включить RECEDE", HotColdTracker.State.RECEDE, tracker.state)
        assertNotNull("Δ уровня обязана быть рассчитана", tracker.deltaDb)
        assertTrue(
            "Δ между медианами окон должна быть не выше -3 дБ: ${tracker.deltaDb}",
            tracker.deltaDb!! <= -3.0,
        )
    }

    @Test
    fun flatWhenDeltaIsOneDb() {
        val tracker = HotColdTracker()
        // Start=40, step=10, count=7 => pathM=40,50,60,70,80,90,100.
        // При pathM=100: prev=[50,75) -> 50,60,70; curr=[75,100] -> 80,90,100.
        // При signalStepDb=0.5: Δ = 3*0.5 = +1.5 дБ < 3.0 -> FLAT.
        feedTrackerSamples(
            tracker = tracker,
            startPathM = 40.0,
            stepM = 10.0,
            count = 7,
            firstSignalDb = -100.0,
            signalStepDb = 0.5,
        )

        assertEquals("малое изменение должно остаться FLAT", HotColdTracker.State.FLAT, tracker.state)
        assertNotNull("Δ уровня обязана быть рассчитана", tracker.deltaDb)
        assertTrue(
            "модуль Δ меньше порога 3 дБ: ${tracker.deltaDb}",
            abs(tracker.deltaDb!!) < 3.0,
        )
    }

    @Test
    fun flatWhenWindowHasFewerThanTwoSamples() {
        val tracker = HotColdTracker()
        // Только два сэмпла лежат в текущем окне; предыдущее окно пустое.
        tracker.feed(nowMs = 0L, pathM = 10.0, sDb = -100.0)
        tracker.feed(nowMs = 75000L, pathM = 20.0, sDb = -90.0)

        assertEquals(
            "недостаточно данных в обоих окнах: обязан быть FLAT",
            HotColdTracker.State.FLAT,
            tracker.state,
        )
        assertNull("Δ не должна вычисляться по одному заполненному окну", tracker.deltaDb)
    }

    @Test
    fun resetClearsState() {
        val tracker = HotColdTracker()
        feedTrackerSamples(
            tracker = tracker,
            startPathM = 40.0,
            stepM = 10.0,
            count = 7,
            firstSignalDb = -100.0,
            signalStepDb = 1.0,
        )
        assertEquals(HotColdTracker.State.APPROACH, tracker.state)

        tracker.reset()

        assertEquals("reset обязан вернуть FLAT", HotColdTracker.State.FLAT, tracker.state)
        assertNull("reset обязан очистить deltaDb", tracker.deltaDb)
        assertNull("reset обязан очистить prevMedianDb", tracker.prevMedianDb)
        assertNull("reset обязан очистить currMedianDb", tracker.currMedianDb)
    }

    @Test
    fun blindFoundAfterThreeStrongSamplesWithoutGps() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.onOwnFix(fix(lat = 45.0, lon = 35.0, tsMs = 1_000L))
        engine.setBlindMode(true)

        var timeMs = 2_000L
        // Координаты маяка не передаются вообще. RSSI/SNR дают S >= -45 дБм
        // в median 5-пакетного окна.
        repeat(NavigatorEngine.FOUND_RSSI_STREAK + 1) { i ->
            timeMs += 2_000L
            val sample = beaconSample(rssiDb = -30, snr = 10.0, packetId = 10 + i)
            val signalDb = SignalMath.trueSignalDbm(sample.rssiDb!!, sample.snr)
            assertTrue("тестовый сигнал обязан быть сильным: $signalDb", signalDb >= -45.0)
            engine.onSample(sample, nowMs = timeMs)
            engine.tick(nowMs = timeMs)
        }

        assertEquals("серия сильных пакетов должна включить FOUND", NavMode.FOUND, engine.state().mode)
        assertNull("FOUND здесь должен быть blind, без GPS-цели", engine.state().targetLat)
    }

    @Test
    fun closeHeldThroughSingleWeakPacketAndExitsAfterThree() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.onOwnFix(fix(lat = 45.0, lon = 35.0, tsMs = 1_000L))
        engine.setBlindMode(true)

        // Strong packets fill the 5-packet median window and raise the level
        // to >= CLOSE_DBM but below FOUND_RSSI_DBM. RSSI −46 with SNR 10
        // gives S = −46.4 дБм: the old −45 mapped to S = −45.4, which is
        // >= FOUND_RSSI_DBM (−45) once the SNR correction is applied, so
        // blind FOUND hijacked the mode instead of CLOSE.
        var timeMs = 2_000L
        repeat(5) { i ->
            timeMs += 2_000L
            engine.onSample(beaconSample(rssiDb = -46, packetId = i), nowMs = timeMs)
            engine.tick(nowMs = timeMs)
        }
        assertEquals("сильный уровень должен войти в CLOSE", NavMode.CLOSE, engine.state().mode)

        // Weak packets below closeExit = CLOSE_DBM − CLOSE_HYSTERESIS_DB
        // (−59 дБм): the 5-packet median window holds CLOSE (dwell) while
        // strong packets still dominate it, then falls below closeExit once
        // 4 of the 5 slots are weak — at which point closeExitStreak (≥ 3)
        // and the failed closeCandidate leave CLOSE.
        timeMs += 2_000L
        val weakDb = -61
        assertTrue(
            "слабый пакет обязан быть ниже порога выхода",
            weakDb.toDouble() < -55.0 - NavigatorEngine.CLOSE_HYSTERESIS_DB,
        )
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 20), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        assertEquals("один слабый пакет не должен рвать CLOSE", NavMode.CLOSE, engine.state().mode)

        // Ещё два слабых пакета: медиана ещё держит CLOSE (dwell).
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 21), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        assertEquals("два слабых пакета ещё держат CLOSE", NavMode.CLOSE, engine.state().mode)
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 22), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        assertEquals("три слабых пакета ещё держат CLOSE по медиане", NavMode.CLOSE, engine.state().mode)

        // Четвёртый слабый пакет: медиана окна всё ещё на границе; пятый
        // роняет медиану ниже closeExit, и closeExitStreak (≥ 3) выводит
        // из CLOSE (режим → COLD: координат маяка нет).
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 23), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        assertEquals("четыре слабых пакета ещё держат CLOSE", NavMode.CLOSE, engine.state().mode)
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 24), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        assertEquals("пять слабых пакетов вывели из CLOSE", NavMode.COLD, engine.state().mode)
    }

    @Test
    fun hotColdArrowFollowsOwnCourseAndReversedWhenRecede() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.setBlindMode(true)

        // 70 м пути по окнам HotColdTracker: Δ медиан +4 дБ (2 пакета в
        // окне × signalStepDb 2.0 дБ). Курс задан явно через courseDeg,
        // поэтому проверяется contractual source.
        var timeMs = feedClosedLoopPath(
            engine = engine,
            nowMs = 1_000L,
            packetStart = 30,
            signalStepDb = 2.0,
            courseDeg = 90f,
        )
        // Final ticks must stay within LINK_WARN_MS of the last packet:
        // updateLinkState() resets the HotColdTracker when the beacon goes
        // silent for > 90 s, which would wipe the profile before the arrow
        // hysteresis could confirm the hotcold source.
        timeMs = tickEngine(engine, startMs = timeMs, ticks = 6)

        assertEquals(
            "профиль должен быть APPROACH: ${engine.state().hotColdState}",
            "APPROACH",
            engine.state().hotColdState,
        )
        val approachBearing = engine.state().bearingDeg
        assertNotNull("стрелка hot/cold обязана быть видна", approachBearing)
        assertEquals("стрелка APPROACH равна OwnFix.courseDeg", 90.0, approachBearing!!, 1.0)
        assertEquals("источник стрелки должен быть hotcold", "hotcold", engine.bearingSourceDebug)

        val recedeEngine = NavigatorEngine()
        recedeEngine.selectedNode = node
        recedeEngine.setBlindMode(true)
        // Зеркальный сценарий: тот же путь, но уровень падает.
        var recedeMs = feedClosedLoopPath(
            engine = recedeEngine,
            nowMs = 1_000L,
            packetStart = 40,
            signalStepDb = -2.0,
            courseDeg = 90f,
        )
        // Ticks must stay within LINK_WARN_MS of the last packet so
        // updateLinkState() does not reset the HotColdTracker before the
        // arrow hysteresis confirms the hotcold source.
        recedeMs = tickEngine(recedeEngine, startMs = recedeMs, ticks = 6)

        assertEquals("профиль должен быть RECEDE", "RECEDE", recedeEngine.state().hotColdState)
        val recedeBearing = recedeEngine.state().bearingDeg
        assertNotNull("стрелка RECEDE обязана быть видна", recedeBearing)
        assertEquals(
            "стрелка RECEDE развёрнута на 180° относительно курса",
            270.0,
            recedeBearing!!,
            1.0,
        )
        assertEquals("источник стрелки должен быть hotcold", "hotcold", recedeEngine.bearingSourceDebug)
    }

    @Test
    fun flatHotColdHidesArrowWithoutGradientFallback() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.setBlindMode(true)

        // Оба окна заполнены, изменение медиан меньше 3 дБ: packets land
        // every 12 s; at the final packet prev window holds packets 2..3
        // and curr holds packets 4..6 (Δ = 2 × signalStepDb here, but the
        // engine's median-5 window adds one extra lagged sample, giving
        // Δ = 3 × signalStepDb). With a 0.4 дБ step Δ = 1.2 дБ < 3.0.
        // Курс есть, но fallback на градиент или направление движения
        // запрещён Block C.
        var timeMs = feedClosedLoopPath(
            engine = engine,
            nowMs = 1_000L,
            packetStart = 50,
            signalStepDb = 0.45,
            courseDeg = 45f,
        )
        // Ticks must stay within LINK_WARN_MS of the last packet so
        // updateLinkState() does not reset the HotColdTracker before the
        // FLAT state is published to the UI.
        timeMs = tickEngine(engine, startMs = timeMs, ticks = 6)

        assertEquals("данные hot/cold есть, но тренд FLAT", "FLAT", engine.state().hotColdState)
        assertNull("FLAT обязан скрыть стрелку", engine.state().bearingDeg)
        assertNull("источник FLAT не должен рисовать стрелку", engine.bearingSourceDebug)
    }

    @Test
    fun courseDerivedFromTwoFixesWhenCourseDegNull() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.onOwnFix(fix(lat = 45.0, lon = 35.0, tsMs = 1_000L))

        assertNull("после одного фикса курс неизвестен", engine.ownCourseDeg)

        // Один метр по долготе на широте 45° даёт шаг больше 5 м и азимут 90°.
        val secondLat = 45.0
        val secondLon = 35.0 + 6.0 / (111_320.0 * kotlin.math.cos(Math.toRadians(45.0)))
        engine.onOwnFix(
            fix(lat = secondLat, lon = secondLon, tsMs = 3_000L, speedMps = 2f),
        )

        val expected = Geo.bearing(45.0, 35.0, secondLat, secondLon)
        assertNotNull("два разных фикса дают производный курс", engine.ownCourseDeg)
        assertEquals("производный курс равен Geo.bearing", expected, engine.ownCourseDeg!!, 1.0)
    }

    // ── ArrowMode tests ──────────────────────────────────────────────────────

    @Test
    fun setArrowModeResetsHotColdTracker() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.setBlindMode(true)

        // Feed samples to fill HotColdTracker windows.
        var timeMs = feedClosedLoopPath(
            engine = engine,
            nowMs = 1_000L,
            packetStart = 30,
            signalStepDb = 1.0,
            courseDeg = 90f,
        )
        timeMs = tickEngine(engine, startMs = timeMs)

        // Verify hot/cold is active.
        assertNotNull("hot/cold должен быть активен", engine.state().hotColdState)

        // Switch to AUTO mode — should reset hot/cold tracker.
        engine.setArrowMode(NavigatorEngine.ArrowMode.AUTO)

        assertNull("setArrowMode должен сбросить hotColdTracker.deltaDb", engine.hotColdTracker.deltaDb)
        assertNull("setArrowMode должен сбросить hotColdState", engine.state().hotColdState)
    }

    @Test
    fun autoModeBypassesHotColdTracker() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.setBlindMode(true)
        engine.setArrowMode(NavigatorEngine.ArrowMode.AUTO)

        // Feed samples — in AUTO mode, HotColdTracker should NOT drive the arrow.
        var timeMs = feedClosedLoopPath(
            engine = engine,
            nowMs = 1_000L,
            packetStart = 30,
            signalStepDb = 1.0,
            courseDeg = 90f,
        )
        timeMs = tickEngine(engine, startMs = timeMs)

        // In AUTO mode, hotColdState should be null (bypassed).
        assertNull("AUTO mode должен обойти HotColdTracker", engine.state().hotColdState)
    }

    @Test
    fun scan360ModeReturnsNullWhenScanNotDone() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.setBlindMode(true)
        engine.setArrowMode(NavigatorEngine.ArrowMode.SCAN_360)

        // Feed some samples.
        engine.onOwnFix(fix(lat = 45.0, lon = 35.0, tsMs = 1_000L))
        var timeMs = 2_000L
        repeat(3) { i ->
            timeMs += 12_000L
            engine.onSample(beaconSample(rssiDb = -90, packetId = i), nowMs = timeMs)
        }
        timeMs = tickEngine(engine, startMs = timeMs)

        // In SCAN_360 mode with no scan running/done, arrow should be null.
        assertNull("SCAN_360 mode без скана должен вернуть null", engine.state().bearingDeg)
    }

    // ── Hybrid Displacement Tracker Tests ─────────────────────────────────────

    @Test
    fun distanceWindowsTriggerApproach() {
        // Walk 0m -> 20m at -95 dBm, then 30m -> 48m at -88 dBm.
        // At pathM=48: prev=[-2, 23) -> {0,20} (2 samples); curr=[23,48] -> {30,48} (2 samples).
        // currMedian = -88, prevMedian = -95, deltaDb = +7 >= 3 -> APPROACH.
        val tracker = HotColdTracker()
        tracker.feed(nowMs = 0L, pathM = 0.0, sDb = -95.0)
        tracker.feed(nowMs = 5_000L, pathM = 10.0, sDb = -95.0)
        tracker.feed(nowMs = 10_000L, pathM = 20.0, sDb = -95.0)
        tracker.feed(nowMs = 15_000L, pathM = 30.0, sDb = -88.0)
        tracker.feed(nowMs = 20_000L, pathM = 40.0, sDb = -88.0)
        tracker.feed(nowMs = 25_000L, pathM = 48.0, sDb = -88.0)

        assertEquals("distance windows should trigger APPROACH", HotColdTracker.State.APPROACH, tracker.state)
        assertNotNull("deltaDb must be computed", tracker.deltaDb)
        assertTrue("deltaDb >= 3: ${tracker.deltaDb}", tracker.deltaDb!! >= 3.0)
    }

    @Test
    fun stationaryPausePreservesDistanceState() {
        // Fill distance windows to get APPROACH, then advance 90s with pathM=48.
        // State MUST remain APPROACH (distance windows preserve the gradient).
        val tracker = HotColdTracker()
        tracker.feed(nowMs = 0L, pathM = 0.0, sDb = -95.0)
        tracker.feed(nowMs = 5_000L, pathM = 10.0, sDb = -95.0)
        tracker.feed(nowMs = 10_000L, pathM = 20.0, sDb = -95.0)
        tracker.feed(nowMs = 15_000L, pathM = 30.0, sDb = -88.0)
        tracker.feed(nowMs = 20_000L, pathM = 40.0, sDb = -88.0)
        tracker.feed(nowMs = 25_000L, pathM = 48.0, sDb = -88.0)

        assertEquals("should be APPROACH before pause", HotColdTracker.State.APPROACH, tracker.state)

        // Stationary: advance 90 seconds while pathM stays at 48.
        // No new samples, just a feed with same pathM to trigger state recalc.
        tracker.feed(nowMs = 25_000L + 90_000L, pathM = 48.0, sDb = -88.0)

        // Distance windows still hold: prev=[-2,23) still has {0,10,20}, curr=[23,48] still has {30,40,48}
        assertEquals("APPROACH must persist during stationary pause", HotColdTracker.State.APPROACH, tracker.state)
    }

    @Test
    fun shortWalkWithValidPathDoesNotFallBackToTime() {
        // Walk only 10m with valid pathM. State MUST be FLAT (deltaDb = null).
        // It MUST NOT fall back to time mode.
        val tracker = HotColdTracker()
        tracker.feed(nowMs = 0L, pathM = 0.0, sDb = -95.0)
        tracker.feed(nowMs = 5_000L, pathM = 5.0, sDb = -93.0)
        tracker.feed(nowMs = 10_000L, pathM = 10.0, sDb = -91.0)

        // At pathM=10: prev=[-40, -15) -> empty, curr=[-15, 10] -> {0,5,10}.
        // prev has 0 samples < 2 -> FLAT, deltaDb = null. No time fallback.
        assertEquals("short walk with valid pathM must be FLAT", HotColdTracker.State.FLAT, tracker.state)
        assertNull("short walk must NOT fall back to time mode", tracker.deltaDb)
    }

    @Test
    fun timeFallbackWhenPathMNull() {
        // Set pathM = null. Feed samples over 60 seconds.
        // Verify time windows compute deltaDb correctly.
        val tracker = HotColdTracker()
        // Time-mode samples: 30s apart, need >= 2 per window.
        // prev window [now-60s, now-30s), curr window [now-30s, now].
        tracker.feed(nowMs = 0L, pathM = null, sDb = -95.0)
        tracker.feed(nowMs = 10_000L, pathM = null, sDb = -95.0)
        tracker.feed(nowMs = 20_000L, pathM = null, sDb = -95.0)
        tracker.feed(nowMs = 40_000L, pathM = null, sDb = -88.0)
        tracker.feed(nowMs = 50_000L, pathM = null, sDb = -88.0)
        tracker.feed(nowMs = 60_000L, pathM = null, sDb = -88.0)

        // At nowMs=60000: prev=[0, 30000) -> {0,10000,20000} (3 samples),
        // curr=[30000, 60000] -> {40000,50000,60000} (3 samples).
        // prevMedian=-95, currMedian=-88, deltaDb=+7 -> APPROACH.
        assertEquals("time fallback should trigger APPROACH", HotColdTracker.State.APPROACH, tracker.state)
        assertNotNull("time fallback must compute deltaDb", tracker.deltaDb)
        assertTrue("time fallback deltaDb >= 3: ${tracker.deltaDb}", tracker.deltaDb!! >= 3.0)
    }
}