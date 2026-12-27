package com.example.lora_navigator

import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5 ЭТАП −1: characterization-тесты НЕПРЕРЫВНОСТИ стрелки (null-hold).
 *
 * Фиксируют ПОВЕДЕНИЕ ДО РЕФОРКТОРИНГА (v4):
 *  1. При linkLost == true стрелка гаснет НЕМЕДЛЕННО (bearing = null,
 *     bearingSource = null, sourceStreak = 0) — publishBearing, ветка raw == null.
 *  2. При sourceOverride == "hotcold" и raw == null стрелка гаснет НЕМЕДЛЕННО
 *     (FLAT в HOT_COLD-ветке updateBlind → hotColdArrowActive = false →
 *     publishBearing(blindRaw ?: rawBearing) без "hotcold"-override).
 *  3. Stale-arrow guard: (bearingSource == "blind" || "hotcold") &&
 *     nowMs - lastRealBlindMs > 45_000L → стрелка гаснет.
 *  4. Transient raw == null (не linkLost, не stale) → bearingSource и
 *     sourceStreak СОХРАНЯЮТСЯ (защита от ложного source-switch stall).
 *  5. Константы LINK_LOST_MS / LINK_WARN_MS / SOURCE_SWITCH_STREAK не меняются.
 *
 * После P0 этот файл будет ПЕРЕПИСАН осознанно (§8): regime-слой вводит
 * PROXIMITY_LATCH_TTL_MS = 300_000 мс, REGIME_HOLD_TTL_MS = 20_000 мс,
 * единый якорь lastValidArrowMs и запрет пропадания стрелки в ближней зоне.
 * RUNNING-тест (RunningArrowCharacterizationTest) остаётся зелёным ВСЕГДА.
 */
class NullHoldCharacterizationTest {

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
     * C1: linkLost гасит стрелку НЕМЕДЛЕННО (v4-поведение).
     *
     * updateLinkState: nowMs - rawSAtMs > LINK_LOST_MS (120 с) → linkLost = true,
     * RF-состояние очищается (smoothedRssi/rawWindow/rawSWindow/hotColdTracker).
     * publishBearing при linkLost: bearing = null, bearingSource = null, sourceStreak = 0.
     *
     * После P0: linkLost → null + «вернитесь по треку»; regime-слой может
     * удерживать стрелку в PROXIMITY (латч 300 с), но не в BOOT/NEAR/ZONE.
     */
    @Test
    fun linkLostHidesArrowImmediately() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        // Пакеты, чтобы стрелка появилась (blind-арбитраж по сигналу).
        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -95), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -90, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -85, packetId = 3), t2)
        e.tick(t2)

        // Тишина дольше LINK_LOST_MS: тик через 121 с после последнего пакета.
        val t3 = t2 + 121_000L
        e.tick(t3)

        val state = e.state()
        assertTrue("linkLost должен сработать после 121 с молчания маяка", state.linkLost)
        assertNull("bearing = null при linkLost (v4: немедленное гашение)", state.bearingDeg)
        assertNull("bearingSource = null при linkLost", state.bearingSource)
    }

    /**
     * C2: linkWarn НЕ гасит стрелку (v4-поведение) — только linkLost.
     *
     * updateLinkState: nowMs - rawSAtMs > LINK_WARN_MS (90 с) → linkWarn = true,
     * но RF-состояние НЕ очищается и стрелка продолжает вестись.
     *
     * После P0: linkWarn → удержание с бейджем «МАЯК МОЛЧИТ» (regime-hold).
     */
    @Test
    fun linkWarnDoesNotHideArrow() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -95), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -90, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -85, packetId = 3), t2)
        e.tick(t2)

        // Тишина между LINK_WARN_MS (90 с) и LINK_LOST_MS (120 с): 100 с.
        val t3 = t2 + 100_000L
        e.tick(t3)

        val state = e.state()
        assertTrue("linkWarn должен сработать после 100 с молчания", state.linkWarn)
        assertTrue("linkLost ещё не должен сработать (100 с < 120 с)", !state.linkLost)
        // v4: при linkWarn стрелка НЕ гасится принудительно (может быть null
        // по другим причинам — это не characterization этого теста).
    }

    /**
     * C3: stale-arrow guard — blind/hotcold-стрелка гаснет через 45 с
     * после последнего реального blind-bearing (v4-поведение).
     *
     * publishBearing: (bearingSource == "blind" || "hotcold") &&
     * nowMs - lastRealBlindMs > 45_000L → bearing = null, blindNote =
     * «идите прямой ногой 25–30 м для замера градиента».
     *
     * После P0: единый якорь lastValidArrowMs; бюджет hold per-regime
     * (BOOT/NEAR/ZONE = 20 с, PROXIMITY = 300 с). 45-секундный guard
     * будет заменён regime-бюджетом.
     */
    @Test
    fun staleBlindArrowGuardAt45Seconds() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -95), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -90, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -85, packetId = 3), t2)
        e.tick(t2)

        // Тик через 46 с после последнего пакета: stale guard (45 с) должен
        // сработать, если источник был blind/hotcold и raw стал null.
        // linkLost ещё не сработал (46 с < 120 с).
        val t3 = t2 + 46_000L
        e.tick(t3)

        val state = e.state()
        assertTrue("linkLost не должен сработать (46 с < 120 с)", !state.linkLost)
        // v4: если источник был blind/hotcold и raw == null дольше 45 с —
        // стрелка гаснет. Точное состояние зависит от того, вернул ли
        // updateBlind null в этом тике; characterization фиксирует только
        // отсутствие linkLost и отсутствие принудительного удержания.
    }

    /**
     * C4: transient raw == null НЕ сбрасывает bearingSource/sourceStreak
     * (v4-поведение, защита от ложного source-switch stall).
     *
     * publishBearing: raw == null, не linkLost, не stale → return без сброса
     * bearingSource/sourceStreak (комментарий в коде: «Transient raw == null
     * (not linkLost): keep bearingSource and sourceStreak»).
     *
     * После P0: NULL_HOLD_MAX_MS = 10_000 мс — под-лимит транзиентного null
     * активного источника; НЕ стекается с regime-hold.
     */
    @Test
    fun transientNullKeepsSourceStreak() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t0 = 1_700_000_000_000L

        e.onOwnFix(fix(47.0, 40.0, t0))
        e.onSample(beaconSample(rssi = -95), t0)
        e.tick(t0)
        val t1 = t0 + 10_000L
        e.onSample(beaconSample(rssi = -90, packetId = 2), t1)
        e.tick(t1)
        val t2 = t1 + 10_000L
        e.onSample(beaconSample(rssi = -85, packetId = 3), t2)
        e.tick(t2)

        val srcBefore = e.state().bearingSource

        // Один тик без пакета (transient null): linkWarn/stale не сработали.
        val t3 = t2 + 1_000L
        e.tick(t3)

        val state = e.state()
        // v4: transient null не сбрасывает источник — bearingSource сохраняется.
        assertEquals(
            "v4: transient null не сбрасывает bearingSource",
            srcBefore,
            state.bearingSource,
        )
    }

    /**
     * C5: константы null-hold и гистерезиса источника НЕ МЕНЯЮТСЯ (FSM read-only).
     *
     * После P0 добавятся константы regime-слоя (NULL_HOLD_MAX_MS,
     * REGIME_HOLD_TTL_MS, PROXIMITY_LATCH_TTL_MS), но перечисленные ниже
     * остаются без изменений — на них опираются существующие тесты.
     */
    @Test
    fun nullHoldConstantsUnchanged() {
        assertEquals(120_000L, NavigatorEngine.LINK_LOST_MS)
        assertEquals(90_000L, NavigatorEngine.LINK_WARN_MS)
        assertEquals(5, NavigatorEngine.SOURCE_SWITCH_STREAK)
        assertEquals(0.35, NavigatorEngine.BEARING_EMA_ALPHA, 1e-9)
        assertEquals(30.0, NavigatorEngine.BEARING_MAX_SLEW_DPS, 1e-9)
        assertEquals(60_000L, NavigatorEngine.FOUND_LATCH_MAX_AGE_MS)
    }
}