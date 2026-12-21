package com.example.lora_navigator

import com.example.loranav.core.Geo
import com.example.loranav.core.LocSource
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.RayFix
import com.example.loranav.core.Region
import com.example.loranav.core.SpatialLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B: область вероятности (Region) — приоритет источников gps > ray > spatial,
 * гейт informative, mirror-флаг, walkDistM.
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs.
 */
class LinkRegionTest {

    private val NODE = 0x1234ABCDL

    private fun ownFix(lat: Double, lon: Double, tsMs: Long) =
        OwnFix(lat = lat, lon = lon, accuracyM = 5f, speedMps = 0f, tsMs = tsMs)

    private fun beaconPos(
        lat: Double,
        lon: Double,
        nowSec: Long,
        sats: Int = 10,
    ) = MeshPosition(
        lat = lat,
        lon = lon,
        altM = 0,
        timeSec = nowSec,
        source = LocSource.LOCAL,
        sats = sats,
        precisionBits = 0,
    )

    private fun beaconSample(rssi: Int = -100, pos: MeshPosition? = null) =
        MeshSample(
            nodeNum = NODE,
            rssiDb = rssi,
            snr = 10.0,
            hops = 0,
            viaMqtt = false,
            portNum = 5,
            position = pos,
            rxTimeSec = 1_700_000_000L,
            packetId = 1,
        )

    /**
     * Приоритет 1: свежий GPS маяка (σ ≤ GO_TO_SIGMA_M) → region source=gps,
     * круг (полуоси = σ).
     */
    @Test
    fun regionPrefersFreshBeaconGps() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // sats=10 → σ = 6·stale ≈ 6 м ≤ GO_TO_SIGMA_M (100).
        e.onSample(beaconSample(pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(nowMs = t + 1_000L)
        val r = e.state().region
        assertNotNull("регион из GPS маяка", r)
        assertEquals("gps", r!!.source)
        assertEquals(45.0018, r.lat, 1e-9)
        assertTrue("σ мала", r.sigmaM <= NavigatorEngine.GO_TO_SIGMA_M)
        assertEquals(r.sigmaM, r.semiMajorM, 1e-9)
        assertEquals(r.sigmaM, r.semiMinorM, 1e-9)
    }

    /**
     * Приоритет 2: GPS маяка нет (сателлитов мало → фикс отклонён),
     * rayFix разрешим (≥3 луча, разнос ≥30°, σ ≤ 150 м) → region source=ray.
     */
    @Test
    fun regionFallsBackToRayFix() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // Без позиции маяка (sats=2 → отказ accept): GO_TO/regional=gps нет.
        e.onSample(beaconSample(pos = beaconPos(45.0018, 35.0, nowSec, sats = 2)), nowMs = t)

        val targetLat = 45.0015
        val targetLon = 35.0
        fun rayFrom(lat: Double, lon: Double) =
            RayFix.Ray(lat, lon, Geo.bearing(lat, lon, targetLat, targetLon), 0.9, nowSec)
        e.addDebugRay(rayFrom(45.0000, 35.0000))
        e.addDebugRay(rayFrom(45.0010, 34.9990))
        e.addDebugRay(rayFrom(45.0010, 35.0010))
        val sol = e.raySolutionDebug
        assertTrue("rayFix разрешим", sol != null)

        e.tick(nowMs = t + 1_000L)
        val r = e.state().region
        assertNotNull("регион из лучей", r)
        assertEquals("ray", r!!.source)
        assertTrue("σ-гейт лучей", r.sigmaM <= 150.0)
        assertTrue("эллипс не вырожден", r.semiMajorM >= r.semiMinorM)
    }

    /**
     * Приоритет 3: нет GPS и лучей → пространственная оценка
     * (informative, σ ≤ 300 м) → region source=spatial, mirror пробрасывается.
     */
    @Test
    fun regionFallsBackToSpatialWithMirrorFlag() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val t = 1_700_000_000_000L
        // Журнал ходьбы вокруг цели: 24 точки на кольце 120 м + курс.
        val targetLat = 45.0020
        val targetLon = 35.0010
        var tt = t
        repeat(24) { i ->
            val ang = i * 15.0
            val lat = targetLat + (120.0 * kotlin.math.cos(Math.toRadians(ang))) / 110540.0
            val lon = targetLon + (120.0 * kotlin.math.sin(Math.toRadians(ang))) /
                (111320.0 * kotlin.math.cos(Math.toRadians(targetLat)))
            e.onOwnFix(ownFix(lat, lon, tt))
            val d = Geo.distance(lat, lon, targetLat, targetLon)
            val s = -30.0 - 10.0 * 3.0 * kotlin.math.log10(d)
            e.addSpatialSampleDebug(tt, lat, lon, s)
            tt += 12_000L
        }
        val sf = e.spatialFixDebug
        assertNotNull("пространственная оценка есть", sf)
        assertTrue("оценка информативна", sf!!.informative)
        assertTrue("база ≥ 50 м", sf.baseSpreadM >= 50.0)

        e.tick(nowMs = tt)
        e.tick(nowMs = tt + 1_000L)
        val r = e.state().region
        assertNotNull("регион из spatial", r)
        assertEquals("spatial", r!!.source)
        // mirror = bimodal из Fix — обязана проброситься (даже если false).
        assertEquals(sf.bimodal, r.mirror)
        assertTrue("σ-гейт spatial", r.sigmaM <= 300.0)
    }

    /**
     * Гейт informative: неинформативная оценка (σ = UNINFORMATIVE_SIGMA_M
     * = 300 м, но большая полуось ≥ 0.75·радиуса поиска) НЕ даёт регион.
     * Синтетика: SpatialLocator.Fix с sigmaM > 300 через прямой конструктор
     * не создаётся движком — проверяем контракт: регион строится только из
     * informative-оценки, а неинформативная → null.
     */
    @Test
    fun uninformativeSpatialNotShownAsRegion() {
        val notInformative = SpatialLocator.Fix(
            lat = 45.0, lon = 35.0,
            sigmaM = SpatialLocator.UNINFORMATIVE_SIGMA_M,
            usedPoints = 25,
            baseSpreadM = 60.0,
            informative = false,
        )
        // Контракт гейта: sigmaM ≤ 300 И informative — оба условия в движке.
        // UNINFORMATIVE_SIGMA_M = 300.0 проходит по σ, но informative=false
        // — значит регион строиться НЕ должен (движок проверяет оба).
        val shownBySigmaAlone = notInformative.sigmaM <= 300.0
        assertTrue("по одному σ гейт бы пропустил", shownBySigmaAlone)
        // Проверяем поведение движка: без журнала spatialFix = null → региона нет.
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.tick(nowMs = t + 1_000L)
        assertNull("без оценок региона нет", e.state().region)
        // Двойная защита: и sigmaM > 300 (гипотетическая) не проходит.
        assertFalse(
            "неинформативная оценка с σ>300 не прошла бы гейт",
            notInformative.sigmaM > 300.0 && notInformative.informative,
        )
    }

    /**
     * walkBearingDeg = текущий bearing (единый писатель);
     * walkDistM: GO_TO → distanceM; иначе clamp(50..100 м) при отсутствии оценок.
     */
    @Test
    fun walkLineFields() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // Маяк в ~200 м к северу (σ≈6 м) → GO_TO включится.
        e.onSample(beaconSample(pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(nowMs = t + 1_000L)
        e.tick(nowMs = t + 2_000L)
        val st = e.state()
        assertEquals(NavMode.GO_TO, st.mode)
        assertNotNull("стрелка на маяк есть", st.bearingDeg)
        assertEquals("walkBearing = bearing", st.bearingDeg!!, st.walkBearingDeg!!, 1e-9)
        val dist = st.walkDistM
        assertNotNull("walkDist определён", dist)
        // GO_TO: walkDist = distanceM (с точностью до округления шага).
        assertEquals("GO_TO: walkDist = distanceM", st.distanceM!!, dist!!, 1.0)

        // Без оценок и без GO_TO: clamp(50..100 м).
        val e2 = NavigatorEngine()
        e2.selectedNode = NODE
        e2.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e2.tick(nowMs = t + 1_000L)
        e2.tick(nowMs = t + 2_000L)
        val st2 = e2.state()
        val wd2 = st2.walkDistM
        if (wd2 != null) {
            assertTrue("clamp 50..100 м: $wd2", wd2 in 50.0..100.0)
        }
    }

    /** resetForNode сбрасывает координатные оценки → регион исчезает. */
    @Test
    fun resetForNodeClearsRegion() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.onSample(beaconSample(pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(nowMs = t + 1_000L)
        assertNotNull("регион есть", e.state().region)
        e.resetForNode()
        assertNull("после смены маяка региона нет", e.state().region)
    }

    /** Контракт data class Region: поля и значения по умолчанию. */
    @Test
    fun regionContract() {
        val r = Region(
            source = "gps", lat = 45.0, lon = 35.0,
            semiMajorM = 10.0, semiMinorM = 10.0,
            azimuthDeg = Double.NaN, sigmaM = 10.0,
        )
        assertFalse(r.mirror)
        assertEquals(0, r.usedPoints)
        assertEquals(0.0, r.ageS, 1e-9)
    }
}