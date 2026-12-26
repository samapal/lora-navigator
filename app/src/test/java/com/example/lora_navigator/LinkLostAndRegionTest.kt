package com.example.lora_navigator

import com.example.loranav.core.Geo
import com.example.loranav.core.LocSource
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.RayFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Задача A (потеря связи: warn/lost/recover, обнуление показаний, арбитраж
 * стрелки) и задача B (область вероятности: приоритет источников, гейты,
 * mirror, «куда идти») в движке.
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs
 * (те же приёмы, что в NavigatorEngineTest/GoToTest).
 */
class LinkLostAndRegionTest {

    private val NODE = 0x1234ABCDL

    private fun ownFix(lat: Double, lon: Double, tsMs: Long, speedMps: Float = 0f) =
        OwnFix(lat = lat, lon = lon, accuracyM = 5f, speedMps = speedMps, tsMs = tsMs)

    /** Прямой пакет маяка (hops=0, не MQTT) — питает таймер линка. */
    private fun beaconSample(rssi: Int = -100, snr: Double = 10.0, pos: MeshPosition? = null) =
        MeshSample(
            nodeNum = NODE,
            rssiDb = rssi,
            snr = snr,
            hops = 0,
            viaMqtt = false,
            portNum = 3, // POSITION_APP: реальный broadcast маяка с RSSI (5 = ROUTING_ACK отфильтровывается)
            position = pos,
            rxTimeSec = 1_700_000_000L,
            packetId = 1,
        )

    /** Позиция маяка LOCAL с валидным GPS (sats≥9 → σ≈6 м). */
    private fun beaconPos(lat: Double, lon: Double, nowSec: Long, sats: Int = 10) =
        MeshPosition(
            lat = lat,
            lon = lon,
            altM = 0,
            timeSec = nowSec,
            source = LocSource.LOCAL,
            sats = sats,
            precisionBits = 0,
        )

    private fun realNowMs(): Long = System.currentTimeMillis()

    // ── Задача A: warn / lost / recover ─────────────────────────────────────

    /** Молчание > LINK_WARN_MS → linkWarn, но показания живы. */
    @Test
    fun warnRaisedAfterLinkWarnMs() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000))
        e.onSample(beaconSample(), nowMs = t)
        assertFalse(e.linkWarn)
        assertFalse(e.linkLost)

        e.tick(t + NavigatorEngine.LINK_WARN_MS + 1_000)
        assertTrue("молчание > 18 с → warn", e.linkWarn)
        assertFalse(e.linkLost)
        // warn НЕ обнуляет показания — только lost.
        assertNotNull(e.state().rssiDb)
        assertNotNull(e.state().rssiEstM)
    }

    /** Молчание > LINK_LOST_MS → lost: шкала 0, «—», advice «вернитесь по треку». */
    @Test
    fun lostAfterLinkLostMsZerosIndication() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000))
        e.onSample(beaconSample(), nowMs = t)

        e.tick(t + NavigatorEngine.LINK_LOST_MS + 1_000)
        assertTrue("молчание > 36 с → lost", e.linkLost)
        assertTrue("lost включает и warn", e.linkWarn)

        val st = e.state()
        assertNull("rssiDb при lost = null (UI «—»)", st.rssiDb)
        assertNull("rssiEstM при lost = null (UI «—»)", st.rssiEstM)
        assertNull("snr при lost = null", st.snr)
        assertEquals("шкала при lost = 0", 0.0, st.quality, 1e-9)
        assertEquals("тренд при lost = STEADY", "STEADY", st.trend)
        assertTrue(st.linkLost)
        assertTrue(st.linkWarn)
        assertNotNull("давность последнего прямого пакета", st.rssiAgeMs)
        assertTrue(
            "advice: «НЕТ СВЯЗИ … ВЕРНИТЕСЬ ПО ТРЕКУ»: ${st.advice}",
            st.advice.contains("НЕТ СВЯЗИ") && st.advice.contains("ВЕРНИТЕСЬ ПО ТРЕКУ"),
        )
    }

    /** Первый свежий пакет сбрасывает warn/lost; FOUND не затрогнут. */
    @Test
    fun freshPacketRecoversFromLost() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000))
        e.onSample(beaconSample(), nowMs = t)
        e.tick(t + NavigatorEngine.LINK_LOST_MS + 1_000)
        assertTrue(e.linkLost)

        e.onSample(beaconSample(rssi = -98), nowMs = t + 40_000)
        assertFalse("свежий пакет сбрасывает lost", e.linkLost)
        assertFalse("свежий пакет сбрасывает warn", e.linkWarn)
        assertNotNull(e.state().rssiDb)
    }

    /**
     * При lost ЖИВЫЕ RF-источники стрелки запрещены: градиент, который вёл
     * стрелку до потери, обязан её погасить (оценок координатных нет →
     * bearing = null, а не «старый» курс на точку контакта/трек).
     */
    @Test
    fun lostForbidsGradientBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        val t = realNowMs()
        // Physically realistic scenario:
        // - 12–15 samples, straight-line legs of ~10 m (odometer steps via onOwnFix)
        // - signal drop 1.5–2.5 dB per step (path-loss exponent ~3 at 100–200 m)
        // - absolute S in band where distanceFrom(S) stays ≤ 250 m
        //   (start around -85..-90 dBm with default rssi1m=-30, n=3)
        // - packet interval 12_000 ms so burst filter never engages
        // - baseM >= 25 m and sampleCount >= 6 for reliable gradient
        e.onOwnFix(ownFix(45.0, 35.0, t - 200_000))
        e.setHeading(0.0, wallClockMs = t - 200_000)
        
        var tt = t - 200_000L
        // 12 samples × 8 m = 96 m total — within GradientTracker.maxBaseM (120 m)
        val numSamples = 12
        val stepDistanceM = 8.0  // 8 m per step
        val dbPerStep = 2.0  // 2 dB per step (realistic path loss)
        val startRssi = -75.0  // Start at -75 dBm (distanceFrom ≈ 63 m with n=3, within 250 m cone)
        
        for (i in 0 until numSamples) {
            tt += 12_000L  // 12 s between packets (beacon cadence)
            
            // Zig-zag north to break collinearity in ENU space (MНК needs 2D spread)
            val latDelta = stepDistanceM / 111320.0
            // Offset by (i+1) so the first sample is already displaced from baseline
            val lat = 45.0 + (i + 1) * latDelta
            // Lateral zig-zag: ±3 m east/west
            val lateralM = if (i % 2 == 0) 3.0 else -3.0
            val lon = 35.0 + lateralM / (111320.0 * kotlin.math.cos(Math.toRadians(45.0)))
            
            // Varying heading for shadow term eligibility (≥45° spread, ≥6 samples)
            val heading = i * 35.0  // 0, 35, 70, ... → spread > 45°
            e.setHeading(heading, wallClockMs = tt)
            
            // Speed: 10 m / 12 s ≈ 0.83 m/s (walking pace) — needed for
            // odometer to accept the step when accuracy noise floor is ~4.25 m
            e.onOwnFix(ownFix(lat, lon, tt, speedMps = 0.83f))
            
            // Signal decreases by dbPerStep each step
            // Start at -75 dBm (distanceFrom(-75) with rssi1m=-30, n=3 ≈ 63 m,
            // well within 250 m cone gate). End at -75 - 13*2 = -101 dBm
            // (distanceFrom(-101) ≈ 800 m — still beyond cone, but the LAST
            // sample's estM is what matters for computeBearing's cone gate,
            // and the EMA smooths it; gradient itself uses raw S).
            val rssi = startRssi - i * dbPerStep
            e.onSample(beaconSample(rssi = rssi.toInt(), snr = 8.0), nowMs = tt)
        }
        
        // Debug: print gradient state to diagnose any remaining issues
        println("Odometer totalM: ${e.odometer.totalM} m")
        println("Gradient samples: ${e.gradientSampleLevels.size}")
        println("Gradient base: ${e.state().gradientBaseM} m")
        println("Gradient reliable: ${e.state().gradientReliable}")
        
        // PHYS-фикс 24.12: гистерезис SOURCE_SWITCH_STREAK=5 — тикаем
        // серию до подтверждения источника (не зависим от константы).
        var tickMs = tt
        var bearing: Double? = null
        for (i in 0 until NavigatorEngine.SOURCE_SWITCH_STREAK + 2) {
            tickMs += 1_000
            e.tick(tickMs)
            bearing = e.state().bearingDeg
            if (bearing != null) break
        }
        
        // If still null, print diagnostics
        if (bearing == null) {
            println("BEARING IS NULL - diagnostics:")
            println("  compassUntrusted: ${e.state().compassUntrusted}")
            println("  wedgeBearing: ${e.state().wedgeBearing}")
            println("  rssiDb: ${e.state().rssiDb}")
            println("  rssiEstM: ${e.state().rssiEstM}")
            println("  gradientBaseM: ${e.state().gradientBaseM}")
            println("  gradientReliable: ${e.state().gradientReliable}")
        }
        
        assertNotNull("до потери стрелку ведёт градиент", bearing)

        e.tick(tt + NavigatorEngine.LINK_LOST_MS + 1_000)
        assertTrue(e.linkLost)
        assertNull(
            "при lost градиент запрещён, координатных оценок нет → bearing = null",
            e.state().bearingDeg,
        )
    }

    /** При lost координатные оценки РАЗРЕШЕНЫ: RayFix продолжает вести стрелку. */
    @Test
    fun lostKeepsRayFixBearing() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 60_000))
        e.onSample(beaconSample(), nowMs = t)
        /* Два ортогональных луча с conf=1: σ-эллипс ≈ 150 м (ровно на гейте),
           разнос базы 90° ≥ 30° — оценка валидна. */
        e.addDebugRay(RayFix.Ray(45.0000, 35.0000, 0.0, 1.0, t / 1000L))
        e.addDebugRay(RayFix.Ray(45.0009, 35.0000, 90.0, 1.0, t / 1000L))
        // PHYS-фикс 24.12: гистерезис SOURCE_SWITCH_STREAK=5 — тикаем
        // серию до подтверждения источника.
        var tickMs = t
        var rayBrg: Double? = null
        for (i in 0 until NavigatorEngine.SOURCE_SWITCH_STREAK + 2) {
            tickMs += 1_000
            e.tick(tickMs)
            rayBrg = e.state().bearingDeg
            if (rayBrg != null) break
        }
        assertNotNull("до потери стрелку ведёт RayFix", rayBrg)

        e.tick(t + NavigatorEngine.LINK_LOST_MS + 1_000)
        assertTrue(e.linkLost)
        val st = e.state()
        assertNotNull("при lost RayFix разрешён — стрелка жива", st.bearingDeg)
        val expect = Geo.bearing(45.0, 35.0, st.rayFixLat!!, st.rayFixLon!!)
        val err = ((st.bearingDeg!! - expect + 540.0) % 360.0) - 180.0
        assertTrue("стрелка всё ещё НА МАЯК ( ray-оценка ), не на трек", kotlin.math.abs(err) < 5.0)
    }

    // ── Задача B: область вероятности ───────────────────────────────────────

    /**
     * Приоритет региона: свежий GPS маяка (σ ≤ GO_TO_SIGMA_M) побеждает
     * RayFix — даже когда лучи уже есть.
     */
    @Test
    fun gpsBeaconRegionHasPriority() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = realNowMs() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000))
        // Маяк в ~200 м к северу; sats=10 → σ ≈ 6 м ≪ GO_TO_SIGMA_M.
        e.onSample(beaconSample(pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(t + 1_000)
        val st = e.state()
        assertEquals(NavMode.GO_TO, st.mode)
        assertNotNull(st.region)
        assertEquals("регион — GPS маяка", "gps", st.region!!.source)
        assertTrue("полуоси = круг σ", st.region!!.semiMajorM <= NavigatorEngine.GO_TO_SIGMA_M)
        assertEquals(st.region!!.semiMajorM, st.region!!.semiMinorM, 1e-9)

        /* Лучи есть — но GPS свежее и точнее: регион НЕ меняется. */
        e.addDebugRay(RayFix.Ray(45.0000, 35.0000, 0.0, 1.0, t / 1000L))
        e.addDebugRay(RayFix.Ray(45.0009, 35.0000, 90.0, 1.0, t / 1000L))
        e.tick(t + 2_000)
        assertEquals("приоритет GPS сохраняется", "gps", e.state().region!!.source)
        assertNotNull("GO_TO: «куда идти» = дистанция до маяка", e.walkDistDebug)
    }

    /** Без GPS маяка регион отдаётся RayFix (σ-эллипс, гейты σ≤150 / разнос≥30°). */
    @Test
    fun rayRegionWhenNoBeaconGps() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 60_000))
        e.onSample(beaconSample(), nowMs = t)
        e.addDebugRay(RayFix.Ray(45.0000, 35.0000, 0.0, 1.0, t / 1000L))
        e.addDebugRay(RayFix.Ray(45.0009, 35.0000, 90.0, 1.0, t / 1000L))
        e.tick(t + 1_000)
        val st = e.state()
        assertNotNull(st.region)
        assertEquals("регион — RayFix", "ray", st.region!!.source)
        assertEquals(2, st.region!!.usedPoints)
        assertFalse("у лучей нет зеркальности", st.region!!.mirror)
        /* «Куда идти» для ray — дистанция до пересечения лучей. */
        val expect = Geo.distance(45.0, 35.0, st.rayFixLat!!, st.rayFixLon!!)
        assertEquals(expect, e.walkDistDebug!!, 1.0)
    }

    /** Вырожденные лучи (разнос < 30°).region НЕ дают — гейт RayFix. */
    @Test
    fun degenerateRaysGiveNoRegion() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 60_000))
        e.onSample(beaconSample(), nowMs = t)
        // Разнос 10° < MIN_BASE… но ≥ RayFix.MIN_BASE_DEG(20)? Нет: 10 < 20 → solution null.
        e.addDebugRay(RayFix.Ray(45.0000, 35.0000, 0.0, 1.0, t / 1000L))
        e.addDebugRay(RayFix.Ray(45.0009, 35.0000, 10.0, 1.0, t / 1000L))
        e.tick(t + 1_000)
        assertNull("вырожденный rayFix → решения нет", e.raySolutionDebug)
        assertNull("региона нет (гейт ray)", e.state().region)
    }

    /**
     * Пространственная оценка: регион source="spatial" с эллипсом облака,
     * mirror = SpatialLocator.bimodal (проброс флага «ЗЕРКАЛО: 2 гипотезы»),
     * ageS из момента пересчёта.
     */
    @Test
    fun spatialRegionWithMirrorAndAge() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 120_000))
        e.onSample(beaconSample(), nowMs = t)
        /* Спираль точек вокруг цели (как SpatialLocatorV2Test.spiralLog):
           радиусы 40..260 м, шаг курса 37°, идеальная синтетика n=3. */
        val targetLat = 45.001
        val targetLon = 35.0005
        for (i in 0 until 40) {
            val r = 40.0 + i * (220.0 / 39.0)
            val a = Math.toRadians(i * 37.0)
            val lat = targetLat + r * cos(a) / 110540.0
            val lon = targetLon + r * sin(a) / (111320.0 * cos(Math.toRadians(targetLat)))
            val s = -30.0 - 30.0 * kotlin.math.log10(r)
            e.addSpatialSampleDebug(t + i * 1_000L, lat, lon, s)
        }
        e.tick(t + 60_000)
        val fix = e.spatialFixDebug
        assertNotNull(" spatial-оценка построена", fix)
        assertTrue("оценка информативна на базе 40..260 м", fix!!.informative)
        val st = e.state()
        assertNotNull(st.region)
        assertEquals("регион — SpatialLocator", "spatial", st.region!!.source)
        assertEquals("mirror проброшен из Fix.bimodal", fix.bimodal, st.region!!.mirror)
        assertEquals(fix.usedPoints, st.region!!.usedPoints)
        assertEquals(fix.majorAxisM, st.region!!.semiMajorM, 1e-6)
        assertEquals(fix.minorAxisM, st.region!!.semiMinorM, 1e-6)
        assertNotNull("возраст оценки проставлен", st.region!!.ageS)
        /* «Куда идти» для spatial — совет вдоль большой оси (adviceM). */
        if (fix.adviceM > 0.0) {
            assertEquals(fix.adviceM, e.walkDistDebug!!, 1e-6)
        }
    }

    /** Гейт SpatialLocator (<20 точек) не пройден → spatial-региона нет. */
    @Test
    fun spatialGateNotPassedMeansNoRegion() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.setArrowMode(NavigatorEngine.ArrowMode.AUTO)
        val t = realNowMs()
        e.onOwnFix(ownFix(45.0, 35.0, t - 60_000))
        e.onSample(beaconSample(), nowMs = t)
        // Только 5 точек: гейт MIN_POINTS (20) не пройден — оценки нет вовсе.
        for (i in 0 until 5) {
            e.addSpatialSampleDebug(t + i * 1_000L, 45.0 + i * 0.0002, 35.0, -95.0)
        }
        e.tick(t + 60_000)
        assertNull("гейт не пройден — оценки нет", e.spatialFixDebug)
        assertNull("региона нет", e.state().region)
        // walkDist не null: движок возвращает fallback из RSSI (estM),
        // даже когда региона нет — это намеренное поведение (else-ветка
        // updateRegion: clamp(dist ?: estM, WALK_DIST_MIN_M..WALK_DIST_MAX_M)).
        assertNotNull("fallback walkDist из RSSI", e.walkDistDebug)
        assertTrue(
            "walkDist в диапазоне clamp",
            e.walkDistDebug!! >= NavigatorEngine.WALK_DIST_MIN_M &&
                e.walkDistDebug!! <= NavigatorEngine.WALK_DIST_MAX_M
        )
    }

    // ── Сброс при смене узла ────────────────────────────────────────────────

    /** resetForNode сбрасывает warn/lost, регион и «куда идти». */
    @Test
    fun resetForNodeClearsLinkAndRegion() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = realNowMs() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000))
        e.onSample(beaconSample(pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(t + 1_000)
        assertNotNull("регион до сброса", e.state().region)
        e.tick(t + NavigatorEngine.LINK_LOST_MS + 1_000)
        assertTrue(e.linkLost)

        e.resetForNode()
        assertFalse(e.linkWarn)
        assertFalse(e.linkLost)
        val st = e.state()
        assertFalse(st.linkLost)
        assertFalse(st.linkWarn)
        assertNull("регион сброшен", st.region)
        assertNull("«куда идти» сброшено", st.walkBearingDeg)
        assertNull(e.walkDistDebug)
        assertNull("состояние линка сброшено", e.rssiAgeMs)
    }
}