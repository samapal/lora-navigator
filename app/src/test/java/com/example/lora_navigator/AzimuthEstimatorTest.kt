package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import org.junit.Assert.assertEquals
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
     * AH5: smoothAzimuth с emaTauMs > 0 — slew-limit отклоняет скачок >90°.
     */
    @Test
    fun smoothAzimuthSlewLimitRejectsLargeJump() {
        val hold = AzimuthEstimator.AxisHold()
        // Первый кадр: 0°
        AzimuthEstimator.smoothAzimuth(0.0, hold, 0L, 300.0)
        // Второй кадр через 1 с: 95° — скачок >90°
        // При dtMs=1000, emaTauMs=300: alpha ≈ 0.96
        // circularDelta(0, 95) = 95 > MAX_JUMP_DEG(90) → принимаем сразу
        val r2 = AzimuthEstimator.smoothAzimuth(95.0, hold, 1_000L, 300.0)
        // Скачок >90° принимается без сглаживания — результат близок к 95
        assertEquals("скачок >90° принят", 95.0, r2, 0.01)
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
        assertEquals(90.0, AzimuthEstimator.MAX_JUMP_DEG, 1e-9)
        assertEquals(1_500L, AzimuthEstimator.RESET_GAP_MS)
    }
}