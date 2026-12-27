
package com.example.lora_navigator

import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Scan360
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ЭТАП −1 (BASELINE): ХАРАКТЕРИЗАЦИЯ фактического поведения стрелки при
 * [Scan360.Phase.RUNNING].
 *
 * Инвариант §1: «RUNNING не менять. Поведение основной стрелки при
 * Scan360.Phase.RUNNING и поле scanTargetBearingDeg — байт-в-байт;
 * фиксируется characterization-тестом».
 *
 * ФАКТ (проверено чтением [NavigatorEngine.publishBearing] и тестом
 * NavigatorEngineTest.scanRunningBearingIsImmediate):
 *  - publishBearing() делает ранний `return` при phase == RUNNING
 *    (Hotfix 0.3): scanPrompt.targetDeg НЕ пишется в bearing;
 *  - bearing в этот момент равен тому, что насчитали computeBearing /
 *    updateBlind в этом же тике (обычно null — источников нет);
 *  - scanTargetBearingDeg (центр ближайшего незаполненного бина)
 *    ПРОДОЛЖАЕТ публиковаться — по нему UI рисует «стоп-и-смотри».
 *
 * Этот тест зелёный ВСЕГДА (и до, и после P0..P3): он не про режимы,
 * а про то, что зонный арбитраж НЕ имеет права трогать RUNNING-ветку.
 * Любое изменение здесь = регрессия инварианта §1, а не улучшение.
 */
class RunningArrowCharacterizationTest {

    private val NODE = 0x1234ABCDL

    private fun fix(lat: Double, lon: Double, tsMs: Long, speedMps: Float = 0f) =
        OwnFix(lat = lat, lon = lon, accuracyM = 5f, speedMps = speedMps, tsMs = tsMs)

    private fun beaconSample(rssi: Int = -95, snr: Double = 10.0, packetId: Int = 1) =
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

    /** Оборот вокруг точки: 8 бинов по 45° с монотонно падающим уровнем. */
    private fun NavigatorEngine.rotateFullCircle(startMs: Long, rssiBase: Int = -95): Long {
        var t = startMs
        repeat(12) { scanOnHeading(t++, 0.0) }
        for (k in 0 until 8) {
            scanOnHeading(t, k * 45.0)
            t += 1_000L
            onSample(beaconSample(rssi = rssiBase - k * 2, packetId = k + 1), nowMs = t)
            t += 11_000L
        }
        return t
    }

    /**
     * C1: во время RUNNING основной писатель стрелки молчит.
     *
     * Фиксирует ранний `return` в publishBearing: даже когда есть сырой
     * азимут (computeBearing/updateBlind его насчитали), в state().bearingDeg
     * во время RUNNING не появляется ничего из scanPrompt.
     */
    @Test
    fun runningPhaseDoesNotWriteBearingFromScanPrompt() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = 3_000L
        e.scanOnHeading(t, 180.0)
        t += 500L
        e.onSample(beaconSample(rssi = -95), nowMs = t)
        t += 500L
        e.tick(nowMs = t)

        assertEquals("скан обязан быть в RUNNING", Scan360.Phase.RUNNING.name, e.state().scanPhase)
        assertNull(
            "RUNNING: publishBearing делает ранний return — стрелка не пишется",
            e.state().bearingDeg,
        )
    }

    /**
     * C2: scanTargetBearingDeg при RUNNING ПРОДОЛЖАЕТ публиковаться.
     *
     * Это единственное «стрелочное» поле, живущее в RUNNING: UI ведёт
     * пользователя на центр ближайшего незаполненного бина. Зонный
     * арбитраж (P0..P3) обязан оставить его нетронутым.
     */
    @Test
    fun runningPhaseStillPublishesScanTargetBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = 3_000L
        e.scanOnHeading(t, 0.0)
        t += 500L
        e.onSample(beaconSample(rssi = -95), nowMs = t)
        t += 500L
        e.tick(nowMs = t)

        val st = e.state()
        assertEquals(Scan360.Phase.RUNNING.name, st.scanPhase)
        assertNotNull(
            "RUNNING: scanTargetBearingDeg обязан публиковаться (центр незаполненного бина)",
            st.scanTargetBearingDeg,
        )
        assertTrue(
            "scanTargetBearingDeg в диапазоне 0..360: ${st.scanTargetBearingDeg}",
            st.scanTargetBearingDeg!! >= 0.0 && st.scanTargetBearingDeg!! < 360.0,
        )
    }

    /**
     * C3: RUNNING не блокирует накопление бинов и не ломает FSM.
     *
     * Характеризует, что во время RUNNING пакет уходит в бин скана
     * (scan.onPacket), а не в RF-тракт стрелки: бины растут, mode не
     * деградирует в COLD от одного пакета.
     */
    @Test
    fun runningPhaseAccumulatesBinsWithoutBreakingFsm() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = 3_000L
        for (k in 0 until 4) {
            e.scanOnHeading(t, k * 45.0)
            t += 500L
            e.onSample(beaconSample(rssi = -95 - k, packetId = k + 1), nowMs = t)
            t += 500L
            e.tick(nowMs = t)
        }
        assertTrue("бины скана копятся во время RUNNING", e.scanDebugFilledBins > 0)
        assertTrue(
            "FSM не деградировал: mode=${e.state().mode}",
            e.state().mode != NavMode.COLD || e.state().rssiDb != null,
        )
    }

    /**
     * C4: после выхода из RUNNING (finish) писатель стрелки оживает.
     *
     * Характеризует «сквозной» переход: RUNNING → DONE, и следующий тик
     * уже имеет право опубликовать стрелку (после гистерезиса источника).
     */
    @Test
    fun afterRunningFinishesWriterResumes() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.setBlindMode(true)
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        e.startDebugScan(2_000L)
        var t = e.rotateFullCircle(3_000L)
        val r = e.stopScan360()
        assertNotNull("ручной скан дал результат", r)
        assertFalse("результат MANUAL (passive=false)", r!!.passive)

        // RUNNING больше нет: фаза сменилась.
        assertTrue(
            "после finish скан не RUNNING: ${e.state().scanPhase}",
            e.state().scanPhase != Scan360.Phase.RUNNING.name,
        )

        // Гистерезис источника (SOURCE_SWITCH_STREAK=5) — тикаем серию.
        var bearing: Double? = null
        var t2 = t
        for (i in 0 until NavigatorEngine.SOURCE_SWITCH_STREAK + 2) {
            t2 += 1_000L
            e.tick(nowMs = t2)
            bearing = e.state().bearingDeg
            if (bearing != null) break
        }
        assertNotNull("после RUNNING писатель стрелки resumed", bearing)
        assertEquals("стрелка = φ скана", r.bearingDeg, bearing!!, 5.0)
    }

    /**
     * C5: константы, от которых зависит RUNNING-ветка, зафиксированы.
     *
     * Регрессионная страховка §1: SOURCE_SWITCH_STREAK=5 не снижен,
     * BEARING_MAX_SLEW_DPS/BEARING_EMA_ALPHA не тронуты.
     */
    @Test
    fun runningRelatedConstantsUnchanged() {
        assertEquals(5, NavigatorEngine.SOURCE_SWITCH_STREAK)
        assertEquals(30.0, NavigatorEngine.BEARING_MAX_SLEW_DPS, 1e-9)
        assertEquals(0.35, NavigatorEngine.BEARING_EMA_ALPHA, 1e-9)
        assertEquals(45_000L, NavigatorEngine.OWN_FIX_MAX_AGE_MS)
    }

    /**
     * C6: позиция маяка (MeshPosition) во время RUNNING не меняет
     * контракт «RUNNING не пишет стрелку».
     *
     * Характеризует, что приём позиции (acceptBeaconPosition) происходит
     * ДО фильтра RF-тракта и не создаёт стрелку в RUNNING.
     */
    @Test
    fun runningPhaseWithBeaconPositionStillNoBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        e.startDebugScan(2_000L)
        var t = 3_000L
        e.scanOnHeading(t, 90.0)
        t += 500L
        val withPos = beaconSample(rssi = -95).copy(
            position = MeshPosition(
                lat = 45.0018, lon = 35.0, altM = 0,
                timeSec = 1_700_000_000L,
                source = com.example.loranav.core.LocSource.LOCAL,
                sats = 10, precisionBits = 0,
            ),
        )
        e.onSample(withPos, nowMs = t)
        t += 500L
        e.tick(nowMs = t)

        assertEquals(Scan360.Phase.RUNNING.name, e.state().scanPhase)
        assertTrue("позиция маяка принята", e.lastPositionRxMs > 0L)
        assertNull("RUNNING: стрелка по-прежнему не пишется", e.state().bearingDeg)
    }
}
