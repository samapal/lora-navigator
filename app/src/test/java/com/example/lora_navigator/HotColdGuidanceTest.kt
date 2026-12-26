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
        repeat(count) { i ->
            tracker.feed(
                nowMs = startMs + i * 1000L, // Convert path steps to time steps (1s per step)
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
                timeMs += 2_000L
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
        tracker.feed(nowMs = 0L, sDb = -100.0)
        tracker.feed(nowMs = 75000L, sDb = -90.0)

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

        // Пять одинаковых strong-пакетов заполняют median-окно и поднимают
        // уровень >= CLOSE_DBM, но ниже FOUND_RSSI_DBM.
        var timeMs = 2_000L
        repeat(5) { i ->
            timeMs += 2_000L
            engine.onSample(beaconSample(rssiDb = -45, packetId = i), nowMs = timeMs)
            engine.tick(nowMs = timeMs)
        }
        assertEquals("сильный уровень должен войти в CLOSE", NavMode.CLOSE, engine.state().mode)

        // Один пакет ниже closeExit = CLOSE_DBM - CLOSE_HYSTERESIS_DB ещё не
        // достаточен: median и dwell удерживают CLOSE.
        timeMs += 2_000L
        val weakDb = -61
        assertTrue(
            "слабый пакет обязан быть ниже порога выхода",
            weakDb.toDouble() < -55.0 - NavigatorEngine.CLOSE_HYSTERESIS_DB,
        )
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 20), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        assertEquals("один слабый пакет не должен рвать CLOSE", NavMode.CLOSE, engine.state().mode)

        // Ещё два слабых пакета дают три подряд и выводят из CLOSE.
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 21), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 22), nowMs = timeMs)
        engine.tick(nowMs = timeMs)
        // Третий слабый пакет доводит closeExitStreak до 3 и выводит из CLOSE.
        timeMs += 2_000L
        engine.onSample(beaconSample(rssiDb = weakDb, packetId = 23), nowMs = timeMs)
        engine.tick(nowMs = timeMs)

        assertTrue(
            "три слабых пакета должны выйти из CLOSE",
            engine.state().mode != NavMode.CLOSE,
        )
    }

    @Test
    fun hotColdArrowFollowsOwnCourseAndReversedWhenRecede() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        engine.setBlindMode(true)

        // 70 м пути по окнам HotColdTracker: Δ медиан +4 дБ. Курс задан
        // явно через courseDeg, поэтому проверяется contractual source.
        var timeMs = feedClosedLoopPath(
            engine = engine,
            nowMs = 1_000L,
            packetStart = 30,
            signalStepDb = 1.0,
            courseDeg = 90f,
        )
        timeMs = tickEngine(engine, startMs = timeMs)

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
            signalStepDb = -1.0,
            courseDeg = 90f,
        )
        recedeMs = tickEngine(recedeEngine, startMs = recedeMs)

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

        // Оба окна заполнены, изменение медиан меньше 3 дБ. Курс есть, но
        // fallback на градиент или направление движения запрещён Block C.
        var timeMs = feedClosedLoopPath(
            engine = engine,
            nowMs = 1_000L,
            packetStart = 50,
            signalStepDb = 0.1,
            courseDeg = 45f,
        )
        timeMs = tickEngine(engine, startMs = timeMs)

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
}