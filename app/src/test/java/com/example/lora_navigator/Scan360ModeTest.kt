package com.example.lora_navigator

import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Scan360
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.4: явный SCAN_360 ведёт стрелку на целевой сектор, выход из режима —
 * сменой режима стрелки (abort без фантомного DONE-пеленга).
 *
 * Кормёжка скопирована из RUNNING-кейсов RunningArrowCharacterizationTest
 * (fix/beaconSample/scanOnHeading/onSample/tick); уровни слабые (~−90 дБм),
 * чтобы старт не отказал по насыщению.
 *
 * Инварианты (не ослаблять):
 *  - HOT_COLD/AUTO при RUNNING: publishBearing — прежний early-return
 *    (RunningArrowCharacterizationTest остаётся зелёным без правок);
 *  - DONE-снап (scanJustFinished) и abort-пути не тронуты.
 */
class Scan360ModeTest {

    private val NODE = 0x1234ABCDL

    private fun fix(lat: Double, lon: Double, tsMs: Long, speedMps: Float = 0f) =
        OwnFix(lat = lat, lon = lon, accuracyM = 5f, speedMps = speedMps, tsMs = tsMs)

    private fun beaconSample(rssi: Int = -90, snr: Double = 10.0, packetId: Int = 1) =
        MeshSample(
            nodeNum = NODE,
            rssiDb = rssi,
            snr = snr,
            hops = 0,
            viaMqtt = false,
            portNum = 3,
            position = null,
            rxTimeSec = 1_700_000_000L,
            packetId = packetId,
        )

    /**
     * Прокормить движок до появления scanPromptDebug?.targetDeg != null
     * (paced-цикл: стрелка встаёт на центр бина → target виден сразу).
     * Возвращает момент последнего тика.
     */
    private fun NavigatorEngine.feedUntilTarget(startMs: Long): Long {
        var t = startMs
        var guard = 0
        var pid = 1
        while (scanPromptDebug?.targetDeg == null && guard < 20) {
            scanOnHeading(t, 0.0)
            t += 500L
            onSample(beaconSample(rssi = -90, packetId = pid), nowMs = t)
            t += 500L
            tick(nowMs = t)
            pid++
            guard++
        }
        return t
    }

    /**
     * T1: arrowMode=SCAN_360 + RUNNING с targetDeg → tick публикует
     * bearing == targetDeg и bearingSource == "scan-target" (немедленно,
     * без EMA/slew). Ловит и перезапись источника из regime-слоя (§1.2).
     */
    @Test
    fun scan360ModePublishesTargetSectorBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.SCAN_360)
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        assertEquals("скан обязан быть в RUNNING", Scan360.Phase.RUNNING, e.logScanPhaseName.let { Scan360.Phase.valueOf(it) })

        var t = e.feedUntilTarget(3_000L)
        val tgt = e.scanPromptDebug?.targetDeg
        assertTrue("targetDeg обязан появиться для T1", tgt != null)

        // Ещё один тик — публикация немедленная, без гистерезиса источника.
        t += 500L
        e.scanOnHeading(t, 0.0)
        t += 500L
        e.tick(nowMs = t)

        val st = e.state()
        assertEquals(Scan360.Phase.RUNNING.name, st.scanPhase)
        assertEquals("RUNNING+SCAN_360: bearing == targetDeg", tgt, st.bearingDeg)
        assertEquals("RUNNING+SCAN_360: bearingSource == scan-target", "scan-target", st.bearingSource)
    }

    /**
     * T2: setArrowMode(HOT_COLD) во время RUNNING → abort без DONE:
     * фаза не RUNNING, prompt погашен, scanDebugResult НЕ изменился
     * (фантомного пеленга нет).
     */
    @Test
    fun switchToHotColdAbortsRunningScanWithoutPhantomBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.SCAN_360)
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = e.feedUntilTarget(3_000L)
        val before = e.scanDebugResult

        t += 500L
        e.setArrowMode(NavigatorEngine.ArrowMode.HOT_COLD)
        t += 500L
        e.tick(nowMs = t)

        assertNotEquals("RUNNING обязан закончиться", Scan360.Phase.RUNNING.name, e.state().scanPhase)
        assertNull("scanPrompt обязан быть погашен", e.scanPromptDebug)
        assertEquals("scanDebugResult не изменился (нет фантомного DONE)", before, e.scanDebugResult)
        // Scan360.kt API подтверждён: abort() переводит phase в IDLE.
        assertEquals("abort → IDLE", Scan360.Phase.IDLE.name, e.state().scanPhase)
    }

    /**
     * T3: setArrowMode(AUTO) во время RUNNING — аналогично T2.
     */
    @Test
    fun switchToAutoAbortsRunningScanWithoutPhantomBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.SCAN_360)
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = e.feedUntilTarget(3_000L)
        val before = e.scanDebugResult

        t += 500L
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        t += 500L
        e.tick(nowMs = t)

        assertNotEquals("RUNNING обязан закончиться", Scan360.Phase.RUNNING.name, e.state().scanPhase)
        assertNull("scanPrompt обязан быть погашен", e.scanPromptDebug)
        assertEquals("scanDebugResult не изменился (нет фантомного DONE)", before, e.scanDebugResult)
        assertEquals("abort → IDLE", Scan360.Phase.IDLE.name, e.state().scanPhase)
    }

    /**
     * T4 (регресс-страж): HOT_COLD + RUNNING → прежнее поведение
     * (Hotfix 0.3 early-return): стрелка НЕ равна targetDeg.
     */
    @Test
    fun hotColdModeDuringRunningDoesNotFollowTargetSector() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        // arrowMode по умолчанию HOT_COLD — режим не трогаем.
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = e.feedUntilTarget(3_000L)
        val tgt = e.scanPromptDebug?.targetDeg
        assertTrue("targetDeg обязан появиться для T4", tgt != null)

        t += 500L
        e.scanOnHeading(t, 0.0)
        t += 500L
        e.tick(nowMs = t)

        val st = e.state()
        assertEquals(Scan360.Phase.RUNNING.name, st.scanPhase)
        assertTrue(
            "HOT_COLD+RUNNING: стрелка не ведёт целевой сектор (bearing=${st.bearingDeg}, target=$tgt)",
            st.bearingDeg == null || st.bearingDeg != tgt,
        )
    }
}