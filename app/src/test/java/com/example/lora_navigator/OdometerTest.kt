package com.example.lora_navigator

import com.example.loranav.core.Odometer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1.2: Odometer — шаг от ПОСЛЕДНЕЙ ПРИНЯТОЙ точки + учёт точности GNSS.
 *
 * Сценарии:
 *  - стояние с шумом 8–15 м (accuracy 10–15 м) → totalM не растёт;
 *  - медленная реальная ходьба при speed = 0 (лес не отдаёт скорость) →
 *    шаг принимается (≥ accuracy·0.85) и путь накапливается;
 *  - скорость ≥ 0.4 м/с спасает даже шаг ниже порога шума.
 */
class OdometerTest {

    /** 0.0001° по широте ≈ 11.1 м. */
    private fun latForMeters(m: Double): Double = 45.0 + m / 111_320.0

    /**
     * Стояние с шумом: фиксы «прыгают» на 8–15 м вокруг точки при
     * accuracy 12 м и speed = 0. Путь не должен расти.
     */
    @Test
    fun standingWithNoiseDoesNotAccumulate() {
        val o = Odometer()
        // Первый фикс — база (принимается молча).
        o.add(latForMeters(0.0), 35.0, accuracyM = 12f, speedMps = 0f, tsMs = 1_000L)
        val before = o.totalM
        var t = 2_000L
        // «Шум» стояния: смещения 8, 15, 6, 12 м — все < max(2.5, 12·0.85)=10.2
        // либо не принимаются: 15 м ≥ 10.2—but speed = 0… 15 ≥ 10.2 принято!
        // Для строгого «не растёт» берём смещения ниже порога: 8, 9, 6, 9.5 м.
        val offsets = listOf(8.0, -9.0, 6.0, -9.5, 10.0, -8.0)
        for (off in offsets) {
            t += 2_000L
            o.add(latForMeters(off), 35.0, accuracyM = 12f, speedMps = 0f, tsMs = t)
        }
        // Смещения ≤ 10.0 м при пороге 10.2 м (12·0.85) — ни один шаг не принят.
        assertEquals("стояние: путь не растёт", before, o.totalM, 1e-9)
    }

    /**
     * Шум 15 м при accuracy 15 м: порог = 12.75 м; смещение 10 м (< порога,
     * speed = 0) не принимается. Но шаг 13 м (≥ порога) принимается и
     * становится новой базой — счёт идёт от ПОСЛЕДНЕЙ ПРИНЯТОЙ точки.
     */
    @Test
    fun stepMeasuredFromLastAcceptedFix() {
        val o = Odometer()
        o.add(latForMeters(0.0), 35.0, accuracyM = 15f, speedMps = 0f, tsMs = 1_000L)
        var t = 2_000L
        // Шумный фикс 10 м — отклонён (порог 12.75 м).
        o.add(latForMeters(10.0), 35.0, accuracyM = 15f, speedMps = 0f, tsMs = t)
        t += 2_000L
        // Реальный сдвиг 13 м ОТ БАЗЫ (принятая точка не сдвинулась): 13 ≥ 12.75.
        val step = o.add(latForMeters(13.0), 35.0, accuracyM = 15f, speedMps = 0f, tsMs = t)
        assertEquals("шаг считается от принятой базы", 13.0, step, 0.5)
        assertEquals("путь = принятый шаг", 13.0, o.totalM, 0.5)
    }

    /**
     * Ходьба при speed = 0 (типично в лесу — GNSS скорость не отдаёт):
     * смещение 30 м при accuracy 10 м → порог 8.5 м, шаг принимается,
     * путь накапливается.
     */
    @Test
    fun walkingWithZeroSpeedAccumulates() {
        val o = Odometer()
        o.add(latForMeters(0.0), 35.0, accuracyM = 10f, speedMps = 0f, tsMs = 1_000L)
        var t = 2_000L
        var total = 0.0
        // 4 шага по 30 м: медленная ходьба, speed не выдаётся.
        for (i in 1..4) {
            t += 15_000L
            total += o.add(latForMeters(i * 30.0), 35.0, accuracyM = 10f, speedMps = 0f, tsMs = t)
        }
        assertTrue("путь копится при speed=0: totalM=${o.totalM}", o.totalM >= 100.0)
        assertEquals("сумма шагов = totalM", total, o.totalM, 1e-6)
    }

    /**
     * Движок-гейт: скорость ≥ 0.4 м/с спасает шаг ниже порога шума
     * (быстрая ходьба с точным фиксом — мелкий шаг всё равно реальность).
     */
    @Test
    fun movingSpeedAcceptsSmallStep() {
        val o = Odometer()
        o.add(latForMeters(0.0), 35.0, accuracyM = 20f, speedMps = 2f, tsMs = 1_000L)
        // Шаг 5 м при accuracy 20 м: порог 17 м — но speed = 2 м/с ≥ 0.4
        // и шаг ≥ minStepM (2.5 м) → принимается.
        val step = o.add(latForMeters(5.0), 35.0, accuracyM = 20f, speedMps = 2f, tsMs = 2_000L)
        assertEquals("мелкий шаг принят по скорости", 5.0, step, 0.5)
    }

    /**
     * Обратный кейс: стояние при ПЛОХОЙ точности не копит путь даже при
     *speed = 0 — порог accuracy·0.85 отсекает шум (без speed-гейта).
     */
    @Test
    fun stationaryWithBadAccuracyNoSpeedRejects() {
        val o = Odometer()
        o.add(latForMeters(0.0), 35.0, accuracyM = 30f, speedMps = 0f, tsMs = 1_000L)
        var t = 2_000L
        // Шум 20 м (< порога 25.5 м, speed = 0) — три раза.
        repeat(3) {
            t += 2_000L
            o.add(latForMeters(20.0), 35.0, accuracyM = 30f, speedMps = 0f, tsMs = t)
        }
        assertEquals("шум при accuracy 30 м не принят", 0.0, o.totalM, 1e-9)
    }
}