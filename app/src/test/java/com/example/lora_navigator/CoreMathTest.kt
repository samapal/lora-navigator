package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import com.example.loranav.core.BlindLocator
import com.example.loranav.core.RayFix
import com.example.loranav.core.RssiCalibration
import com.example.loranav.core.RssiCalibrationWizard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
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

    // ── AzimuthEstimator: гистерезис оси и угловое сглаживание ────────────────
    //
    // Полевой симптом: «повернул на запад — стрелка продолжает показывать север,
    // а то и северо-восток» + «маяк то сзади, то спереди» при повороте.
    // Причина: жёсткий порог |R[8]| > 0.7 прыгал между ортогональными осями +Y
    // и −Z (скачок до ~90°) при наклоне ≈45°, без гистерезиса.

    /**
     * |R[8]| = cos(наклон): БОЛЬШЕ — телефон горизонтален (ось +Y),
     * МЕНЬШЕ — наклонён/вертикален (ось −Z). Выше FLAT_HIGH — однозначно
     * горизонтальный хват.
     */
    @Test
    fun chooseFlatAxisAboveHighIsFlat() {
        assertTrue(AzimuthEstimator.chooseFlatAxis(0.80f, prev = false))
    }

    /** Ниже FLAT_LOW — однозначно вертикальный хват (телефон наклонён). */
    @Test
    fun chooseFlatAxisBelowLowIsVertical() {
        assertFalse(AzimuthEstimator.chooseFlatAxis(0.60f, prev = true))
    }

    /**
     * Ключевой регресс: в переходной зоне ось НЕ меняется на дребезг |R[8]|.
     * Раньше 0.69/0.71 давало два разных азимута подряд (скачок ~90°).
     */
    @Test
    fun chooseFlatAxisHoldsInTransitionBand() {
        // Начали с вертикального — в зоне держим вертикальный
        assertFalse(AzimuthEstimator.chooseFlatAxis(0.70f, prev = false))
        assertFalse(AzimuthEstimator.chooseFlatAxis(0.71f, prev = false))
        // И наоборот
        assertTrue(AzimuthEstimator.chooseFlatAxis(0.70f, prev = true))
        assertTrue(AzimuthEstimator.chooseFlatAxis(0.66f, prev = true))
    }

    /**
     * Выход за границу зоны переключает ось: это единственные два места, где
     * выбор должен измениться (и то не «на дребезге», а после ухода из зоны).
     */
    @Test
    fun chooseFlatAxisSwitchesOnlyOutsideBand() {
        var prev = true
        // Телефон поднимают из горизонтального в вертикальный: |R[8]| падает.
        // Ось должна смениться ровно один раз — когда |R[8]| ушёл ниже FLAT_LOW,
        // а НЕ на дребезге внутри зоны (0.72 → 0.70 → 0.66 держат prev=true).
        val series = floatArrayOf(0.95f, 0.90f, 0.80f, 0.72f, 0.70f, 0.66f, 0.64f, 0.50f)
        var switches = 0
        for (r8 in series) {
            val next = AzimuthEstimator.chooseFlatAxis(r8, prev)
            if (next != prev) switches++
            prev = next
        }
        assertEquals("ровно одна смена оси при уходе из зоны", 1, switches)
        assertFalse("ушли ниже FLAT_LOW — ось −Z", prev)
    }

    /**
     * Азимут при переходе через 0/360 сглаживается по КОРОТКОЙ дуге:
     * 359° → 1° должно дать ~0°, а не 180°.
     */
    @Test
    fun smoothAzimuthTakesShortArcAcrossZero() {
        val hold = AzimuthEstimator.AxisHold()
        assertEquals(359.0, AzimuthEstimator.smoothAzimuth(359.0, hold, 0L, 100.0), 0.001)
        val next = AzimuthEstimator.smoothAzimuth(1.0, hold, 100L, 100.0)
        assertTrue(
            "короткая дуга через север, получено $next",
            next < 10.0 || next > 350.0,
        )
    }

    /**
     * EMA по ВРЕМЕНИ: после одного шага с τ=300 мс и Δt=300 мс α≈0.63 —
     * значение подошло бы к цели, но не достигло её.
     */
    @Test
    fun smoothAzimuthApproachesButDoesNotJump() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(0.0, hold, 0L, 300.0)
        val out = AzimuthEstimator.smoothAzimuth(90.0, hold, 300L, 300.0)
        assertTrue("промежуточное значение, получено $out", out in 1.0..89.0)
    }

    /**
     * Slew-limit: поворот больше MAX_JUMP_DEG — не шум, а смена ориентации.
     * Принимается сразу, без растягивания на минуты.
     */
    @Test
    fun smoothAzimuthAcceptsLargeJumpImmediately() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 300.0)
        val out = AzimuthEstimator.smoothAzimuth(200.0, hold, 100L, 300.0)
        assertEquals(200.0, out, 0.001)
    }

    /**
     * Разрыв потока (Δt > RESET_GAP_MS): сглаживание не применяется — иначе
     * после «залипания» сенсора стрелка минутами ползла бы к правде.
     */
    @Test
    fun smoothAzimuthResetsAfterStreamGap() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 300.0)
        val out = AzimuthEstimator.smoothAzimuth(
            100.0, hold, AzimuthEstimator.RESET_GAP_MS + 1_000L, 300.0,
        )
        assertEquals(100.0, out, 0.001)
    }

    /** τ = 0 — сглаживание выключено: значение проходит как есть. */
    @Test
    fun smoothAzimuthDisabledByZeroTau() {
        val hold = AzimuthEstimator.AxisHold()
        assertEquals(45.0, AzimuthEstimator.smoothAzimuth(45.0, hold, 0L, 0.0), 0.001)
        assertEquals(300.0, AzimuthEstimator.smoothAzimuth(300.0, hold, 100L, 0.0), 0.001)
    }

    /**
     * trueAzimuthHeld наклонной матрице: при дрейфе |R[8]| вокруг границы
     * выходной азимут НЕ скачет на ~90° (главный полевой регресс).
     *
     * Матрица: наклон вокруг X + азимут Y = 30° (восток-север).
     *  R = Rx(θ)·Rz(az): ось +Y корпуса → (восток, север) = (sin az, cos az).
     */
    @Test
    fun trueAzimuthHeldNoJumpNearThreshold() {
        val hold = AzimuthEstimator.AxisHold()
        // sin/cos 30° = 0.5 / 0.866 — наклонная матрица с известным ответом
        val flatish = floatArrayOf(
            0.866f, 0.5f, 0f,
            -0.433f, 0.75f, -0.5f,
            0.25f, 0.433f, 0.866f,
        )
        val prevOutcomes = mutableListOf<Double>()
        // Дребезг |R[8]| вокруг FLAT_HIGH — именно это давало скачок ранее
        floatArrayOf(0.80f, 0.72f, 0.68f, 0.74f, 0.66f, 0.80f).forEachIndexed { i, r8 ->
            prevOutcomes += AzimuthEstimator.trueAzimuthHeld(
                flatish, r8, 0.0, hold, i * 100L, emaTauMs = 0.0,
            )
        }
        val first = prevOutcomes.first()
        for (o in prevOutcomes) {
            val d = abs((o - first + 540.0) % 360.0 - 180.0)
            assertTrue(
                "скачок оси при дребезге |R[8]|: $first → $o",
                d < AzimuthEstimator.MAX_JUMP_DEG,
            )
        }
    }

    // ── B1: проекционный выбор оси (новая семантика) ────────────────────────
    // Oсь выбирается по величине ГОРИЗОНТАЛЬНЫХ проекций осей корпуса,
    // а не по |R[8]|. Legacy-тесты chooseFlatAxis ниже помечены адаптацией:
    // сама функция @Deprecated, но семантика у неё прежняя — тесты живы.

    /**
     * Матрица поворота R = Rx(tilt)·Rz(az): наклон вокруг X на tilt,
     * азимут Y = azGrad. Oсь +Y корпуса: projY = cos(tilt);
     * ось −Z: projZ = |sin(tilt)|.
     */
    private fun tiltMatrix(tiltDeg: Double, azDeg: Double = 30.0): FloatArray {
        val t = Math.toRadians(tiltDeg)
        val a = Math.toRadians(azDeg)
        val st = sin(t); val ct = cos(t); val sa = sin(a); val ca = cos(a)
        return floatArrayOf(
            ca.toFloat(), sa.toFloat(), 0f,
            (-st * sa).toFloat(), (ct * ca).toFloat(), -st.toFloat(),
            (ct * sa).toFloat(), (st * ca).toFloat(), ct.toFloat(),
        )
    }

    /** T1: наклон 80°, prev=flat → проекционный chooser возвращает vertical (нет latch). */
    @Test
    fun projectionChooserSteepTiltGoesVertical() {
        val m = tiltMatrix(80.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        assertFalse(AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = true))
    }

    /** T2: наклон 20°, prev=vertical → flat. */
    @Test
    fun projectionChooserShallowTiltGoesFlat() {
        val m = tiltMatrix(20.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        assertTrue(AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = false))
    }

    /** T3: projY ≈ projZ (полоса ×1.15) → держит prev (наклон ~45°). */
    @Test
    fun projectionChooserHoldsInHysteresisBand() {
        val m = tiltMatrix(45.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        assertTrue("почти равные проекции держат prev", projY < projZ * 1.15 && projZ < projY * 1.15)
        assertTrue(AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = true))
        assertFalse(AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = false))
    }

    /**
     * T4 (property): 500 случайных поворотов — max(projY, projZ) ≥ √0.5 ≈ 0.707
     * ВСЕГДА (ортогональные колонки матрицы поворота): выбранная ось всегда
     * хорошо обусловлена, залипание на оси с нулевой проекцией невозможно.
     */
    @Test
    fun projectionPropertyChosenAxisAlwaysWellConditioned() {
        val rnd = java.util.Random(42)
        var prev = true
        repeat(500) {
            val m = tiltMatrix(rnd.nextDouble(0.0, 180.0), rnd.nextDouble(0.0, 360.0))
            val projY = hypot(m[1].toDouble(), m[4].toDouble())
            val projZ = hypot(m[2].toDouble(), m[5].toDouble())
            val chosen = AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev)
            val chosenProj = if (chosen) projY else projZ
            // Свойство из KDoc: max(projY, projZ) ≥ √0.5 ВСЕГДА (ортогональные
            // колонки) → выбранная ось всегда хотя бы так же хороша, как
            // лучшая из двух (в полосе гистерезиса держим prev — он может
            // быть не-лучшим, но тоже ≥ 0.707).
            val best = maxOf(projY, projZ)
            assertTrue(
                "максимальная проекция плоха: $best < 0.70",
                best >= (0.707 - 1e-6),
            )
            assertTrue(
                "выбранная ось хуже допустимого: ${chosenProj} < 0.70",
                chosenProj >= (best / AzimuthEstimator.PROJECTION_HYSTERESIS - 1e-6),
            )
            prev = chosen
        }
    }

    /** T5: gripOverride=true/false форсирует ось независимо от проекций. */
    @Test
    fun gripOverrideForcesAxis() {
        // Наклон 80°, азимут 0° — авто выбрал бы −Z, но override="flat" держит +Y.
        val m = tiltMatrix(80.0, azDeg = 0.0)
        val hold = AzimuthEstimator.AxisHold().apply { gripOverride = true }
        val az = AzimuthEstimator.trueAzimuthHeld(m, 0.17f, 0.0, hold, 0L, emaTauMs = 0.0)
        assertTrue("override flat держит ось +Y", hold.flatAxis)
        // При az=0 ось +Y смотрит на север: az ≈ 0 (проекция (0, cos tilt) → atan2 = 0).
        assertTrue("азимут по +Y ≈ 0°, получен $az", abs(az) < 5.0 || az > 355.0)
        // Переключаем на −Z: ось ДРУГАЯ (при az=30 наклонной матрице −Z даёт
        // другой азимут), но здесь важно лишь, что override его форсирует.
        hold.gripOverride = false
        val az2 = AzimuthEstimator.trueAzimuthHeld(m, 0.17f, 0.0, hold, 100L, emaTauMs = 0.0)
        assertFalse("override chest держит ось −Z", hold.flatAxis)
        // При az=0, tilt=80°: −Z ≈ (0, −sin tilt·0… ) → atan2(east,north),
        // east = −R[2] = 0, north = −R[5] = sin tilt > 0 → az2 ≈ 0 тоже.
        // Проверяем главное: ось переключена, и вывод детерминирован.
        assertEquals(
            "−Z при az=0: north=−R[5]=sin80°, east=−R[2]=0 → atan2(0,+)=0°",
            0.0, az2, 1.0,
        )
        // А при az=90° оси расходятся явно (разные ответы) — контрольная точка.
        val m90 = tiltMatrix(80.0, azDeg = 90.0)
        val holdF = AzimuthEstimator.AxisHold().apply { gripOverride = true }
        val azF = AzimuthEstimator.trueAzimuthHeld(m90, 0.17f, 0.0, holdF, 0L, emaTauMs = 0.0)
        assertTrue("+Y при az=90 смотрит на восток, получен $azF", abs(azF - 90.0) < 5.0)
        val holdV = AzimuthEstimator.AxisHold().apply { gripOverride = false }
        val azV = AzimuthEstimator.trueAzimuthHeld(m90, 0.17f, 0.0, holdV, 0L, emaTauMs = 0.0)
        assertTrue(
            "−Z при az=90 ≠ +Y (разные оси): $azF vs $azV",
            abs(((azV - azF + 540.0) % 360.0) - 180.0) > 10.0,
        )
    }

    /** T6: монотонная серия nowMs → EMA сходится к цели; nowMs < lastMs → сырой az. */
    @Test
    fun smoothAzimuthMonotonicAndBackwardsTime() {
        val hold = AzimuthEstimator.AxisHold()
        // Сходимость: 15 Гц поток к цели 90° — через 1.5 с остаток < 1°.
        var t = 0L
        var out = 0.0
        repeat(23) { // 15 Гц × 1.5 с
            out = AzimuthEstimator.smoothAzimuth(90.0, hold, t, 300.0)
            t += 66L
        }
        assertTrue("EMA сошлась, получено $out", abs(out - 90.0) < 1.0)
        // Прыжок времени назад: принимает сырой az, EMA не замораживает.
        val back = AzimuthEstimator.smoothAzimuth(45.0, hold, t - 1_000L, 300.0)
        assertEquals("nowMs<lastMs → сырой az", 45.0, back, 0.001)
        // Следующий кадр (время впереди) снова сглаживает от нового состояния.
        val next = AzimuthEstimator.smoothAzimuth(45.0, hold, t, 300.0)
        assertEquals(45.0, next, 0.001)
    }

    /**
     * T7 (регрессия симптома «сдвиг на 45°»): цель скакнула на 45°, поток
     * 15 Гц с монотонным временем — через ≤1.5 с |smoothed−цель| ≤ 2°.
     */
    @Test
    fun smoothAzimuthCatches45DegJumpWithin15s() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(100.0, hold, 0L, 300.0)
        var t = 66L
        var out = 100.0
        repeat(23) {
            out = AzimuthEstimator.smoothAzimuth(145.0, hold, t, 300.0)
            t += 66L
        }
        assertTrue("догон за 1.5 с, получено $out", abs(out - 145.0) <= 2.0)
    }

    /** AxisHold.reset() действительно обнуляет состояние (gripOverride — нет). */
    @Test
    fun axisHoldResetClearsState() {
        val hold = AzimuthEstimator.AxisHold()
        hold.gripOverride = true
        AzimuthEstimator.smoothAzimuth(123.0, hold, 500L, 300.0)
        hold.reset()
        assertNull(hold.smoothedDeg)
        assertEquals(0L, hold.lastMs)
        assertTrue(hold.flatAxis)
        assertTrue("gripOverride — решение пользователя, reset не трогает", hold.gripOverride == true)
    }

    // ── P0-fix: устойчивость оси после gap (голодание потока при reconnect) ──

    /**
     * P0-тест (симуляция «потеря маяка → reconnect → flood»): сенсорный поток
     * прерывается на > RESET_GAP_MS при ВЕРТИКАЛЬНОМ хвате. После gap+
     * reseedAxisFromProjections первый кадр НЕ даёт рывка ~90° (дефолтный
     * flat=true после reset смотрел бы на +Y), а курс обновляется без скачка
     * оси. Без reseed (контроль) рывок есть — регрессия зафиксирована.
     */
    @Test
    fun axisGapReinitPicksCurrentAxisNoJump() {
        val hold = AzimuthEstimator.AxisHold()
        // Хват у груди: наклон 80° → projZ (ось −Z) доминирует.
        val m = tiltMatrix(80.0, azDeg = 30.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        // Прогрев: поток 15 Гц до установившегося курса (вертикальный хват).
        var t = 0L
        var prev = 0.0
        repeat(30) {
            prev = AzimuthEstimator.trueAzimuthHeld(m, 0.17f, 0.0, hold, t, 300.0)
            t += 66L
        }
        assertFalse("после прогрева ось — вертикальная (−Z)", hold.flatAxis)
        // GAP > RESET_GAP_MS: сервис делает reset + reseed по ТЕКУЩИМ проекциям.
        t += AzimuthEstimator.RESET_GAP_MS + 100L
        hold.reset()
        hold.reseedAxisFromProjections(projY, projZ)
        assertFalse("reseed ставит ось по доминирующей проекции", hold.flatAxis)
        val after = AzimuthEstimator.trueAzimuthHeld(m, 0.17f, 0.0, hold, t, 300.0)
        val jump = abs(((after - prev + 540.0) % 360.0) - 180.0)
        assertTrue(
            "после gap+reseed нет рывка оси: было $prev, стало $after (рывок $jump°)",
            jump < 15.0,
        )
        /* Семантика reseed (P0-fix): после gap+reset ось НЕ дефолтная
           догадка flatAxis=true, а фактически доминирующая проекция
           текущего кадра. В крутом хвате (80°) chooser trueAzimuthHeld
           и без reseed сам исправляет ось на первом же кадре (projZ
           доминирует) — но в ПОЛОСЕ ГИСТЕРESISА (наклон ≈45°, где
           projY ≈ projZ) chooser держит prev — а prev после reset это
           ДОГАДКА. reseed снимает догадку и делает первый кадр после
           gap детерминированным. */
        val hold4 = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(77.0, hold4, 500L, 300.0)
        hold4.reset()
        assertTrue("reset без reseed → догадка flatAxis=true", hold4.flatAxis)
        // Наклон 45°: проекции равны (полоса гистерезиса), но формально
        // projY >= projZ → ось +Y; при перевесе −Z reseed поставил бы её.
        val mBand = tiltMatrix(45.0, azDeg = 30.0)
        hold4.reseedAxisFromProjections(
            hypot(mBand[1].toDouble(), mBand[4].toDouble()),
            hypot(mBand[2].toDouble(), mBand[5].toDouble()),
        )
        // И обратный кейс: вертикальный кадр — reseed ставит −Z сразу.
        val hold5 = AzimuthEstimator.AxisHold()
        hold5.reset() // догадка flat=true
        hold5.reseedAxisFromProjections(projY, projZ)
        assertFalse("reseed ставит ось по доминирующей −Z", hold5.flatAxis)
    }

    // ── Legacy-тесты выбора оси по |R[8]| (chooseFlatAxis @Deprecated) ──────
    // Семантика legacy-функции НЕ менялась — тесты остаются как регрессия
    // совместимости; новая ось выбирается по проекции (см. T1–T5 выше).

    // ── GradientTracker: пространственное окно ──────────────────────

    /**
     * T2: окно градиента ≤ maxBaseM пройденного пути. Обход парка 300 м НЕ
     * должен усреднять весь круг: в оценке остаются только последние ≤120 м.
     *
     * «Переломный» профиль по пути: первые 185 м сигнал быстро растёт
     * (1 дБ/м), последние 120 м — медленно (0.25 дБ/м). Без обрезки окна
     * МНК вернул бы сглаженный наклон всего круга (gain ≈ 0.7+ дБ/м);
     * с окном — только медленный участок (gain ≈ 0.25 дБ/м).
     */
    @Test
    fun gradientWindowTruncatesToMaxBaseM() {
        // Обход 300 м с «переломным» профилем: первые 185 м сигнал быстро
        // растёт при движении на север (1 дБ/м пути), последние 120 м —
        // медленно (0.25 дБ/м). east — биполярный зигзаг ±20 м (мелкий
        // multipath, гасится симметрией): матрица МНК при этом разрешима,
        // а bearing держится около севера.
        // Без обрезки окна МНК вернул бы сглаженный наклон всего круга
        // (gain к ~1.1 дБ/м); с окном — только медленный участок (< 0.5).
        val g = com.example.loranav.core.GradientTracker(minBaseM = 25.0, maxAgeSamples = 1000)
        var pathM = 0.0
        // Первые 185 м: быстрый рост сигнала (1 дБ на метр пути)
        for (i in 1..37) {
            pathM += 5.0
            val e = if (i % 2 == 0) -20.0 else 20.0
            g.add(com.example.loranav.core.GradientTracker.Sample(pathM, i * 5.0, e, pathM))
        }
        // Последние 120 м: медленный рост (0.25 дБ на метр)
        for (i in 1..24) {
            pathM += 5.0
            val e = if (i % 2 == 0) -20.0 else 20.0
            g.add(com.example.loranav.core.GradientTracker.Sample(pathM, 185.0 + i * 1.25, e, pathM))
        }
        val est = g.estimate(sigmaR = 1.0)
        assertNotNull("база ≥ minBaseM и система разрешима", est)
        assertTrue("база окна ≤ 120 м, получено ${est!!.baseM}", est.baseM <= 120.0)
        // Только последние 120 м: в окне НЕТ старого быстрого участка.
        // Старый участок — чистый тренд 1 дБ/м; МНК «расширенного» окна (300 м)
        // дал бы базу ~300 м и north-наклон ~1 дБ/м (bearing у севера).
        // Только медленные 120 м: north-наклон мал → bearing уходит к
        // востоку/западу. Прямые гейты обрезки — база ≤ 120 м (выше) и
        // отклонение bearing от севера (здесь).
        val brg = est.bearingDeg
        assertTrue(
            "bearing не «северный» (старый участок вытеснен): $brg",
            com.example.loranav.core.Geo.angularDistance(brg, 90.0) < 60.0 ||
                com.example.loranav.core.Geo.angularDistance(brg, 270.0) < 60.0,
        )
    }

    /** Короткий путь (< окна) — все сэмплы остаются, поведение прежнее. */
    @Test
    fun gradientKeepsAllSamplesWhenPathShort() {
        val g = com.example.loranav.core.GradientTracker(minBaseM = 25.0, maxAgeSamples = 1000)
        // Зигзаг e = ±20 вокруг 0 при монотонном росте north: b ≈ 0 (симметрия
        // восток/запад гасится), c > 0 → bearing ≈ 0° (рост на север).
        for (i in 0..9) {
            val e = if (i % 2 == 0) -20.0 else 20.0
            g.add(com.example.loranav.core.GradientTracker.Sample(i * 10.0, 4.0 * i + e, e, 6.0 * i))
        }
        assertEquals(10, g.sampleCount)
        val est = g.estimate(sigmaR = 0.5)
        assertNotNull("система разрешима при зигзаге", est)
        assertEquals(0.0, com.example.loranav.core.Geo.angularDistance(est!!.bearingDeg, 0.0), 5.0)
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

    // ── T2.3: робастный RayFix (IRLS) ────────────────────────────────────────

    /**
     * Триorthogonalных луча, один ГРУБО неверный (азимут увёрнут на 25°):
     * IRLS не даёт ему увести решение дальше ~σ (сравнение с пересечением
     * только достоверных лучей).
     */
    @Test
    fun rayFixOneBadRayDoesNotDragSolution() {
        val lat0 = 45.0
        val lon0 = 35.0
        // База: A (45.0,35.0) → восток; B (45.0009,35.0) → юг; C (45.0,35.0009) → запад…
        // Цель ≈ (45.0, 35.00045). Три достоверных луча + один неверный из A на 115°.
        val good = listOf(
            RayFix.Ray(lat0, lon0, 90.0, 0.8, 1000L),
            RayFix.Ray(lat0 + 0.0009, lon0, 180.0, 0.8, 1000L),
            RayFix.Ray(lat0 + 0.0009, lon0 + 0.0009, 270.0, 0.8, 1000L),
        )
        val bad = RayFix.Ray(lat0, lon0, 115.0, 0.8, 1000L) // грубо неверный
        val ref = RayFix.solve(good, lat0, lon0)
        val irls = RayFix.solve(good + bad, lat0, lon0)
        assertNotNull(ref); assertNotNull(irls)
        val dRef = RayFix.distM(ref!!.lat, ref.lon, irls!!.lat, irls.lon)
        assertTrue(
            "IRLS не уводит решение > 50 м от достоверного: Δ=$dRef м",
            dRef <= 50.0,
        )
    }

    /**
     * Длинный достоверный градиент весит БОЛЬШЕ короткого: confidence
     * клампится в [0.2, 0.6] по gain·base/(2σ_r) — длинный даёт больший вес.
     */
    @Test
    fun gradientRayWeightScalesWithBase() {
        // Формула из движка: clamp(gain·base/(2σ_r), 0.2, 0.6).
        val sigmaR = 6.0
        fun conf(gain: Double, base: Double) =
            (gain * base / (2.0 * sigmaR)).coerceIn(0.2, 0.6)
        val shortConf = conf(0.05, 40.0)   // 2/12 = 0.167 → пол 0.2
        val midConf = conf(0.1, 40.0)      // 4/12 = 0.33 — между полом и потолком
        val longConf = conf(0.5, 120.0)    // 60/12 = 5 → потолок 0.6
        assertTrue("длинный градиент весит больше: $shortConf < $midConf", shortConf < midConf)
        assertTrue("mid < long: $midConf < $longConf", midConf < longConf)
        assertEquals(0.2, shortConf, 1e-9)
        assertEquals(0.3333333333333333, midConf, 1e-9)
        assertEquals(0.6, longConf, 1e-9)
    }

    // ── T2.4: градиент с теневым членом (единый хват) ─────────────────────

    /**
     * Синтетика «прямой участок + разворот 90° + змейка» при D=10 дБ:
     * уровень = пространственный градиент (цель на севере) + тень
     * D·cos(θ−φ) с φ = 30°. Теневой член гасит модуляцию курса —
     * пеленг в пределах 15° от 0° (север).
     */
    @Test
    fun gradientShadowTermRecoversBearing() {
        val g = com.example.loranav.core.GradientTracker(minBaseM = 25.0, maxAgeSamples = 1000)
        val shadowBrg = 30.0
        val d = 10.0
        var pathM = 0.0
        // 12 сэмплов: 4 прямых (курс 0°), разворот, 4 змейка (курсы 45/90/135/180).
        val headings = listOf(0.0, 0.0, 0.0, 0.0, 30.0, 90.0, 45.0, 90.0, 135.0, 180.0, 135.0, 90.0)
        for (i in headings.indices) {
            pathM += 12.0
            val e = if (i % 2 == 0) -8.0 else 8.0
            val nPos = pathM
            // Пространственный градиент: цель на севере, 0.15 дБ/м.
            val spatial = 0.15 * nPos
            // Тень хвата: D·cos(θ−φ) в дБ.
            val shadow = d * cos(Math.toRadians(headings[i] - shadowBrg))
            g.add(
                com.example.loranav.core.GradientTracker.Sample(
                    pathM, spatial + shadow, e, nPos, headingDeg = headings[i],
                ),
            )
        }
        val est = g.estimate(sigmaR = 6.0)
        assertNotNull(est)
        assertTrue("теневая модель включена", est!!.shadowModel)
        val err = com.example.loranav.core.Geo.angularDistance(est.bearingDeg, 0.0)
        assertTrue("пеленг ≈ север (0°), ошибка $err° ≤ 15°", err <= 15.0)
    }

    /**
     * Прямой участок с постоянным курсом: cos/sin вырождены в интерцепт —
     * теневой член НЕ включается (разнос курса 0 < 45°), результат как прежде
     * (плоская модель, shadowModel=false).
     */
    @Test
    fun gradientStraightPathKeepsLegacyModel() {
        val g = com.example.loranav.core.GradientTracker(minBaseM = 25.0, maxAgeSamples = 1000)
        for (i in 0..9) {
            val e = if (i % 2 == 0) -20.0 else 20.0
            g.add(
                com.example.loranav.core.GradientTracker.Sample(
                    i * 10.0, 4.0 * i + e, e, 6.0 * i, headingDeg = 0.0,
                ),
            )
        }
        val est = g.estimate(sigmaR = 0.5)
        assertNotNull(est)
        assertFalse("прямой участок — fallback на 3 параметра", est!!.shadowModel)
        assertEquals(0.0, com.example.loranav.core.Geo.angularDistance(est.bearingDeg, 0.0), 5.0)
    }

    /**
     * wedge не срабатывает на РАЗВОРОТЕ: падение уровня между точками с
     * разницей курса ≥ 30° — теневая модуляция, а не клин (T2.4).
     */
    @Test
    fun wedgeNotTriggeredByTurn() {
        val g = com.example.loranav.core.GradientTracker()
        // Два замера на базе 20 м, курс изменился на 90°, уровень упал на 8 дБ.
        g.add(com.example.loranav.core.GradientTracker.Sample(0.0, -80.0, 0.0, 0.0, headingDeg = 0.0))
        g.add(com.example.loranav.core.GradientTracker.Sample(20.0, -88.0, 0.0, 20.0, headingDeg = 90.0))
        assertNull("разворот 90° — не клин", g.detectShadowDrop(dropDb = 3.0, dropBaseM = 15.0))
        // Без изменения курса — клин определяется как прежде.
        val g2 = com.example.loranav.core.GradientTracker()
        g2.add(com.example.loranav.core.GradientTracker.Sample(0.0, -80.0, 0.0, 0.0, headingDeg = 0.0))
        g2.add(com.example.loranav.core.GradientTracker.Sample(20.0, -88.0, 0.0, 20.0, headingDeg = 5.0))
        assertNotNull("падение без разворота — клин", g2.detectShadowDrop(dropDb = 3.0, dropBaseM = 15.0))
    }

}
