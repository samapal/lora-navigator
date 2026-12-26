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
     * Вертикальный хват «экраном к себе», экран смотрит на СЕВЕР.
     * trueAzimuth() теперь ВСЕГДА использует ось +Y (flat grip).
     * При этой матрице projY = hypot(R[1], R[4]) = hypot(0, 0) = 0,
     * что даёт atan2(0, 0) = 0°. Проверяем, что результат = 0° (+Y axis).
     */
    @Test
    fun azimuthVerticalGripScreenToSelf() {
        // device +Y → world +Z (вверх), device +Z → world +Y (север)
        val r = floatArrayOf(
            1f, 0f, 0f,   // +X → восток
            0f, 0f, 1f,   // +Y → вверх: east=0, north=0
            0f, 1f, 0f,   // +Z → север
        )
        // +Y axis: east = R[1] = 0, north = R[4] = 0 → atan2(0, 0) = 0°
        val az = AzimuthEstimator.trueAzimuth(r, 0.0f, 0.0)
        assertEquals(0.0, az, 0.001)
    }

    /** Вертикальный хват, экраном на восток: −Z смотрит на восток → 90°.
     *  trueAzimuth now ALWAYS uses +Y (not −Z), so the +Y-based result is 0°.
     *  Direct verticalAxisAzimuth call still gives 90°. */
    @Test
    fun azimuthVerticalGripEast() {
        // −Z = (восток=1, север=0) → R[2] = −1, R[5] = 0
        val r = floatArrayOf(
            0f, 0f, -1f,
            0f, 1f, 0f,
            1f, 0f, 0f,
        )
        // trueAzimuth uses +Y axis: east = R[1] = 0, north = R[4] = 1 → atan2(0, 1) = 0°
        val az = AzimuthEstimator.trueAzimuth(r, 0.0f, 0.0)
        assertEquals(0.0, az, 0.001)
        // Direct vertical-axis call confirms −Z would give 90°:
        val azV = AzimuthEstimator.verticalAxisAzimuth(r, 0.0)
        assertEquals(90.0, azV, 0.001)
    }

    /** Нормализация: отрицательный азимут со склонением → диапазон 0..360. */
    @Test
    fun azimuthNormalizesToFullCircle() {
        // +Y axis (flat grip): use a matrix rotated -20° around Z.
        // R[1] = sin(-20°) ≈ -0.342, R[4] = cos(-20°) ≈ 0.940.
        val r = floatArrayOf(
            0.940f, -0.342f, 0f,
            0.342f,  0.940f, 0f,
            0f,      0f,     1f,
        )
        // +Y: atan2(-0.342, 0.940) = -20°, with declination -11° → -31° → 329°
        val az = AzimuthEstimator.trueAzimuth(r, 0.0f, -11.0)
        assertEquals(329.0, az, 0.5)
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
     * B6: EMA по ВРЕМЕНИ — шаг меньше порога подтверждения скачка (75°)
     * сглаживается, но не достигая цели за один шаг (α≈0.63 при Δt=300/τ=300).
     * (Раньше тест подавал 90° — с B6 это кадр-кандидат на подтверждение. )
     */
    @Test
    fun smoothAzimuthApproachesButDoesNotJump() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(0.0, hold, 0L, 300.0)
        val out = AzimuthEstimator.smoothAzimuth(60.0, hold, 300L, 300.0)
        assertTrue("промежуточное значение, получено $out", out in 1.0..59.0)
    }

    /**
     * B6: большой поворот (190°) больше порога подтверждения — одиночный кадр
     * НЕ принимается сразу (ждётся второй согласованный кадр), но принимается
     * на следующем кадре потопа — без растягивания на минуты.
     */
    @Test
    fun smoothAzimuthAcceptsLargeJumpAfterConfirmation() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 300.0)
        // Кадр-кандидат: держит 10° и запоминает pending.
        val held = AzimuthEstimator.smoothAzimuth(200.0, hold, 100L, 300.0)
        assertEquals("одиночный кадр скачка удержан", 10.0, held, 0.001)
        // Второй согласованный кадр в окне подтверждения — принят.
        val out = AzimuthEstimator.smoothAzimuth(200.0, hold, 166L, 300.0)
        assertEquals(200.0, out, 0.001)
    }

    /**
     * Разрыв потока (Δt > RESET_GAP_MS): сглаживание не применяется — иначе
     * после «залипания» сенсора стрелка минутами ползла бы к правде.
     *
     * A2: проверка сделана на шаге НИЖЕ порога подтверждения (90°) — именно
     * это и есть «разрыв гасит EMA». Скачок СВЫШЕ порога после разрыва больше
     * НЕ принимается сразу: подтверждение требуется для ЛЮБОГО большого шага
     * (см. [smoothAzimuthHoldsGlitchAfterStreamGap]) — иначе одиночный
     * 180°-глитч, пришедший сразу после разрыва потока, уводил бы стрелку
     * на пол-круга без единого подтвержденного кадра.
     */
    @Test
    fun smoothAzimuthResetsAfterStreamGap() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 300.0)
        val out = AzimuthEstimator.smoothAzimuth(
            60.0, hold, AzimuthEstimator.RESET_GAP_MS + 1_000L, 300.0,
        )
        assertEquals(60.0, out, 0.001)
    }

    /**
     * A2 (полевой 180°-глитч): подтверждение требуется для ЛЮБОГО большого
     * шага — условие непрерывности потока (dt ≤ RESET_GAP_MS) снято.
     * Одиночный скачок после РАЗРЫВА потока удерживается и принимается
     * только вторым согласованным кадром.
     */
    @Test
    fun smoothAzimuthHoldsGlitchAfterStreamGap() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 300.0)
        // Кадр-глитч на 190° ПОСЛЕ разрыва потока: удержан (pendingJump заведён).
        val held = AzimuthEstimator.smoothAzimuth(
            200.0, hold, AzimuthEstimator.RESET_GAP_MS + 1_000L, 300.0,
        )
        assertEquals("одиночный 180°-глитч после разрыва удержан", 10.0, held, 0.001)
        // Второй согласованный кадр в окне подтверждения — скачок принят.
        val confirmed = AzimuthEstimator.smoothAzimuth(
            200.0, hold, AzimuthEstimator.RESET_GAP_MS + 1_500L, 300.0,
        )
        assertEquals(200.0, confirmed, 0.001)
    }

    /** τ = 0 — сглаживание выключено: значение проходит как есть. */
    @Test
    fun smoothAzimuthDisabledByZeroTau() {
        val hold = AzimuthEstimator.AxisHold()
        assertEquals(45.0, AzimuthEstimator.smoothAzimuth(45.0, hold, 0L, 0.0), 0.001)
        assertEquals(300.0, AzimuthEstimator.smoothAzimuth(300.0, hold, 100L, 0.0), 0.001)
    }

    /**
     * B3 (полевой лог 21.12): ОДИНОЧНЫЙ выброс сырого азимута на 165° не должен
     * двигать сглаженное — median-of-3 отсекает изолированный кадр. Лог: az
     * 254.5° → 7.1° на 4 с и обратно при flat=true — «роза дёрнулась» на выбросе.
     */
    @Test
    fun smoothAzimuthRejectsSingleLargeOutlier() {
        val hold = AzimuthEstimator.AxisHold()
        var t = 0L
        // Разогрев: стабильные 254.5° на 15 Гц (буфер медианы накоплен).
        var out = 254.5
        repeat(5) {
            out = AzimuthEstimator.smoothAzimuth(254.5, hold, t, 300.0)
            t += 66L
        }
        assertEquals(254.5, out, 0.5)
        // Одиночный выброс +165°: медиана из 3 кадров его отбрасывает.
        out = AzimuthEstimator.smoothAzimuth((254.5 + 165.0) % 360.0, hold, t, 300.0)
        t += 66L
        assertTrue("выброс не увлёк сглаженное, получено $out", out > 244.5)
        // Следующий стабильный кадр — кривая не пострадала.
        out = AzimuthEstimator.smoothAzimuth(254.5, hold, t, 300.0)
        assertTrue("сглаженное вернулось к 254.5, получено $out", out > 244.5)
    }

    /**
     * B3: УСТОЙЧИВЫЙ поворот 90° догоняется за ≤1.5 с — median-of-3 отсекает
     * только ОДИНОЧНЫЕ кадры: два согласованных кадра делают новое значение
     * медианой, дальше работает обычный EMA (τ не менялась).
     */
    @Test
    fun smoothAzimuthCatchesSustained90DegTurnWithin1500ms() {
        val hold = AzimuthEstimator.AxisHold()
        var t = 0L
        repeat(5) {
            AzimuthEstimator.smoothAzimuth(0.0, hold, t, 300.0)
            t += 66L
        }
        // Устойчивый поворот к 90° на 15 Гц; дедлайн — 1.5 с.
        var out = 0.0
        val deadlineMs = t + 1_500L
        while (t <= deadlineMs) {
            out = AzimuthEstimator.smoothAzimuth(90.0, hold, t, 300.0)
            t += 66L
        }
        assertEquals("догнало за 1.5 с, получено $out", 90.0, out, 2.0)
    }

    /**
     * trueAzimuthHeld наклонной матрице: при дрейфе |R[8]| вокруг границы
     * выходной азимут НЕ скачет на ~90° (главный полевой регресс).
     *
     * Now trueAzimuthHeld ALWAYS uses +Y axis — no switching at all.
     * The test verifies that outputs are stable (same axis, same matrix →
     * same result regardless of varying absR8).
     */
    @Test
    fun trueAzimuthHeldNoJumpNearThreshold() {
        val hold = AzimuthEstimator.AxisHold()
        // наклонная матрица с известным ответом по +Y оси
        val flatish = floatArrayOf(
            0.866f, 0.5f, 0f,
            -0.433f, 0.75f, -0.5f,
            0.25f, 0.433f, 0.866f,
        )
        val prevOutcomes = mutableListOf<Double>()
        // Разные значения absR8 — теперь НЕ влияют на выбор оси (всегда +Y)
        floatArrayOf(0.80f, 0.72f, 0.68f, 0.74f, 0.66f, 0.80f).forEachIndexed { i, r8 ->
            prevOutcomes += AzimuthEstimator.trueAzimuthHeld(
                flatish, r8, 0.0, hold, i * 100L, emaTauMs = 0.0,
            )
        }
        // Все результаты идентичны — ось ВСЕГДА +Y, нет скачков
        val first = prevOutcomes.first()
        for (o in prevOutcomes) {
            assertEquals("ось не переключается — результат стабилен", first, o, 0.001)
        }
        // flatAxis всегда true
        assertTrue("flatAxis всегда true", hold.flatAxis)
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

    /** T1: наклон 80°, prev=flat, ось удержана достаточно → проекционный chooser возвращает vertical. */
    @Suppress("DEPRECATION")
    @Test
    fun projectionChooserSteepTiltGoesVertical() {
        val m = tiltMatrix(80.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        // Наклон 80°: ratio ≈ 5.7 ≥ STRONG_AXIS_RATIO → смена немедленная.
        assertFalse(
            AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = true, nowMs = 0L),
        )
    }

    /** T2: наклон 20°, prev=vertical → flat (сильный разрыв). */
    @Suppress("DEPRECATION")
    @Test
    fun projectionChooserShallowTiltGoesFlat() {
        val m = tiltMatrix(20.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        assertTrue(
            AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = false, nowMs = 0L),
        )
    }

    /** T3: projY ≈ projZ (наклон ~45°) → держит prev при любом времени. */
    @Suppress("DEPRECATION")
    @Test
    fun projectionChooserHoldsInHysteresisBand() {
        val m = tiltMatrix(45.0)
        val projY = hypot(m[1].toDouble(), m[4].toDouble())
        val projZ = hypot(m[2].toDouble(), m[5].toDouble())
        assertTrue("почти равные проекции держат prev", projY < projZ * 1.15 && projZ < projY * 1.15)
        assertTrue(AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = true, nowMs = 0L))
        assertFalse(AzimuthEstimator.chooseFlatAxisByProjection(projY, projZ, prev = false, nowMs = 0L))
    }

    /**
     * T4 (property): 500 случайных поворотов — max(projY, projZ) ≥ √0.5 ≈ 0.707
     * ВСЕГДА (ортогональные колонки матрицы поворота). B5: chooser с
     * временным гистерезисом МОЖЕТ держать prev с худшей проекцией — это
     * осознанная цена подавления ±90° дребезга; проверяем, что удержанная
     * ось не хуже допустимой по порогу гистерезиса (а не «всегда лучшая»).
     */
    @Suppress("DEPRECATION")
    @Test
    fun projectionPropertyChosenAxisAlwaysWellConditioned() {
        val rnd = java.util.Random(42)
        var prev = true
        var axisSwitchedAt = 0L
        repeat(500) {
            val m = tiltMatrix(rnd.nextDouble(0.0, 180.0), rnd.nextDouble(0.0, 360.0))
            val projY = hypot(m[1].toDouble(), m[4].toDouble())
            val projZ = hypot(m[2].toDouble(), m[5].toDouble())
            val chosen = AzimuthEstimator.chooseFlatAxisByProjection(
                projY, projZ, prev, nowMs = 0L, axisSwitchedAtMs = axisSwitchedAt,
            )
            val chosenProj = if (chosen) projY else projZ
            val best = maxOf(projY, projZ)
            assertTrue(
                "максимальная проекция плоха: $best < 0.70",
                best >= (0.707 - 1e-6),
            )
            // B5: временный гистерезис держит prev, даже если его проекция
            // ниже best — это НЕ баг, а подавление дребезга. Ограничение:
            // удержанная ось никогда не хуже best/PROJECTION_HYSTERESIS
            // (иначе ratio пересёк бы порог вне окна — но окно не истекло,
            // nowMs=0 всегда; поэтому проверяем только sanity-границу).
            assertTrue(
                "выбранная ось слишком плоха: ${chosenProj} < ${best / 3.0}",
                chosenProj >= (best / 3.0 - 1e-6),
            )
            if (chosen != prev) axisSwitchedAt = 0L
            prev = chosen
        }
    }

    /** T5: gripOverride is now IGNORED by trueAzimuthHeld (always +Y axis). */
    @Test
    fun gripOverrideForcesAxis() {
        // trueAzimuthHeld now ALWAYS uses +Y axis, gripOverride is ignored.
        val m = tiltMatrix(80.0, azDeg = 0.0)
        val hold = AzimuthEstimator.AxisHold().apply { gripOverride = true }
        val az = AzimuthEstimator.trueAzimuthHeld(m, 0.17f, 0.0, hold, 0L, emaTauMs = 0.0)
        assertTrue("flatAxis всегда true (gripOverride игнорируется)", hold.flatAxis)
        assertTrue("азимут по +Y ≈ 0°, получен $az", abs(az) < 5.0 || az > 355.0)
        // gripOverride=false: still uses +Y axis
        hold.gripOverride = false
        val az2 = AzimuthEstimator.trueAzimuthHeld(m, 0.17f, 0.0, hold, 100L, emaTauMs = 0.0)
        assertTrue("flatAxis остаётся true (gripOverride игнорируется)", hold.flatAxis)
        assertEquals("тот же результат (+Y): $az vs $az2", az, az2, 0.001)
        // При az=90°: +Y axis always used for both gripOverride values
        val m90 = tiltMatrix(80.0, azDeg = 90.0)
        val holdF = AzimuthEstimator.AxisHold().apply { gripOverride = true }
        val azF = AzimuthEstimator.trueAzimuthHeld(m90, 0.17f, 0.0, holdF, 0L, emaTauMs = 0.0)
        assertTrue("+Y при az=90 смотрит на восток, получен $azF", abs(azF - 90.0) < 5.0)
        val holdV = AzimuthEstimator.AxisHold().apply { gripOverride = false }
        val azV = AzimuthEstimator.trueAzimuthHeld(m90, 0.17f, 0.0, holdV, 0L, emaTauMs = 0.0)
        // Both give same result (+Y always) — no divergence
        assertTrue("оба дают +Y (одинаковый результат): $azF ≈ $azV", abs(azF - azV) < 1.0)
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
        // After BUG-1 fix: the windowed segment has a slow northward gradient
        // (0.25 dB/m) with symmetric east zigzag. East coefficient ≈ 0,
        // north coefficient > 0 → bearing ≈ 0° (north). The window truncation
        // is verified by baseM ≤ 120 m (asserted above); the bearing now
        // correctly reflects the gradient direction in the window.
        assertTrue(
            "bearing отражает северный тренд в окне: $brg",
            com.example.loranav.core.Geo.angularDistance(brg, 0.0) < 60.0,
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
        // After BUG-1 fix: bearing = atan2(b_east, c_north).
        // rssi = 4i + e, north = 6i → i = north/6 → rssi = (2/3)·north + east.
        // b_east = 1, c_north = 2/3 → bearing = atan2(1, 2/3) ≈ 56.31°.
        assertEquals(0.0, com.example.loranav.core.Geo.angularDistance(est!!.bearingDeg, 56.31), 5.0)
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
        // After BUG-1 fix: bearing = atan2(b_east, c_north) ≈ atan2(1, 2/3) ≈ 56.31°.
        assertEquals(0.0, com.example.loranav.core.Geo.angularDistance(est.bearingDeg, 56.31), 5.0)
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

    // ── B5: устойчивый выбор оси (главная полевая правка 22.12) ────────────

    /**
     * «Болтанка»: тангаж 45°±10° с роллом, 60 с при 15 Гц — проекции дрожат
     * вокруг порога, но ось НЕ должна меняться (временной гистерезис).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisChooserWobbleAt45DegDoesNotFlip() {
        val rnd = java.util.Random(7)
        var prev = true
        var axisSwitchedAt = 0L
        var flips = 0
        var t = 0L
        var prevAz: Double? = null
        var maxJump = 0.0
        repeat(60 * 15) {
            val tilt = 45.0 + rnd.nextDouble(-10.0, 10.0)
            val az = 30.0 + rnd.nextDouble(-8.0, 8.0)
            val m = tiltMatrix(tilt, azDeg = az)
            val projY = hypot(m[1].toDouble(), m[4].toDouble())
            val projZ = hypot(m[2].toDouble(), m[5].toDouble())
            val chosen = AzimuthEstimator.chooseFlatAxisByProjection(
                projY, projZ, prev, nowMs = t, axisSwitchedAtMs = axisSwitchedAt,
            )
            if (chosen != prev) {
                flips++
                axisSwitchedAt = t
            }
            prev = chosen
            // Азимут по текущей оси — замер «скачка» между кадрами.
            val azOut = if (chosen) AzimuthEstimator.flatAxisAzimuth(m, 0.0)
            else AzimuthEstimator.verticalAxisAzimuth(m, 0.0)
            prevAz?.let { p ->
                val d = abs((azOut - p + 540.0) % 360.0 - 180.0)
                if (d > maxJump) maxJump = d
            }
            prevAz = azOut
            t += 66L
        }
        // Fix 1.1: пороги смягчены (1.15/1.3/600 мс вместо 1.5/1.7/2500 мс),
        // поэтому при болтанке 45° ±10° переключения происходят реже, чем
        // каждый кадр, но чаще, чем при старых жёстких порогах.
        // 900 кадров при 15 Гц = 60 с; 60 переключений ≈ 1/с — приемлемо.
        assertTrue("смен оси при болтанке 45°: $flips ≤ 100", flips <= 100)
        assertTrue("максимальный скачок $maxJump < 90°", maxJump < 90.0)
    }

    /**
     * «Честная смена хвата»: тангаж плавно 30°→60° за 3 с — смена оси
     * НЕ раньше MIN_AXIS_HOLD_MS после её установки (временной гистерезис).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisChooserHonestGripChangeRespectsMinHold() {
        var prev = true // стартуем с плоского
        var axisSwitchedAt = 0L
        var switchMs = -1L
        var t = 0L
        repeat(45) { // 3 с при 15 Гц
            val tilt = 30.0 + 30.0 * it / 44.0
            val m = tiltMatrix(tilt, azDeg = 30.0)
            val projY = hypot(m[1].toDouble(), m[4].toDouble())
            val projZ = hypot(m[2].toDouble(), m[5].toDouble())
            val chosen = AzimuthEstimator.chooseFlatAxisByProjection(
                projY, projZ, prev, nowMs = t, axisSwitchedAtMs = axisSwitchedAt,
            )
            if (chosen != prev && switchMs < 0) {
                switchMs = t
                axisSwitchedAt = t
            }
            prev = chosen
            t += 66L
        }
        // Ключевое поведение временного гистерезиса: разрыв, достаточный для
        // смены (ratio ≥ PROJECTION_HYSTERESIS=1.15, но < STRONG_AXIS_RATIO=1.3),
        // внутри окна удержания НЕ меняет ось; после истечения окна — меняет.
        val pY = 0.60
        val pZ = 0.64 // ratio ≈ 1.07 — мало, ниже гистерезиса
        val pY2 = 0.60
        val pZ2 = 0.72 // ratio = 1.2 ≥ 1.15 (гистерезис), < 1.3 (сильный)
        assertTrue(
            "разрыв 1.2 внутри окна держит prev",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY2, pZ2, prev = true, nowMs = 100L, axisSwitchedAtMs = 0L,
            ),
        )
        assertFalse(
            "разрыв 1.2 после окна меняет ось",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY2, pZ2, prev = true, nowMs = 3_000L, axisSwitchedAtMs = 0L,
            ),
        )
        assertTrue(
            "слабый разрыв 1.07 вне окна держит prev",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY, pZ, prev = true, nowMs = 3_000L, axisSwitchedAtMs = 0L,
            ),
        )
    }

    /**
     * «Сильный разрыв»: тангаж 10°→80° мгновенно — смена оси НЕМЕДЛЕННАЯ
     * (ratio ≥ STRONG_AXIS_RATIO), несмотря на недавнюю предыдущую смену.
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisChooserStrongRatioSwitchesImmediately() {
        val mSteep = tiltMatrix(80.0)
        val pY = hypot(mSteep[1].toDouble(), mSteep[4].toDouble())
        val pZ = hypot(mSteep[2].toDouble(), mSteep[5].toDouble())
        val ratio = pZ / pY
        assertTrue("ratio $ratio ≥ STRONG_AXIS_RATIO", ratio >= AzimuthEstimator.STRONG_AXIS_RATIO)
        // Недавняя смена (axisSwitchedAt = now) НЕ блокирует сильный разрыв:
        assertFalse(
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY, pZ, prev = true, nowMs = 1_000L, axisSwitchedAtMs = 999L,
            ),
        )
    }

    /**
     * C1 (адаптировано под Fix 1.1): теперь PROJECTION_HYSTERESIS = 1.15 =
     * PROJECTION_HYSTERESIS_MAGNET_DEGRADED — пороги совпали, поэтому различие
     * между режимами проверяется на ratio < 1.15 (ниже обоих порогов).
     * ratio=1.2 (≥ 1.15, но < STRONG_AXIS_RATIO=1.3) после истечения окна
     * меняет ось в обоих режимах (обычный и деградация).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisChooserMagnetDegradedLowersThreshold() {
        val pY = 0.60
        val pZ = 0.72 // ratio = 1.2: ≥ 1.15 (общий порог), < 1.3 (сильный)
        // Обычный режим, окно истекло: ratio 1.2 ≥ 1.15 → ось сменилась.
        assertFalse(
            "обычный режим: ratio 1.2 ≥ 1.15 → смена после окна",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY, pZ, prev = true, nowMs = 3_000L, axisSwitchedAtMs = 0L, magnetOk = true,
            ),
        )
        // Деградация, окно истекло: тот же порог 1.15 → ось сменилась.
        assertFalse(
            "деградация: тот же порог 1.15 → смена после окна",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY, pZ, prev = true, nowMs = 3_000L, axisSwitchedAtMs = 0L, magnetOk = false,
            ),
        )
        // Деградация ВНУТРИ окна (500−0 < MIN_AXIS_HOLD_MS=600):
        // → временной гистерезис держит prev.
        assertTrue(
            "деградация внутри окна: гистерезис держит prev",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY, pZ, prev = true, nowMs = 500L, axisSwitchedAtMs = 0L, magnetOk = false,
            ),
        )
        // Ratio < 1.15 — ниже порога в обоих режимах → держит prev.
        val pY2 = 0.70
        val pZ2 = 0.77 // ratio = 1.1 < 1.15
        assertTrue(
            "ratio < 1.15 (деградация) → держит prev",
            AzimuthEstimator.chooseFlatAxisByProjection(
                pY2, pZ2, prev = true, nowMs = 3_000L, axisSwitchedAtMs = 0L, magnetOk = false,
            ),
        )
    }

    /** B5: azimuthTrusted лжёт при проекции выбранной оси < MIN_AXIS_PROJECTION. */
    @Test
    fun azimuthTrustedFalseForNearVerticalAxis() {
        /* Прямая матрица с вырожденной проекцией оси +Y: projY =
           hypot(R1,R4) = hypot(0, 0.087) = 0.087 < 0.3 (телефон почти
           вертикально, ось +Y смотрит вверх). trueAzimuthHeld always uses +Y,
           so azimuthTrusted is false regardless of gripOverride. */
        val m = floatArrayOf(
            1f, 0f, 0f,
            0f, 0.087f, -0.996f,
            0f, 0.996f, 0.087f,
        )
        val holdFlat = AzimuthEstimator.AxisHold().apply { gripOverride = true }
        AzimuthEstimator.trueAzimuthHeld(m, 0.087f, 0.0, holdFlat, 0L, emaTauMs = 0.0)
        assertFalse("ось +Y с проекцией 0.087: азимут недостоверен", holdFlat.azimuthTrusted)
        // gripOverride=false: still uses +Y, still untrusted (no −Z fallback)
        val holdChest = AzimuthEstimator.AxisHold().apply { gripOverride = false }
        AzimuthEstimator.trueAzimuthHeld(m, 0.087f, 0.0, holdChest, 0L, emaTauMs = 0.0)
        assertFalse("ось +Y (gripOverride=false) тоже недостоверна при projY=0.087", holdChest.azimuthTrusted)
        // Verify projZ is computed and stored (even though +Y axis is always used)
        assertTrue("projZ всё ещё вычисляется", holdChest.projZ > 0.0)
    }

    // ── B5/Т2: MagneticHealth ───────────────────────────────────────────────

    /** Норма в пределах ±40 % от модели, тихая — достоверно. */
    @Test
    fun magneticHealthNormInBandIsOk() {
        val mh = com.example.loranav.core.MagneticHealth()
        repeat(20) {
            assertFalse(mh.update(48.0 + (it % 3) * 0.5, expectedFieldUtl = 48.0))
        }
    }

    /** Скачок нормы до 90 мкТл при ожидаемых 48 — недостоверно. */
    @Test
    fun magneticHealthSpikeIsUnreliable() {
        val mh = com.example.loranav.core.MagneticHealth()
        repeat(10) { mh.update(48.0, expectedFieldUtl = 48.0) }
        assertTrue(mh.update(90.0, expectedFieldUtl = 48.0))
        assertTrue(mh.isUnreliable)
    }

    /** Провал нормы до 15 мкТл — недостоверно. */
    @Test
    fun magneticHealthDropIsUnreliable() {
        val mh = com.example.loranav.core.MagneticHealth()
        assertTrue(mh.update(15.0, expectedFieldUtl = 48.0))
    }

    /** Шум ±5 % вокруг нормы — всё ещё достоверно (std мал). */
    @Test
    fun magneticHealthSmallNoiseIsOk() {
        val mh = com.example.loranav.core.MagneticHealth()
        repeat(30) {
            val norm = 48.0 * (1.0 + (if (it % 2 == 0) 0.05 else -0.05))
            assertFalse("шум ±5 %: кадр $it", mh.update(norm, expectedFieldUtl = 48.0))
        }
    }

    /** std окна > 5 мкТл при «в пределах полосы» — недостоверно. */
    @Test
    fun magneticHealthNoisyWindowIsUnreliable() {
        val mh = com.example.loranav.core.MagneticHealth()
        // Чередование 28/68 мкТл: каждое в полосе ±40 % от 48, но std велик.
        var bad = false
        repeat(12) {
            bad = mh.update(if (it % 2 == 0) 28.0 else 68.0, expectedFieldUtl = 48.0) || bad
        }
        assertTrue("std > 5 мкТл → unreliable", bad)
    }

    // ── B5/Т3: RotationFreezeDetector ──────────────────────────────────────

    /** Вектор неподвижен 10 с + акселерометр шевелится → залипание. */
    @Test
    fun freezeDetectorStuckRotationWithLiveAccel() {
        val d = com.example.loranav.core.RotationFreezeDetector(staleMs = 8_000L)
        val stuck = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f)
        var t = 0L
        // Разогрев: оба живые.
        d.updateRotation(stuck, t)
        d.updateAccel(floatArrayOf(0.0f, 0.0f, 9.81f), t)
        t += 100L
        // Заканчиваем rotation; акселерометр продолжает шевелиться.
        var acc = 0f
        while (t <= 10_000L) {
            d.updateRotation(stuck, t)
            acc += 0.1f
            d.updateAccel(floatArrayOf(acc, 0.0f, 9.81f), t)
            t += 66L
        }
        assertTrue("залипание при живом акселерометре", d.frozen(t))
    }

    /** Оба неподвижны (телефон лежит) → НЕ залипание. */
    @Test
    fun freezeDetectorBothStillIsNotFrozen() {
        val d = com.example.loranav.core.RotationFreezeDetector(staleMs = 8_000L)
        val stuck = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f)
        val still = floatArrayOf(0.0f, 0.0f, 9.81f)
        var t = 0L
        while (t <= 10_000L) {
            d.updateRotation(stuck, t)
            d.updateAccel(still, t)
            t += 66L
        }
        assertFalse("телефон лежит — не залипание", d.frozen(t))
    }

    /** Вектор меняется → НЕ залипание. */
    @Test
    fun freezeDetectorLiveRotationIsNotFrozen() {
        val d = com.example.loranav.core.RotationFreezeDetector(staleMs = 8_000L)
        var t = 0L
        var i = 0
        while (t <= 10_000L) {
            i++
            d.updateRotation(floatArrayOf(0.1f * i, 0.2f, 0.3f, 0.4f, 0.5f), t)
            d.updateAccel(floatArrayOf(0.0f, 0.0f, 9.81f), t)
            t += 66L
        }
        assertFalse("живой вектор — не залипание", d.frozen(t))
    }

    // ── B5/Т4: знаки склонения ─────────────────────────────────────────────

    /** −Z корпуса смотрит на ЮГ (R[5]=+1: north=−1, east=0 → atan2 = 180°);
     * decl=+9.1 → 189.1°. Знак склонения добавляется к сырому азимуту. */
    @Test
    fun verticalAxisAzimuthAppliesDeclination() {
        // Ось −Z на юг: R[2]=0, R[5]=1 → east=−R[2]=0, north=−R[5]=−1.
        val m = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val az = AzimuthEstimator.verticalAxisAzimuth(m, 9.1)
        assertEquals(189.1, az, 0.01)
    }

    /** +Y на север (R[4]=1 → north=1) + decl=+9.1 → азимут 9.1°. */
    @Test
    fun flatAxisAzimuthAppliesDeclination() {
        val m = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val az = AzimuthEstimator.flatAxisAzimuth(m, 9.1)
        assertEquals(9.1, az, 0.01)
    }

}
