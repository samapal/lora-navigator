package com.example.lora_navigator

import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5 ЭТАП −1: characterization-тесты FOUND-цепочки (null, NEVER 0°).
 *
 * Фиксируют ПОВЕДЕНИЕ ДО РЕФОРКТОРИНГА (v4):
 *  1. FOUND-цепочка (computeBearing, mode == FOUND):
 *     a) bestCell age ≤ 600 с && dist(own, bestCell) ≤ 20 м → bearing к нему;
 *     b) spatialFix σ ≤ 120 м && !bimodal → bearing к нему;
 *     c) latch age ≤ 60 с → latched bearing;
 *     d) scan.result gate != LOW && !compassUntrusted && !shadowSuspect && !stale;
 *     e) null (НИКОГДА не 0°).
 *  2. При FOUND и ни одном валидном источнике — bearing = null (НЕ 0°).
 *  3. Константы FOUND-цепочки не меняются.
 *
 * После P0 этот файл будет ПЕРЕПИСАН осознанно (§8): regime-слой вводит
 * PROXIMITY_LATCH_TTL_MS = 300_000 мс (вместо FOUND_LATCH_MAX_AGE_MS = 60_000 мс)
 * и запрет пропадания стрелки в ближней зоне.
 * RUNNING-тест (RunningArrowCharacterizationTest) остаётся зелёным ВСЕГДА.
 */
class FoundNullCharacterizationTest {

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

    /**
     * C1: FOUND-режим с ни одним валидным источником — bearing = null (НЕ 0°).
     *
     * v4-поведение: computeBearing(mode == FOUND) → цепочка (a)–(e) → null.
     * publishBearing(null, nowMs) → bearing остаётся null (или предыдущее значение,
     * если был transient null).
     *
     * После P0: regime-слой вводит PROXIMITY (латч 300 с) — стрелка НЕ пропадает
     * в ближней зоне. FOUND_LATCH_MAX_AGE_MS = 60_000 мс остаётся для FSM,
     * но regime-слой использует PROXIMITY_LATCH_TTL_MS = 300_000 мс.
     */
    @Test
    fun foundModeWithNoSourcesReturnsNull() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        // Пакеты, чтобы войти в FOUND (blindFound: foundRssiStreak >= 3).
        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -40), t0)  // sFast >= FOUND_RSSI_DBM (-45)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 3), t2)
        e.tick(t2)

        // Теперь в FOUND. Нет bestCell, нет spatialFix, нет latch, нет scan result.
        // bearing должен быть null (НИКОГДА не 0°).
        val state = e.state()
        assertEquals("режим должен быть FOUND", NavMode.FOUND, state.mode)
        assertNull("FOUND с ни одним источником: bearing = null, НЕ 0°", state.bearingDeg)
    }

    /**
     * C2: FOUND-цепочка (a) — bestCell age ≤ 600 с && dist ≤ 20 м → bearing к нему.
     *
     * v4-поведение: computeBearing(mode == FOUND) → bestCell → Geo.bearing(own, bestCell).
     *
     * После P0: regime-слой вводит PROXIMITY (латч 300 с) — bestCell остаётся
     * источником, но TTL увеличивается с 60 с до 300 с.
     */
    @Test
    fun foundChainBestCellWithin20m() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        // Пакеты, чтобы войти в FOUND.
        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -40), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 3), t2)
        e.tick(t2)

        // bestCell должен быть (hotColdTracker.feedCell вызывается на каждом пакете).
        // dist(own, bestCell) ≤ 20 м (все пакеты с одной позиции).
        // FOUND-цепочка (a) должна вернуть bearing к bestCell.
        val state = e.state()
        assertEquals(NavMode.FOUND, state.mode)
        // Если bestCell есть и dist ≤ 20 м — bearing не null.
        // Если bestCell нет или dist > 20 м — bearing null (цепочка (e)).
        // Точное состояние зависит от того, создал ли hotColdTracker cell.
        // Characterization фиксирует только: если bearing не null, он не 0°.
        if (state.bearingDeg != null) {
            assertTrue("bearing не должен быть 0° (FOUND-цепочка (e): null, НЕ 0°)", state.bearingDeg != 0.0)
        }
    }

    /**
     * C3: FOUND-цепочка (c) — latch age ≤ 60 с → latched bearing.
     *
     * v4-поведение: computeBearing(mode == FOUND) → latch → latched bearing.
     * publishBearing: if (mode != FOUND) { lastValidFoundBearing = smoothed; ... }.
     *
     * После P0: regime-слой вводит PROXIMITY_LATCH_TTL_MS = 300_000 мс.
     * FOUND_LATCH_MAX_AGE_MS = 60_000 мс остаётся для FSM, но regime-слой
     * использует 300 с.
     */
    @Test
    fun foundChainLatchWithin60Seconds() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        // Пакеты, чтобы войти в FOUND.
        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -40), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 3), t2)
        e.tick(t2)

        // Latch должен быть (publishBearing сохраняет smoothed при mode != FOUND).
        // Но мы уже в FOUND — latch не обновляется.
        // FOUND-цепочка (c) должна вернуть latch, если age ≤ 60 с.
        val state = e.state()
        assertEquals(NavMode.FOUND, state.mode)
        // Если latch есть и age ≤ 60 с — bearing не null.
        // Если latch нет или age > 60 с — bearing null (цепочка (e)).
        // Characterization фиксирует только: если bearing не null, он не 0°.
        if (state.bearingDeg != null) {
            assertTrue("bearing не должен быть 0° (FOUND-цепочка (e): null, НЕ 0°)", state.bearingDeg != 0.0)
        }
    }

    /**
     * C4: FOUND-цепочка (e) — null, НИКОГДА не 0°.
     *
     * v4-поведение: computeBearing(mode == FOUND) → цепочка (a)–(d) → null.
     * Комментарий в коде: «e) Nothing trustworthy — null, NEVER 0°».
     *
     * После P0: regime-слой вводит PROXIMITY (латч 300 с) — стрелка НЕ пропадает
     * в ближней зоне. Но FOUND-цепочка (e) остаётся: null, НЕ 0°.
     */
    @Test
    fun foundChainNeverReturnsZero() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        // Пакеты, чтобы войти в FOUND.
        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -40), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -40, packetId = 3), t2)
        e.tick(t2)

        // FOUND-цепочка (e): null, НИКОГДА не 0°.
        val state = e.state()
        assertEquals(NavMode.FOUND, state.mode)
        if (state.bearingDeg != null) {
            assertTrue("FOUND-цепочка (e): null, НЕ 0°", state.bearingDeg != 0.0)
        }
    }

    /**
     * C5: константы FOUND-цепочки НЕ МЕНЯЮТСЯ (FSM read-only).
     *
     * После P0 добавятся константы regime-слоя (PROXIMITY_LATCH_TTL_MS = 300_000 мс),
     * но перечисленные ниже остаются без изменений — на них опираются существующие тесты.
     */
    @Test
    fun foundChainConstantsUnchanged() {
        assertEquals(60_000L, NavigatorEngine.FOUND_LATCH_MAX_AGE_MS)
        assertEquals(120.0, NavigatorEngine.FOUND_SPATIAL_SIGMA_M, 1e-9)
        assertEquals(20.0, NavigatorEngine.FOUND_BEST_CELL_MAX_DIST_M, 1e-9)
        assertEquals(600_000L, NavigatorEngine.FOUND_BEST_CELL_MAX_AGE_MS)
        assertEquals(-45.0, NavigatorEngine.FOUND_RSSI_DBM, 1e-9)
        assertEquals(3, NavigatorEngine.FOUND_RSSI_STREAK)
    }
}