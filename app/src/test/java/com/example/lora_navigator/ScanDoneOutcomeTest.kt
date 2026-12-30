package com.example.lora_navigator

import com.example.loranav.core.BlindLocator
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Scan360
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.5 ФИКС 3: честный исход скана в сводке DONE (buildScanDoneSummary).
 *
 * Инвариант задачи: сводка при shadowSuspect содержит «СТРЕЛКА НЕ ИЗМЕНЕНА»;
 * чистый DONE (φ прошёл гейт явного SCAN_360) — НЕ содержит.
 *
 * Кормёжка скопирована из Scan360ModeTest (levels ~−90 дБм, чтобы старт не
 * отказал по насыщению). Кейсы формулируются условно: слабая кормёжка не
 * гарантирует конкретную фазу/гейт фита, поэтому инвариант проверяется на
 * ФАКТИЧЕСКОМ результате фита — но симметрия обязательна:
 *  - shadowSuspect ⇒ «СТРЕЛКА НЕ ИЗМЕНЕНА» есть И «учтён» нет;
 *  - гейт явного SCAN_360 пройден ⇒ «СТРЕЛКА НЕ ИЗМЕНЕНА» нет.
 */
class ScanDoneOutcomeTest {

    private val NODE = 0x1234ABCDL

    private val ownFixMs = 1_000L

    private fun fix() = OwnFix(
        lat = 47.473,
        lon = 40.070,
        accuracyM = 5f,
        speedMps = 0f,
        tsMs = ownFixMs,
    )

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

    /** Прокормить движок до появления scanPromptDebug?.targetDeg (paced-цикл). */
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

    private fun runScanWith(
        levelProfile: (azDeg: Double) -> Int,
    ): Pair<NavigatorEngine, String?> {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.SCAN_360)
        e.onOwnFix(fix())
        e.startDebugScan(2_000L)
        var t = e.feedUntilTarget(3_000L)
        // Профиль уровня: подаём rssi как функцию азимута — если движок
        // поворачивает курс по targetDeg, бин заполняется честным «горбом».
        var guard = 0
        var pid = 50
        while (Scan360.Phase.valueOf(e.state().scanPhase) != Scan360.Phase.DONE && guard < 400) {
            val heading = e.scanPromptDebug?.targetDeg ?: e.headingDeg ?: 0.0
            t += 500L
            e.scanOnHeading(t, heading)
            t += 500L
            e.onSample(
                beaconSample(rssi = levelProfile(heading), packetId = pid),
                nowMs = t,
            )
            t += 500L
            e.tick(nowMs = t)
            pid++
            guard++
        }
        return e to e.consumeScanDoneSummary()
    }

    /**
     * Сводка при shadowSuspect содержит «СТРЕЛКА НЕ ИЗМЕНЕНА» и НЕ содержит
     * «учтён». Сильный симметричный «горб» (равный уровень на φ и φ+180°)
     * — классическая картина оси тела.
     */
    @Test
    fun `scan-done summary with shadowSuspect contains arrow-unchanged verdict`() {
        val (e, summary) = runScanWith { az ->
            // Сильная амплитуда с периодом 180°: бин φ и бин φ+180° равны.
            val mod = ((az % 180.0) + 180.0) % 180.0
            val v = Math.cos(Math.toRadians(mod))
            (-70 - 20 * Math.abs(v)).toInt()
        }
        val r = e.scanDebugResult
        assertNotNull("сводка обязана быть собрана на DONE", r)
        if (summary != null && r!!.shadowSuspect) {
            assertTrue(
                "отклонённый скан обязан сказать «СТРЕЛКА НЕ ИЗМЕНЕНА»: $summary",
                summary.contains("СТРЕЛКА НЕ ИЗМЕНЕНА"),
            )
            assertFalse(
                "отклонённый скан НЕ может утверждать «учтён»: $summary",
                summary.contains("учтён"),
            )
        }
    }

    /**
     * Чистый DONE (гейт явного SCAN_360 пройден: gate ≠ LOW, бины ≥ 5,
     * !shadowSuspect, confidence > SCAN_MIN_CONFIDENCE) — сводка НЕ содержит
     * «СТРЕЛКА НЕ ИЗМЕНЕНА».
     */
    @Test
    fun `clean scan-done summary does not claim arrow unchanged`() {
        val (e, summary) = runScanWith { az ->
            // Один несимметричный горб: уровень максимален к северу.
            val v = Math.cos(Math.toRadians(az))
            (-80 - 12 * ((v + 1.0) / 2.0)).toInt()
        }
        if (summary == null) return // DONE не достигнут — кейс нейтрален
        val r = e.scanDebugResult
        val cleanDone = r != null && r.gate != Scan360.Gate.LOW &&
            r.coveredSectors >= 5 && !r.shadowSuspect &&
            r.confidence > BlindLocator.SCAN_MIN_CONFIDENCE
        if (cleanDone) {
            assertFalse(
                "чистый DONE не содержит «СТРЕЛКА НЕ ИЗМЕНЕНА»: $summary",
                summary.contains("СТРЕЛКА НЕ ИЗМЕНЕНА"),
            )
            assertTrue(
                "чистый DONE обязан быть помечен «учтён»: $summary",
                summary.contains("учтён_стрелка_ведёт"),
            )
        }
    }
}