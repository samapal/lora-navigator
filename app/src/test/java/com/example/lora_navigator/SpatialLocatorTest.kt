package com.example.lora_navigator

import com.example.loranav.core.Geo
import com.example.loranav.core.SpatialLocator
import com.example.loranav.core.SpatialLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.max
import kotlin.random.Random

/**
 * T8: пространственный оценщик координат цели из журнала ходьбы.
 *
 * Синтетика: цель в (targetLat, targetLon); пользователь ходит по точкам
 * вокруг неё; S = S1m − 10·n·log10(d) + шум. Оценщик обязан вернуть цель
 * в пределах десятков метров при достаточной базе.
 */
class SpatialLocatorTest {

    private val targetLat = 45.0020
    private val targetLon = 35.0010
    private val s1m = -30.0
    private val nExp = 3.0

    /** Журнал: K точек вокруг цели по кругу радиуса r, S по модели + шум. */
    private fun syntheticLog(
        points: Int,
        radiusM: Double,
        noiseDb: Double,
        seed: Long = 42,
    ): List<SpatialLog.Entry> {
        val rnd = Random(seed)
        val out = mutableListOf<SpatialLog.Entry>()
        for (i in 0 until points) {
            // v2 contract: varying radius/lateral offset provides 2D track
            // geometry and >= 12 dB dynamic range; pure rings are rejected.
            val frac = if (points == 1) 0.0 else i.toDouble() / (points - 1)
            val ang = 2.0 * Math.PI * 2.0 * frac
            val r = radiusM * (0.25 + 0.75 * frac)
            val lateralM = radiusM * 0.25 * 0.3 * kotlin.math.sin(2.0 * Math.PI * 1.3 * frac)
            val e = r * kotlin.math.cos(ang) + lateralM
            val north = r * kotlin.math.sin(ang)
            val lat = targetLat + north / 110540.0
            val lon = targetLon + e / (111320.0 * kotlin.math.cos(Math.toRadians(targetLat)))
            val d = max(Geo.distance(lat, lon, targetLat, targetLon), 1.0)
            val s = s1m - 10.0 * nExp * log10(d) + rnd.nextDouble(-noiseDb, noiseDb)
            out += SpatialLog.Entry(
                tMs = 1_000_000L + i * 12_000L,
                lat = lat, lon = lon,
                headingDeg = (i * 37) % 360.0,
                sDb = s,
            )
        }
        return out
    }

    /** Гейт: меньше MIN_POINTS точек — оценки нет. */
    @Test
    fun gateRejectsTooFewPoints() {
        assertNull(SpatialLocator.estimate(syntheticLog(10, 150.0, 0.5)))
    }

    /** Гейт: база < MIN_BASE_M — оценки нет (все точки «видят» цель под одним углом). */
    @Test
    fun gateRejectsSmallBase() {
        // 30 точек в куче 30 м — база мала.
        assertNull(SpatialLocator.estimate(syntheticLog(30, 15.0, 0.5)))
    }

    /** достаточная база → оценка близко к цели (≤ 50 м при тихом шуме). */
    @Test
    fun recoversTargetWithGoodBase() {
        val log = syntheticLog(30, 150.0, 0.5)
        val fix = SpatialLocator.estimate(log, n = nExp)
        assertNotNull("оценка есть", fix)
        val err = Geo.distance(fix!!.lat, fix.lon, targetLat, targetLon)
        assertTrue("ошибка ${err} м ≤ 50 м", err <= 50.0)
        assertEquals(30, fix.usedPoints)
        assertTrue("база ≥ 50 м: ${fix.baseSpreadM}", fix.baseSpreadM >= SpatialLocator.MIN_BASE_M)
    }

    /** Шум до 2 дБ — оценка всё ещё в пределах ~100 м (робастность). */
    @Test
    fun toleratesModerateNoise() {
        val log = syntheticLog(40, 200.0, 2.0, seed = 7)
        val fix = SpatialLocator.estimate(log, n = nExp)
        assertNotNull(fix)
        val err = Geo.distance(fix!!.lat, fix.lon, targetLat, targetLon)
        assertTrue("ошибка при шуме 2 дБ: ${err} м", err <= 100.0)
    }

    @Test
    fun staleFixSuffixExplainsUnselectedBeacon() {
        assertEquals(
            " (маяк не выбран)",
            SpatialLocator.staleFixSuffix(selected = false, accM = 50f, points = 0),
        )
    }

    @Test
    fun staleFixSuffixExplainsPoorAccuracyBlockingPoints() {
        assertEquals(
            " (точки не копятся: acc=50 м)",
            SpatialLocator.staleFixSuffix(selected = true, accM = 50f, points = 0),
        )
    }

    @Test
    fun staleFixSuffixIsEmptyForHealthyState() {
        assertEquals("", SpatialLocator.staleFixSuffix(selected = true, accM = 20f, points = 0))
        assertEquals("", SpatialLocator.staleFixSuffix(selected = true, accM = 50f, points = 1))
        assertEquals("", SpatialLocator.staleFixSuffix(selected = true, accM = null, points = 0))
    }

    @Test
    fun gpsWatchdogRestartsAfter154Seconds() {
        val lastFix = 1_000_000L
        val now = lastFix + 154_000L
        assertTrue(
            SpatialLocator.shouldReregisterGps(
                gpsStarted = true,
                lastFixMs = lastFix,
                nowMs = now,
                lastReregMs = 0L,
            ),
        )
    }

    @Test
    fun gpsWatchdogCooldownSuppressesImmediateRepeat() {
        val lastFix = 1_000_000L
        val lastRereg = lastFix + 154_000L
        assertFalse(
            SpatialLocator.shouldReregisterGps(
                gpsStarted = true,
                lastFixMs = lastFix,
                nowMs = lastRereg + 30_000L,
                lastReregMs = lastRereg,
            ),
        )
    }

    /** Кольцо журнала вытесняет старые записи (T3.1: без децимации — прежнее поведение). */
    @Test
    fun ringEvictsOldEntries() {
        val log = SpatialLog(maxPoints = 10, decimate = false)
        repeat(25) { log.add(SpatialLog.Entry(it.toLong(), 45.0, 35.0, 0.0, -100.0)) }
        assertEquals(10, log.size)
        assertEquals(15L, log.snapshot().first().tMs)
    }
}