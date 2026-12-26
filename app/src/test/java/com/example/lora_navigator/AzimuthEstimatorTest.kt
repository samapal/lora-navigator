package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Юнит-тесты AzimuthEstimator: круговая медиана и выбор оси с гистерезисом.
 *
 * Чистая математика — тестируется без Android.
 */
class AzimuthEstimatorTest {

    // ── Круговая медиана (circular median) ─────────────────────────────────

    /**
     * CM1: буфер [358, 1, 2] → медиана 1.0.
     *
     * base=358, deltas=[0, circularDelta(358,1)=3, circularDelta(358,2)=4]
     * sorted=[0,3,4] → medDelta=3 → normalize(358+3)=1.0.
     * Линейная сортировка без круговой дельты дала бы 2.0 — баг B3.
     */
    @Test
    fun circularMedianAcrossZeroDegrees() {
        val hold = AzimuthEstimator.AxisHold()
        // emaTauMs=0.0 → smoothAzimuth всегда возвращает rawMedian напрямую.
        AzimuthEstimator.smoothAzimuth(358.0, hold, 0L, 0.0)  // buffer=[358], size<3
        AzimuthEstimator.smoothAzimuth(1.0, hold, 10L, 0.0)   // buffer=[358,1], size<3
        val r3 = AzimuthEstimator.smoothAzimuth(2.0, hold, 20L, 0.0) // buffer=[358,1,2], size=3
        assertEquals("круговая медиана [358,1,2] → 1.0", 1.0, r3, 0.01)
    }

    /**
     * CM2: буфер [10, 350, 355] → медиана 355.0.
     *
     * base=10, deltas=[0, circularDelta(10,350)=-20, circularDelta(10,355)=-15]
     * sorted=[-20,-15,0] → medDelta=-15 → normalize(10-15)=355.0.
     */
    @Test
    fun circularMedianNegativeDeltas() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 0.0)
        AzimuthEstimator.smoothAzimuth(350.0, hold, 10L, 0.0)
        val r3 = AzimuthEstimator.smoothAzimuth(355.0, hold, 20L, 0.0)
        assertEquals("круговая медиана [10,350,355] → 355.0", 355.0, r3, 0.01)
    }

    /**
     * CM3: буфер [1, 359, 358] → медиана 359.0.
     *
     * base=1, deltas=[0, circularDelta(1,359)=-2, circularDelta(1,358)=-3]
     * sorted=[-3,-2,0] → medDelta=-2 → normalize(1-2)=359.0.
     * Проверяет normalize при отрицательном base+medDelta.
     */
    @Test
    fun circularMedianNormalizesNegativeResult() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(1.0, hold, 0L, 0.0)
        AzimuthEstimator.smoothAzimuth(359.0, hold, 10L, 0.0)
        val r3 = AzimuthEstimator.smoothAzimuth(358.0, hold, 20L, 0.0)
        assertEquals("круговая медиана [1,359,358] → 359.0", 359.0, r3, 0.01)
    }

    // ── Выбор оси с гистерезисом (chooseFlatAxisByProjection) ───────────────

    /**
     * B5 immediate switch: ratio=1.4 ≥ STRONG_AXIS_RATIO(1.3) → немедленная
     * смена оси, даже внутри MIN_AXIS_HOLD_MS. prev=true (flat) → false (vertical).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisSwitchesImmediatelyWhenStrongRatio() {
        // projZ=1.4, projY=1.0: ratio = 1.4/1.0 = 1.4 ≥ 1.3
        // candidateFlat = (projY > projZ) = false; prev = true → different → switch.
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.0,
            projZ = 1.4,
            prev = true,
            nowMs = 1000L,
            axisSwitchedAtMs = 0L,
            magnetOk = true,
        )
        assertEquals("ratio ≥ STRONG_AXIS_RATIO → немедленная смена", false, result)
    }

    /**
     * B5 hold-then-switch: ratio=1.2 ≥ PROJECTION_HYSTERESIS(1.15) но < STRONG(1.3).
     * После MIN_AXIS_HOLD_MS(600) элапса → смена разрешена.
     * axisSwitchedAtMs=0, nowMs=700 → 700-0=700 ≥ 600 → switch.
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisSwitchesAfterHoldTimeWithModerateRatio() {
        // projY=1.2, projZ=1.0: ratio = 1.2/1.0 = 1.2
        // candidateFlat = (1.2 > 1.0) = true; prev = true → same → return prev=true
        // Wait: candidateFlat = projY > projZ = true. prev = true. candidateFlat == prev → return prev.
        // We need candidateFlat != prev to test the hold. So prev=false (vertical),
        // projY > projZ → candidateFlat=true != prev=false → enter when-branch.
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.2,
            projZ = 1.0,
            prev = false,
            nowMs = 700L,
            axisSwitchedAtMs = 0L,
            magnetOk = true,
        )
        // ratio=1.2 ≥ PROJECTION_HYSTERESIS(1.15), 700-0=700 ≥ MIN_AXIS_HOLD_MS(600) → switch
        assertEquals("hold elapsed + ratio ≥ hysteresis → switch", true, result)
    }

    /**
     * B5 hold blocks switch: ratio=1.2 ≥ PROJECTION_HYSTERESIS(1.15) но < STRONG(1.3),
     * и hold time hasn't elapsed (nowMs - axisSwitchedAtMs < MIN_AXIS_HOLD_MS).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisHoldBlocksSwitchBeforeMinimumTime() {
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.2,
            projZ = 1.0,
            prev = false,
            nowMs = 300L,
            axisSwitchedAtMs = 0L,
            magnetOk = true,
        )
        // ratio=1.2 ≥ 1.15, but 300-0=300 < 600 → hold
        assertEquals("hold time not elapsed → keep prev", false, result)
    }

    /**
     * B5: ratio < PROJECTION_HYSTERESIS → ось не меняется (дребезг ±5–10%).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisHoldBlocksSwitchBelowHysteresis() {
        // projY=1.1, projZ=1.0: ratio = 1.1 < 1.15
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.1,
            projZ = 1.0,
            prev = false,
            nowMs = 10_000L,
            axisSwitchedAtMs = 0L,
            magnetOk = true,
        )
        assertEquals("ratio < PROJECTION_HYSTERESIS → keep prev", false, result)
    }

    /**
     * B5: магнитометр в деградации (!magnetOk) — порог тот же (1.15),
     * но freeze оси не применяется (C1).
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisSwitchesWithDegradedMagnetometer() {
        // Strong ratio works the same with magnetOk=false.
        // projZ=1.5, projY=1.0: ratio = 1.5/1.0 = 1.5 ≥ STRONG_AXIS_RATIO(1.3)
        // candidateFlat = (projY > projZ) = false; prev = true → different → switch.
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.0,
            projZ = 1.5,
            prev = true,
            nowMs = 100L,
            axisSwitchedAtMs = 0L,
            magnetOk = false,
        )
        assertEquals("strong ratio with !magnetOk → switch", false, result)
    }

    // ── circularDelta (ФИКС 1: круговая медиана) ─────────────────────────

    /**
     * CD1: circularDelta(350, 10) = +20 (короткая дуга через 0°).
     * Линейная разница 10−350 = −340 → некорректна; круговая = +20.
     */
    @Test
    fun circularDeltaAcrossZeroPositive() {
        assertEquals(20.0, AzimuthEstimator.circularDelta(350.0, 10.0), 1e-9)
    }

    /**
     * CD2: circularDelta(10, 350) = −20 (короткая дуга через 0° в обратную).
     */
    @Test
    fun circularDeltaAcrossZeroNegative() {
        assertEquals(-20.0, AzimuthEstimator.circularDelta(10.0, 350.0), 1e-9)
    }

    /**
     * CD3: circularDelta(0, 0) = 0 (идемпотентность).
     */
    @Test
    fun circularDeltaSameValue() {
        assertEquals(0.0, AzimuthEstimator.circularDelta(90.0, 90.0), 1e-9)
    }

    /**
     * CD4: circularDelta(0, 180) → ±180 — на границе, любой знак допустим,
     * но |delta| = 180.
     */
    @Test
    fun circularDeltaHalfCircle() {
        val d = AzimuthEstimator.circularDelta(0.0, 180.0)
        assertEquals(180.0, kotlin.math.abs(d), 1e-9)
    }

    /**
     * CD5: circularDelta(355, 5) = +10 — через 0°.
     */
    @Test
    fun circularDeltaNearZeroCrossing() {
        assertEquals(10.0, AzimuthEstimator.circularDelta(355.0, 5.0), 1e-9)
    }

    // ── ФИКС 1: ось хвата при разрыве потока сенсора ──────────────────────

    /**
     * AH1: AxisHold.reset() сохраняет flatAxis только внутри reset();
     * при разрыве потока (> RESET_GAP_MS) в onRotationMatrix —
     * axisHold.reset() вызывается, но flatAxis возвращается к дефолту (true).
     * Проверяем, что reset() действительно сбрасывает smoothedDeg и rawBuffer.
     */
    @Test
    fun axisHoldResetClearsState() {
        val hold = AzimuthEstimator.AxisHold()
        // Накопим состояние
        AzimuthEstimator.smoothAzimuth(100.0, hold, 1_000L, 300.0)
        AzimuthEstimator.smoothAzimuth(105.0, hold, 1_100L, 300.0)
        hold.flatAxis = false
        hold.azimuthTrusted = false
        hold.axisSwitchedAtMs = 500L

        // Разрыв потока — reset
        hold.reset()

        assertEquals("flatAxis сброшен к дефолту", true, hold.flatAxis)
        assertNull("smoothedDeg сброшен", hold.smoothedDeg)
        assertEquals("rawBuffer очищен", 0, hold.rawBuffer.size)
        assertEquals("axisSwitchedAtMs сброшен", 0L, hold.axisSwitchedAtMs)
        assertTrue("azimuthTrusted восстановлен", hold.azimuthTrusted)
    }

    /**
     * AH2: gripOverride НЕ сбрасывается при reset() — это решение пользователя.
     * (NavigatorService.onRotationMatrix сохраняет gripOverride до и после reset).
     */
    @Test
    fun axisHoldGripOverridePreservedOnReset() {
        val hold = AzimuthEstimator.AxisHold()
        hold.gripOverride = false  // "chest" режим
        hold.reset()
        assertEquals("gripOverride сохранён после reset", false, hold.gripOverride)
    }

    /**
     * AH3: гистерезис 1.15 — дребезг ±14% (ratio=1.14) ось НЕ меняет,
     * даже после истечения MIN_AXIS_HOLD_MS.
     */
    @Suppress("DEPRECATION")
    @Test
    fun axisHoldBlocksSwitchJustBelowHysteresisAfterHoldTime() {
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.14,
            projZ = 1.0,
            prev = false,
            nowMs = 10_000L,
            axisSwitchedAtMs = 0L,
            magnetOk = true,
        )
        assertEquals("ratio=1.14 < 1.15 → ось не меняется", false, result)
    }

    /**
     * AH4: STRONG_AXIS_RATIO = 1.3 — ratio=1.29 НЕ даёт немедленной смены,
     * но разрешает её после MIN_AXIS_HOLD_MS.
     */
    @Suppress("DEPRECATION")
    @Test
    fun strongAxisRatioBoundary() {
        // ratio = 1.29/1.0 = 1.29 < STRONG_AXIS_RATIO(1.3)
        // candidateFlat = true (projY > projZ), prev = false → different
        // ratio < 1.3 → не немедленная смена
        // ratio ≥ 1.15, но hold time elapsed → смена разрешена
        val result = AzimuthEstimator.chooseFlatAxisByProjection(
            projY = 1.29,
            projZ = 1.0,
            prev = false,
            nowMs = 700L,
            axisSwitchedAtMs = 0L,
            magnetOk = true,
        )
        assertEquals("ratio=1.29 после hold → смена", true, result)
    }

    /**
     * AH5 (B6): одиночный скачок >75° НЕ принимается сразу — требуется
     * подтверждение вторым кадром. Первый кадр скачка держит прежнее
     * сглаженное значение и запоминает pendingJump.
     */
    @Test
    fun smoothAzimuthSingleLargeJumpIsHeld() {
        val hold = AzimuthEstimator.AxisHold()
        // Разогрев: стабильные 10°.
        AzimuthEstimator.smoothAzimuth(10.0, hold, 0L, 300.0)
        AzimuthEstimator.smoothAzimuth(10.0, hold, 66L, 300.0)
        // Кадр-кандидат на скачок +100°: медиана ещё не согласована (буфер
        // [10,10,110] → медиана 10), но проверяем именно pending-механику:
        // подаём явный rawMedian-скачок через два подряд одинаковых значения.
        val r1 = AzimuthEstimator.smoothAzimuth(110.0, hold, 132L, 300.0)
        // Буфер [10,110] size<3 → rawMedian=110 → скачок 100° → pending, держим 10.
        assertEquals("одиночный скачок удержан", 10.0, r1, 0.5)
        assertNotNull("pendingJump установлен", hold.pendingJumpDeg)
    }

    /**
     * AH5b (B6): два согласованных кадра скачка в пределах окна подтверждения
     * (≤1000 мс, ≤30° между ними) — поворот принимается.
     */
    @Test
    fun smoothAzimuthTwoAgreeingFramesAcceptJump() {
        val hold = AzimuthEstimator.AxisHold()
        repeat(3) { AzimuthEstimator.smoothAzimuth(10.0, hold, it * 66L, 300.0) }
        // Первый кадр скачка → pending (буфер заполнен, медиана скавёт).
        AzimuthEstimator.smoothAzimuth(110.0, hold, 198L, 300.0)
        // Второй согласованный кадр в окне → accept.
        val r2 = AzimuthEstimator.smoothAzimuth(112.0, hold, 264L, 300.0)
        assertEquals("согласованные кадры приняли поворот", 112.0, r2, 1.0)
        assertNull("pendingJump очищен после приёма", hold.pendingJumpDeg)
    }

    /**
     * AH5c (B6): pendingJump очищается при нормальном (малом) шаге и в reset().
     */
    @Test
    fun smoothAzimuthPendingJumpClearedOnNormalStepAndReset() {
        val hold = AzimuthEstimator.AxisHold()
        repeat(3) { AzimuthEstimator.smoothAzimuth(10.0, hold, it * 66L, 300.0) }
        AzimuthEstimator.smoothAzimuth(110.0, hold, 198L, 300.0)
        assertNotNull("pending установлен", hold.pendingJumpDeg)
        // Малый шаг → pending сброшен, обычное EMA.
        AzimuthEstimator.smoothAzimuth(11.0, hold, 264L, 300.0)
        assertNull("pending сброшен нормальным шагом", hold.pendingJumpDeg)
        // Снова установим и сбросим через reset().
        repeat(3) { AzimuthEstimator.smoothAzimuth(10.0, hold, 1_000L + it * 66L, 300.0) }
        AzimuthEstimator.smoothAzimuth(110.0, hold, 1_198L, 300.0)
        assertNotNull("pending установлен повторно", hold.pendingJumpDeg)
        hold.reset()
        assertNull("pending сброшен в reset()", hold.pendingJumpDeg)
        assertEquals(0L, hold.pendingJumpMs)
    }

    /**
     * AH6: smoothAzimuth — EMA сглаживает малый сдвиг.
     */
    @Test
    fun smoothAzimuthEmaSmoothsSmallChange() {
        val hold = AzimuthEstimator.AxisHold()
        AzimuthEstimator.smoothAzimuth(100.0, hold, 0L, 300.0)
        // Сдвиг 5° < 90° → EMA сглаживает
        val r2 = AzimuthEstimator.smoothAzimuth(105.0, hold, 100L, 300.0)
        // alpha = 1 - exp(-100/300) ≈ 0.283
        // smoothed = 100 + 0.283 * 5 ≈ 101.4
        assertTrue("EMA сглаживает малый сдвиг: $r2", r2 > 100.0 && r2 < 105.0)
    }

    // ── Константы зафиксированы ─────────────────────────────────────────────

    @Test
    fun constantsMatchSpec() {
        assertEquals(1.3, AzimuthEstimator.STRONG_AXIS_RATIO, 1e-9)
        assertEquals(1.15, AzimuthEstimator.PROJECTION_HYSTERESIS, 1e-9)
        assertEquals(600L, AzimuthEstimator.MIN_AXIS_HOLD_MS)
        assertEquals(1_500L, AzimuthEstimator.RESET_GAP_MS)
        // B6: константы подтверждения скачка и порогов решения.
        assertEquals(75.0, AzimuthEstimator.JUMP_CONFIRM_DEG, 1e-9)
        assertEquals(1_000L, AzimuthEstimator.JUMP_CONFIRM_WINDOW_MS)
        assertEquals(30.0, AzimuthEstimator.JUMP_CONFIRM_TOLERANCE_DEG, 1e-9)
        assertEquals(60.0, AzimuthEstimator.TILT_UNTRUSTED_ENTER_DEG, 1e-9)
        assertEquals(50.0, AzimuthEstimator.TILT_UNTRUSTED_EXIT_DEG, 1e-9)
        assertEquals(30.0, AzimuthEstimator.RV_AM_DISAGREE_DEG, 1e-9)
        assertEquals(2_000L, AzimuthEstimator.RV_AM_DISAGREE_MS)
        assertEquals(15.0, AzimuthEstimator.RV_AM_AGREE_DEG, 1e-9)
        assertEquals(3_000L, AzimuthEstimator.RV_AM_AGREE_MS)
    }
}