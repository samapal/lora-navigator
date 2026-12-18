package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import com.example.loranav.core.BlindLocator
import com.example.loranav.core.RayFix
import com.example.loranav.core.RssiCalibration
import com.example.loranav.core.RssiCalibrationWizard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Юнит-тесты чистой математики ядра (без Android): Scan360, RayFix,
 * RssiCalibrationWizard, AzimuthEstimator.
 */
class CoreMathTest {

    // ── RayFix ──────────────────────────────────────────────────────────────

    /** Два ортогональных луча из известных точек → точность ~metrы. */
    @Test
    fun rayFixOrthogonalRays() {
        // Точка A: (45.0, 35.0), луч на восток (90°); цель на востоке.
        // Точка B: (45.0009, 35.0) ≈ 100 м севернее, луч на юг (180°).
        // Пересечение: (45.0, 35.000X) — восточнее A, южнее B.
        val lat0 = 45.0
        val lon0 = 35.0
        val rays = listOf(
            RayFix.Ray(lat0, lon0, 90.0, 0.8, 1000L),
            RayFix.Ray(lat0 + 0.0009, lon0, 180.0, 0.8, 1000L),
        )
        val sol = RayFix.solve(rays, lat0, lon0)
        assertNotNull(sol)
        // Луч «на север» из точки B не должен тянуть оценку на юг: северная граница
        val targetLat = lat0 + 0.0009 / 2 // между A и B по широте
        assertEquals(targetLat, sol!!.lat, 0.001) // ~100 м
    }

    /** Параллельные лучи → вырожденная система, null. */
    @Test
    fun rayFixParallelRaysRejected() {
        val rays = listOf(
            RayFix.Ray(45.0, 35.0, 90.0, 0.7, 1000L),
            RayFix.Ray(45.0005, 35.0, 92.0, 0.7, 1000L), // разнос 2° < 20°
        )
        assertNull(RayFix.solve(rays, 45.0, 35.0))
    }

    /** Меньше двух лучей → null + причина в Tracker. */
    @Test
    fun rayFixTrackerNeedsTwoRays() {
        val t = RayFix.Tracker()
        t.add(RayFix.Ray(45.0, 35.0, 90.0, 0.5, 1000L))
        assertNull(t.estimate(45.0, 35.0))
        assertNotNull(t.lastRejectReason)
    }

    // ── RssiCalibrationWizard ───────────────────────────────────────────────

    /** Синтетические данные по модели rssi1m=−40, n=3 → регрессия recovering. */
    @Test
    fun calibrationFitRecoversModel() {
        val points = mutableListOf<RssiCalibrationWizard.Point>()
        for (d in RssiCalibrationWizard.PLAN_DISTANCES_M) {
            val trueRssi = -40.0 - 10.0 * 3.0 * kotlin.math.log10(d)
            repeat(5) { points += RssiCalibrationWizard.Point(d, trueRssi) }
        }
        val fit = RssiCalibrationWizard.fit(points)
        assertNotNull(fit)
        assertEquals(-40.0, fit!!.rssi1m, 0.5)
        assertEquals(3.0, fit.n, 0.05)
        assertTrue(fit.plausible)
        assertTrue("sigmaR ограничен снизу 1 дБ", fit.sigmaR in 0.9..1.1)
    }

    /** Одна точка → прямую не построить, null. */
    @Test
    fun calibrationNeedsTwoDistances() {
        val points = List(5) { RssiCalibrationWizard.Point(10.0, -70.0) }
        assertNull(RssiCalibrationWizard.fit(points))
    }

    // ── AzimuthEstimator ────────────────────────────────────────────────────

    /**
     * Горизонтальный телефон, экраном к северу: R = I, ось +Y → север,
     * азимут = 0 + склонение.
     */
    @Test
    fun azimuthFlatGripNorth() {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val az = AzimuthEstimator.trueAzimuth(identity, 1.0f, 11.0)
        assertEquals(11.0, az, 0.001)
    }

    /**
     * Вертикальный хват «экраном к себе», экран смотрит на СЕВЕР:
     * ось −Z корпуса (сквозь заднюю крышку) смотрит на ЮГ, но именно она
     * задаёт направление «куда смотрит человек» (вдоль взгляда).
     * R для поворота вокруг оси X на +90°: device +Z → world −Y (юг),
     * т.е. −Z = (0, +1) → atan2(0, 1)… нет: east=−R[2]=0, north=−R[5]=+1 → 0°.
     * Для «экраном к себе, телефон поднят» верх корпуса к северу: −Z смотрит на север.
     */
    @Test
    fun azimuthVerticalGripScreenToSelf() {
        // device +Y → world +Z (вверх), device +Z → world +Y (север)
        val r = floatArrayOf(
            1f, 0f, 0f,   // +X → восток
            0f, 0f, 1f,   // +Y → вверх: восток=0, север=0
            0f, 1f, 0f,   // +Z → север: −Z = (−R[2], −R[5]) = (0, −1) = юг → 180°
        )
        // Экран к северу ⇒ «взгляд сквозь крышку» смотрит на юг → 180°.
        // Для азимута «куда смотрит человек» (экран к лицу, цель за экраном)
        // используется ровно эта ось — направление взгляда.
        val az = AzimuthEstimator.trueAzimuth(r, 0.0f, 0.0)
        assertEquals(180.0, az, 0.001)
    }

    /** Вертикальный хват, экраном на восток: −Z смотрит на восток → 90°. */
    @Test
    fun azimuthVerticalGripEast() {
        // −Z = (восток=1, север=0) → R[2] = −1, R[5] = 0
        val r = floatArrayOf(
            0f, 0f, -1f,
            0f, 1f, 0f,
            1f, 0f, 0f,
        )
        val az = AzimuthEstimator.trueAzimuth(r, 0.0f, 0.0)
        assertEquals(90.0, az, 0.001)
    }

    /** Нормализация: отрицательный азимут со склонением → диапазон 0..360. */
    @Test
    fun azimuthNormalizesToFullCircle() {
        // −З (запад) = 270°; со склонением −11° → 259°
        val r = floatArrayOf(
            -1f, 0f, 0f,
            0f, 0f, 1f,
            0f, -1f, 0f,
        )
        // Проверим через вертикальный вариант: −Z на запад → R[2]=1
        val r2 = floatArrayOf(0f, 0f, 1f, 0f, 1f, 0f, -1f, 0f, 0f)
        val az = AzimuthEstimator.trueAzimuth(r2, 0.0f, -11.0)
        assertEquals(259.0, az, 0.001)
    }

    // ── BlindLocator (слепой поиск по сигналу без GPS маяка) ──────────────────

    /** Пик скана 360° с высокой уверенностью → ведём стрелку по нему. */
    @Test
    fun blindFollowsScanPeak() {
        val loc = BlindLocator()
        val rec = loc.recommend(
            scanBearing = 120.0, scanConfidence = 0.9,
            gradientBearing = null, gradientReliable = false,
            smoothedRssi = -95.0, rssiEstM = 300.0, headingDeg = 10.0,
        )
        assertEquals(BlindLocator.Phase.FOLLOW_BEARING, rec.phase)
        assertEquals(120.0, rec.bearingDeg!!, 0.001)
    }

    /** Нет скана, но есть достоверный градиент → идём по нему. */
    @Test
    fun blindFollowsGradientWithoutScan() {
        val loc = BlindLocator()
        val rec = loc.recommend(
            scanBearing = null, scanConfidence = 0.0,
            gradientBearing = 45.0, gradientReliable = true,
            smoothedRssi = -100.0, rssiEstM = 500.0, headingDeg = 0.0,
        )
        assertEquals(BlindLocator.Phase.FOLLOW_BEARING, rec.phase)
        assertEquals(45.0, rec.bearingDeg!!, 0.001)
    }

    /** Есть сигнал, но нет ни скана, ни градиента → нужен скан/движение. */
    @Test
    fun blindNeedsScanWithoutDirection() {
        val loc = BlindLocator()
        val rec = loc.recommend(
            scanBearing = null, scanConfidence = 0.0,
            gradientBearing = null, gradientReliable = false,
            smoothedRssi = -100.0, rssiEstM = 500.0, headingDeg = 0.0,
        )
        assertEquals(BlindLocator.Phase.NEEDS_SCAN, rec.phase)
        assertNull(rec.bearingDeg)
    }

    /** Низкая уверенность пика (<порога) — стрелку не ведём. */
    @Test
    fun blindIgnoresNoisyScanPeak() {
        val loc = BlindLocator()
        val rec = loc.recommend(
            scanBearing = 120.0, scanConfidence = 0.1,
            gradientBearing = null, gradientReliable = false,
            smoothedRssi = -95.0, rssiEstM = 300.0, headingDeg = 0.0,
        )
        assertTrue(rec.phase != BlindLocator.Phase.FOLLOW_BEARING)
    }

    /** Насыщение приёмника (цель рядом) → CLOSE, стрелку не ведём. */
    @Test
    fun blindCloseOnSaturation() {
        val loc = BlindLocator()
        val rec = loc.recommend(
            scanBearing = 120.0, scanConfidence = 0.9,
            gradientBearing = null, gradientReliable = false,
            smoothedRssi = RssiCalibration.SATURATION_DBM - 3.0, rssiEstM = null, headingDeg = 0.0,
        )
        assertEquals(BlindLocator.Phase.CLOSE, rec.phase)
        assertNull(rec.bearingDeg)
    }

    /** Нет сигнала вовсе → NEEDS_SCAN без азимута. */
    @Test
    fun blindNoSignalNeedsScan() {
        val loc = BlindLocator()
        val rec = loc.recommend(
            scanBearing = null, scanConfidence = 0.0,
            gradientBearing = null, gradientReliable = false,
            smoothedRssi = null, rssiEstM = null, headingDeg = null,
        )
        assertEquals(BlindLocator.Phase.NEEDS_SCAN, rec.phase)
        assertNull(rec.bearingDeg)
    }

    /** Оценка пересечения лучей → азимут «к точке» (север на север). */
    @Test
    fun blindBearingToFixNorth() {
        val loc = BlindLocator()
        val sol = RayFix.Solution(lat = 45.001, lon = 35.0, sigmaMajorM = 50.0, sigmaMinorM = 30.0, baseSpreadDeg = 40.0)
        val brg = loc.bearingToFix(45.0, 35.0, sol)
        assertNotNull(brg)
        assertEquals(0.0, brg!!, 2.0) // почти на север
    }

    /** Вырожденная оценка (null) → азимута нет. */
    @Test
    fun blindBearingToFixNull() {
        val loc = BlindLocator()
        assertNull(loc.bearingToFix(45.0, 35.0, null))
    }

}
