package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import com.example.loranav.core.RayFix
import com.example.loranav.core.RssiCalibrationWizard
import com.example.loranav.core.Scan360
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

    // ── Scan360 ─────────────────────────────────────────────────────────────

    /** Стояночные замеры по всем 24 бинам → пик там, где сигнал сильнее. */
    @Test
    fun scan360FindsPeak() {
        val scan = Scan360()
        scan.start()
        for (i in 0 until 24) {
            val az = (i + 0.5) * 15.0
            // Пик у 90° (восток): −60 дБ, всё остальное −100…−110
            val rssi = if (i == 6) -60.0 else -105.0
            // 4 пакета на «стоянке» — усреднение
            repeat(4) { scan.sample(az, rssi) }
        }
        val r = scan.finish()
        assertNotNull("скан должен завершиться при полном покрытии", r)
        assertEquals(90.0, r!!.bearingDeg, 8.0)
        assertTrue("confidence должен быть высоким при контрасте 45 дБ", r.confidence > 0.9)
    }

    /** Недостаточно бинов → finish() возвращает null и сбрасывает фазу. */
    @Test
    fun scan360TooFewBins() {
        val scan = Scan360()
        scan.start()
        repeat(20) { scan.sample(90.0, -80.0) } // только один сектор
        assertNull(scan.finish())
        assertEquals(Scan360.Phase.IDLE, scan.phase)
    }

    /** Минимум резче пика → viaMinimum, азимут развёрнут на 180°. */
    @Test
    fun scan360PrefersSharpTrough() {
        val scan = Scan360()
        scan.start()
        for (i in 0 until 24) {
            val az = (i + 0.5) * 15.0
            val rssi = when (i) {
                6 -> -90.0   // «пик» — умеренный
                18 -> -120.0 // провал в 2 бина — резкий (цель за спиной)
                else -> -95.0
            }
            repeat(4) { scan.sample(az, rssi) }
        }
        val r = scan.finish()
        assertNotNull(r)
        // Провал у 270° → цель на 90°
        assertEquals(90.0, r!!.bearingDeg, 10.0)
    }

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
}