package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import org.junit.Assert.assertEquals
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