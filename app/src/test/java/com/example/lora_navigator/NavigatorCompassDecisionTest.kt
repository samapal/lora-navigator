package com.example.lora_navigator

import com.example.loranav.core.AzimuthEstimator
import com.example.loranav.core.AzimuthEstimator.NO_TIMER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Юнит-тесты чистых decision-хелперов AzimuthEstimator (B6):
 *  - updateSourceLatch: гистерезис входа/выхода accel+mag;
 *  - tiltGateHysteresis: гистерезис 60/50°;
 *  - tiltFromGravity: NaN-защита при вырожденной норме;
 *  - gravityEmaStep: засев первого кадра, dt≤0, NaN-вход;
 *  - accelMagAzimuth: нормализация в 0..360.
 *
 * Все функции чистые (примитивы onOut), тестируются без Android / Robolectric.
 */
class NavigatorCompassDecisionTest {

    // ── updateSourceLatch: вход в accel+mag ─────────────────────────────────

    /**
     * SL1: delta > 30° но дольше 2 с ещё не прошло → latch не включён,
     * таймер disagrees заведён (= nowMs первого кадра расхождения).
     */
    @Test
    fun sourceLatchDoesNotEnterBeforeDisagreeWindow() {
        val now = 10_000L
        // Первый кадр расхождения (delta=45° > RV_AM_DISAGREE_DEG=30°):
        val d1 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = false,
            rvDisagreeSinceMs = NO_TIMER,
            rvAgreeSinceMs = NO_TIMER,
            deltaDeg = 45.0,
            nowMs = now,
        )
        assertFalse("первый кадр расхождения — latch не включён", d1.useAccelMag)
        assertEquals("таймер расхождения заведён", now, d1.rvDisagreeSinceMs)
        assertEquals(NO_TIMER, d1.rvAgreeSinceMs)
        assertFalse("изменения нет", d1.changed)

        // Второй кадр через 1500 мс (< RV_AM_DISAGREE_MS=2000):
        val d2 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = false,
            rvDisagreeSinceMs = d1.rvDisagreeSinceMs,
            rvAgreeSinceMs = NO_TIMER,
            deltaDeg = 45.0,
            nowMs = now + 1_500,
        )
        assertFalse("1.5 с < 2 с → latch не включён", d2.useAccelMag)
        assertEquals("таймер сохранён", d1.rvDisagreeSinceMs, d2.rvDisagreeSinceMs)
        assertFalse("изменения нет", d2.changed)
    }

    /**
     * SL2: delta > 30° дольше RV_AM_DISAGREE_MS (2000 мс) → latch включён.
     */
    @Test
    fun sourceLatchEntersAfterDisagreeWindow() {
        val t0 = 10_000L
        val d1 = AzimuthEstimator.updateSourceLatch(false, NO_TIMER, NO_TIMER, 45.0, t0)
        // Кадр через 2001 мс (> RV_AM_DISAGREE_MS):
        val d2 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = false,
            rvDisagreeSinceMs = d1.rvDisagreeSinceMs,
            rvAgreeSinceMs = NO_TIMER,
            deltaDeg = 45.0,
            nowMs = t0 + 2_001,
        )
        assertTrue("2.001 с > 2 с → latch включён", d2.useAccelMag)
        assertEquals(NO_TIMER, d2.rvDisagreeSinceMs)
        assertEquals(NO_TIMER, d2.rvAgreeSinceMs)
        assertTrue("изменение зафиксировано", d2.changed)
    }

    /**
     * SL3: delta < 30° сбрасывает таймер расхождения — latch не включается,
     * даже если до этого расхождение длилось почти 2 с.
     */
    @Test
    fun sourceLatchResetsDisagreeTimerWhenDeltaDrops() {
        val t0 = 10_000L
        val d1 = AzimuthEstimator.updateSourceLatch(false, NO_TIMER, NO_TIMER, 45.0, t0)
        // delta упала до 20° < RV_AM_DISAGREE_DEG:
        val d2 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = false,
            rvDisagreeSinceMs = d1.rvDisagreeSinceMs,
            rvAgreeSinceMs = NO_TIMER,
            deltaDeg = 20.0,
            nowMs = t0 + 1_000,
        )
        assertFalse("delta < порога → latch не включён", d2.useAccelMag)
        assertEquals("таймер расхождения сброшен", NO_TIMER, d2.rvDisagreeSinceMs)
    }

    // ── updateSourceLatch: выход из accel+mag ────────────────────────────────

    /**
     * SL4: latch активен, delta < 15°, но окно RV_AM_AGREE_MS (3000 мс) ещё
     * не прошло → latch удерживается, таймер согласия заведён.
     */
    @Test
    fun sourceLatchDoesNotExitBeforeAgreeWindow() {
        val t0 = 10_000L
        val d1 = AzimuthEstimator.updateSourceLatch(true, NO_TIMER, NO_TIMER, 5.0, t0)
        // Через 2000 мс < RV_AM_AGREE_MS=3000:
        val d2 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = true,
            rvDisagreeSinceMs = NO_TIMER,
            rvAgreeSinceMs = d1.rvAgreeSinceMs,
            deltaDeg = 5.0,
            nowMs = t0 + 2_000,
        )
        assertTrue("2 с < 3 с → latch удержан", d2.useAccelMag)
        assertEquals("таймер согласия сохранён", d1.rvAgreeSinceMs, d2.rvAgreeSinceMs)
        assertFalse("изменения нет", d2.changed)
    }

    /**
     * SL5: delta < 15° дольше RV_AM_AGREE_MS → latch снят, возвращаемся к RV.
     */
    @Test
    fun sourceLatchExitsAfterAgreeWindow() {
        val t0 = 10_000L
        val d1 = AzimuthEstimator.updateSourceLatch(true, NO_TIMER, NO_TIMER, 5.0, t0)
        // Через 3001 мс > RV_AM_AGREE_MS=3000:
        val d2 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = true,
            rvDisagreeSinceMs = NO_TIMER,
            rvAgreeSinceMs = d1.rvAgreeSinceMs,
            deltaDeg = 5.0,
            nowMs = t0 + 3_001,
        )
        assertFalse("3.001 с > 3 с → latch снят", d2.useAccelMag)
        assertEquals(NO_TIMER, d2.rvDisagreeSinceMs)
        assertEquals(NO_TIMER, d2.rvAgreeSinceMs)
        assertTrue("изменение зафиксировано", d2.changed)
    }

    /**
     * SL6: при активном latch delta > 30° сбрасывает таймер согласия —
     * latch не снимается, даже если до этого согласие длилось почти 3 с.
     */
    @Test
    fun sourceLatchResetsAgreeTimerWhenDeltaRises() {
        val t0 = 10_000L
        val d1 = AzimuthEstimator.updateSourceLatch(true, NO_TIMER, NO_TIMER, 5.0, t0)
        // delta снова большая (40° > 30°) — таймер согласия сброшен:
        val d2 = AzimuthEstimator.updateSourceLatch(
            useAccelMag = true,
            rvDisagreeSinceMs = NO_TIMER,
            rvAgreeSinceMs = d1.rvAgreeSinceMs,
            deltaDeg = 40.0,
            nowMs = t0 + 2_000,
        )
        assertTrue("delta > порога → latch удержан", d2.useAccelMag)
        assertEquals("таймер согласия сброшен", NO_TIMER, d2.rvAgreeSinceMs)
        assertFalse("изменения нет", d2.changed)
    }

    /**
     * SL7: NO_TIMER-sentinel = -1, а не 0: первый кадр при nowMs=0 не теряется.
     */
    @Test
    fun sourceLatchFirstFrameAtTimeZeroIsTracked() {
        // nowMs=0, NO_TIMER=-1 → since=nowMs=0, не теряется.
        val d1 = AzimuthEstimator.updateSourceLatch(false, NO_TIMER, NO_TIMER, 45.0, 0L)
        assertEquals("таймер заведён даже при nowMs=0", 0L, d1.rvDisagreeSinceMs)
        // Через 2001 мс (nowMs=2001 > 2000) → latch включён:
        val d2 = AzimuthEstimator.updateSourceLatch(false, d1.rvDisagreeSinceMs, NO_TIMER, 45.0, 2_001L)
        assertTrue("latch включён при nowMs=0 старте", d2.useAccelMag)
    }

    // ── tiltGateHysteresis: гистерезис 60/50° ────────────────────────────────

    /** TG1: наклон растёт, превысил ENTER_DEG=60° → tiltUntrusted=true. */
    @Test
    fun tiltGateEntersAboveEnterThreshold() {
        val result = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = false, tiltDeg = 61.0)
        assertTrue("tilt=61° > 60° → tiltUntrusted=true", result)
    }

    /** TG2: наклон в переходной зоне (50–60°) — состояние НЕ меняется. */
    @Test
    fun tiltGateHysteresisZonePreservesState() {
        // Не доверенный, наклон в зоне (55°): не выходим (< 50° — нет), остаёмся.
        val stayUntrusted = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = true, tiltDeg = 55.0)
        assertTrue("tiltUntrusted=true, tilt=55° → не меняем", stayUntrusted)

        // Доверенный, наклон в зоне (55°): не входим (> 60° — нет), остаёмся.
        val stayTrusted = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = false, tiltDeg = 55.0)
        assertFalse("tiltUntrusted=false, tilt=55° → не меняем", stayTrusted)
    }

    /** TG3: наклон опускается ниже EXIT_DEG=50° → tiltUntrusted=false. */
    @Test
    fun tiltGateExitsBelowExitThreshold() {
        val result = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = true, tiltDeg = 49.0)
        assertFalse("tilt=49° < 50° → tiltUntrusted=false", result)
    }

    /** TG4: NaN (вырожденная норма акселерометра) — состояние НЕ меняется. */
    @Test
    fun tiltGateIgnoresNaN() {
        val stayUntrusted = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = true, tiltDeg = Double.NaN)
        assertTrue("NaN при tiltUntrusted=true → не меняем", stayUntrusted)

        val stayTrusted = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = false, tiltDeg = Double.NaN)
        assertFalse("NaN при tiltUntrusted=false → не меняем", stayTrusted)
    }

    /** TG5: наклон на точной границе ENTER_DEG=60° — не строгое «>», не входим. */
    @Test
    fun tiltGateAtEnterThresholdBoundary() {
        // tilt=60.0 (== TILT_UNTRUSTED_ENTER_DEG) → условие «> 60» ложно → остаёмся.
        val result = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = false, tiltDeg = 60.0)
        assertFalse("tilt=60.0 (== порога) → не входим", result)
    }

    /** TG6: наклон на точной границе EXIT_DEG=50° — не строгое «<», не выходим. */
    @Test
    fun tiltGateAtExitThresholdBoundary() {
        // tilt=50.0 (== TILT_UNTRUSTED_EXIT_DEG) → условие «< 50» ложно → остаёмся.
        val result = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted = true, tiltDeg = 50.0)
        assertTrue("tilt=50.0 (== порога) → не выходим", result)
    }

    // ── tiltFromGravity: NaN-защита ──────────────────────────────────────────

    /** TF1: нулевая норма гравитации → NaN (не публикуем tilt, гистерезис молчит). */
    @Test
    fun tiltFromGravityReturnsNaNOnZeroNorm() {
        val tilt = AzimuthEstimator.tiltFromGravity(gravityNormEma = 0.0, gravityZEma = 0.0)
        assertTrue("нулевая норма → NaN", tilt.isNaN())
    }

    /** TF2: норма ниже GRAVITY_NORM_MIN=1e-3 → NaN. */
    @Test
    fun tiltFromGravityReturnsNaNOnTinyNorm() {
        val tilt = AzimuthEstimator.tiltFromGravity(
            gravityNormEma = AzimuthEstimator.GRAVITY_NORM_MIN * 0.5,
            gravityZEma = 0.0,
        )
        assertTrue("норма < GRAVITY_NORM_MIN → NaN", tilt.isNaN())
    }

    /** TF3: нормированный вектор → корректный угол (горизонтальный телефон, gz=0). */
    @Test
    fun tiltFromGravityHorizontalPhone() {
        // Телефон горизонтально: g=(0,0,9.81), gz=9.81, norm=9.81.
        // cosTilt = |9.81|/9.81 = 1.0 → acos(1.0) = 0° → tilt = 0°.
        val tilt = AzimuthEstimator.tiltFromGravity(gravityNormEma = 9.81, gravityZEma = 9.81)
        assertEquals("горизонтальный телефон → tilt=0°", 0.0, tilt, 0.01)
    }

    /** TF4: вертикальный телефон (gz=0) → 90°. */
    @Test
    fun tiltFromGravityVerticalPhone() {
        // Телефон вертикально: gz ≈ 0, norm ≈ 9.81 (ось X или Y ловит g).
        val tilt = AzimuthEstimator.tiltFromGravity(gravityNormEma = 9.81, gravityZEma = 0.0)
        assertEquals("вертикальный телефон → tilt=90°", 90.0, tilt, 0.01)
    }

    // ── gravityEmaStep: засев, dt≤0, NaN-защита ──────────────────────────────

    /** GE1: первый кадр (normEma0=0) → EMA = сырому значению. */
    @Test
    fun gravityEmaSeedsFirstFrame() {
        val (newNorm, newZ) = AzimuthEstimator.gravityEmaStep(
            normEma0 = 0.0,
            zeEma0 = 0.0,
            normNow = 9.81,
            zeNow = 9.0,
            dtMs = 16L,
        )
        assertEquals("EMA засевает norm", 9.81, newNorm, 1e-9)
        assertEquals("EMA засевает gz", 9.0, newZ, 1e-9)
    }

    /** GE2: dt=0 (первый кадр акселерометра) — EMA засевается без деления. */
    @Test
    fun gravityEmaSeedsEvenWithDtZero() {
        val (newNorm, newZ) = AzimuthEstimator.gravityEmaStep(
            normEma0 = 0.0,
            zeEma0 = 0.0,
            normNow = 9.81,
            zeNow = 9.0,
            dtMs = 0L,
        )
        assertEquals("dt=0 → первый кадр засевает", 9.81, newNorm, 1e-9)
        assertEquals("dt=0 → gz засевает", 9.0, newZ, 1e-9)
    }

    /** GE3: dt<0 (откат часов) — EMA не обновляется. */
    @Test
    fun gravityEmaIgnoresNegativeDt() {
        val (newNorm, newZ) = AzimuthEstimator.gravityEmaStep(
            normEma0 = 9.81,
            zeEma0 = 9.0,
            normNow = 10.0,
            zeNow = 8.0,
            dtMs = -1L,
        )
        assertEquals("dt<0 → norm без изменений", 9.81, newNorm, 1e-9)
        assertEquals("dt<0 → gz без изменений", 9.0, newZ, 1e-9)
    }

    /** GE4: NaN в сырых значениях → EMA возвращается без изменений. */
    @Test
    fun gravityEmaIgnoresNaNInput() {
        val (newNorm, newZ) = AzimuthEstimator.gravityEmaStep(
            normEma0 = 9.81,
            zeEma0 = 9.0,
            normNow = Double.NaN,
            zeNow = Double.NaN,
            dtMs = 16L,
        )
        assertEquals("NaN normNow → EMA без изменений", 9.81, newNorm, 1e-9)
        assertEquals("NaN zeNow → EMA без изменений", 9.0, newZ, 1e-9)
    }

    /** GE5: стабильная норма → EMA сходится к Constant (alpha→1 при долгом dt). */
    @Test
    fun gravityEmaConvergesWithLongDt() {
        // При dt >> τ alpha → 1, EMA → сырому значению.
        val (newNorm, _) = AzimuthEstimator.gravityEmaStep(
            normEma0 = 5.0,
            zeEma0 = 4.0,
            normNow = 10.0,
            zeNow = 8.0,
            dtMs = AzimuthEstimator.GRAVITY_EMA_TAU_MS.toLong() * 10,
        )
        assertEquals("dt >> τ → EMA ≈ сырому", 10.0, newNorm, 0.01)
    }

    // ── accelMagAzimuth: нормализация ─────────────────────────────────────────

    /** AM1: az=0 (север), склонение=0 → 0°. */
    @Test
    fun accelMagAzimuthNorth() {
        val orientation = floatArrayOf(0.0f, 0.1f, 0.2f)
        val az = AzimuthEstimator.accelMagAzimuth(orientation, declinationDeg = 0.0)
        assertEquals("север → 0°", 0.0, az, 0.01)
    }

    /** AM2: az=π/2 (восток), склонение=0 → 90°. */
    @Test
    fun accelMagAzimuthEast() {
        val orientation = floatArrayOf((Math.PI / 2).toFloat(), 0f, 0f)
        val az = AzimuthEstimator.accelMagAzimuth(orientation, declinationDeg = 0.0)
        assertEquals("восток → 90°", 90.0, az, 0.01)
    }

    /** AM3: az=-π/2 (запад), склонение=0 → 270° (нормализация). */
    @Test
    fun accelMagAzimuthWestNormalizes() {
        val orientation = floatArrayOf((-Math.PI / 2).toFloat(), 0f, 0f)
        val az = AzimuthEstimator.accelMagAzimuth(orientation, declinationDeg = 0.0)
        assertEquals("запад → 270°", 270.0, az, 0.01)
    }

    /** AM4: az + declination нормализуется в 0..360 при переполнении. */
    @Test
    fun accelMagAzimuthNormalizesOverflow() {
        // az=350° + decl=15° = 365° → нормализуется в 5°.
        val azRad = Math.toRadians(350.0)
        val orientation = floatArrayOf(azRad.toFloat(), 0f, 0f)
        val az = AzimuthEstimator.accelMagAzimuth(orientation, declinationDeg = 15.0)
        assertEquals("350° + 15° склонения → 5° (нормализация)", 5.0, az, 0.01)
    }
}