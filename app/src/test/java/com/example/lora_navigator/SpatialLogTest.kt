package com.example.lora_navigator

import com.example.loranav.core.SpatialLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3.1: SpatialLog v2 — децимация с сохранением углов, качество, prune
 * при вставке.
 *
 * Проверяются ровно два полевых сценария, ради которых ключ децимации
 * получил сектор курса:
 *  - стояние с поворотами на месте (информация для теневого члена);
 *  - ходьба с постоянным курсом (обычный градиентный набор).
 */
class SpatialLogTest {

    private val lat0 = 45.0
    private val lon0 = 35.0

    private fun entry(
        i: Int,
        headingDeg: Double?,
        accM: Float = 5f,
        omega: Double = 0.0,
        snrDb: Double? = 8.0,
        lat: Double = lat0,
        lon: Double = lon0,
        tMs: Long = 1_000_000L + i * 12_000L,
        sDb: Double = -95.0,
    ) = SpatialLog.Entry(
        tMs = tMs,
        lat = lat,
        lon = lon,
        headingDeg = headingDeg,
        sDb = sDb,
        accuracyM = accM,
        omegaDegPerSec = omega,
        snrDb = snrDb,
    )

    /** 25 пакетов стоя с 8 разными курсами → все 8 секторов курса сохранены.
     *  (Проверяем именно СЕКТОРА: 25 курсов с шагом 45° попадают в 8 корзин,
     *  а не в 8 уникальных значений — это и есть цель децимации v2.) */
    @Test
    fun standingWithTurningKeepsAllHeadingBins() {
        val log = SpatialLog()
        repeat(25) { i ->
            log.add(entry(i, headingDeg = i * 45.0))
        }
        val bins = log.snapshot().map { it.headingBin45 }.toSet()
        assertEquals("все 8 секторов курса выжили", 8, bins.size)
        assertTrue("объём ограничен 3 на ключ: ${log.size}", log.size <= 8 * SpatialLog.MAX_PER_KEY)
    }

    /** 25 пакетов с одним курсом → не более MAX_PER_KEY записей. */
    @Test
    fun standingWithSameHeadingDecimatesToCap() {
        val log = SpatialLog()
        repeat(25) { i -> log.add(entry(i, headingDeg = 10.0)) }
        assertEquals(SpatialLog.MAX_PER_KEY, log.size)
    }

    /** При равном «худшем» наборе новая (лучшая по качеству) запись вытесняет худшую. */
    @Test
    fun betterQualityReplacesWorse() {
        val log = SpatialLog()
        // Три идеальных замера заполняют ключ.
        repeat(3) { i -> log.add(entry(i, headingDeg = 10.0, accM = 1f, snrDb = 10.0)) }
        // Четвёртый — заведомо хуже (acc 30 м, SNR −15): не проходит.
        log.add(entry(100, headingDeg = 10.0, accM = 30f, snrDb = -15.0))
        assertEquals(3, log.size)
        assertTrue("мусорный сэмпл отброшен", log.snapshot().none { it.accuracyM > 20f })
    }

    /** Лучший сэмпл на ключе выживает: худший вытесняется, а не «слепой» FIFO. */
    @Test
    fun bestSampleSurvivesDecimation() {
        val log = SpatialLog()
        log.add(entry(0, headingDeg = 10.0, accM = 30f, snrDb = -15.0))
        repeat(3) { i -> log.add(entry(i, headingDeg = 10.0, accM = 2f, snrDb = 10.0)) }
        val kept = log.snapshot()
        assertEquals(SpatialLog.MAX_PER_KEY, kept.size)
        assertTrue("хорошие замеры остались", kept.all { it.accuracyM < 20f })
    }

    /** Prune по возрасту при вставке: записи старше 30 мин удалены. */
    @Test
    fun prunesOldEntriesOnInsert() {
        val log = SpatialLog()
        val t0 = 1_000_000L
        // 5 записей в первые секунды часа.
        repeat(5) { i ->
            log.add(entry(i, headingDeg = i * 45.0, tMs = t0 + i * 12_000L))
        }
        assertEquals(5, log.size)
        // новая запись через час — все прежние старше 30 мин.
        log.add(entry(99, headingDeg = 0.0, tMs = t0 + 3_600_000L))
        assertEquals(1, log.size)
        assertEquals(t0 + 3_600_000L, log.snapshot().first().tMs)
    }

    /** Prune по дистанции: ушедшие на 600 м записи удалены (порог 500 м). */
    @Test
    fun prunesFarAwayEntriesOnInsert() {
        val log = SpatialLog()
        repeat(5) { i -> log.add(entry(i, headingDeg = i * 45.0)) }
        assertEquals(5, log.size)
        // ~667 м на север: вне порога.
        val farLat = lat0 + 667.0 / 110540.0
        log.add(entry(99, headingDeg = 0.0, lat = farLat))
        assertEquals(1, log.size)
        assertEquals(farLat, log.snapshot().first().lat, 1e-9)
    }

    /** Prune не трогает записи внутри порога (ходьба по парку 200 м). */
    @Test
    fun pruneKeepsNearbyWalk() {
        val log = SpatialLog()
        // Круг радиусом 200 м: все попарные дистанции ≤ 400 м < 500 м.
        repeat(30) { i ->
            val ang = 2.0 * Math.PI * i / 30
            val e = 200.0 * kotlin.math.cos(ang)
            val n = 200.0 * kotlin.math.sin(ang)
            log.add(
                entry(
                    i,
                    headingDeg = i * 12.0,
                    lat = lat0 + n / 110540.0,
                    lon = lon0 + e / (111320.0 * kotlin.math.cos(Math.toRadians(lat0))),
                ),
            )
        }
        assertTrue("все точки ходьбы сохранены: ${log.size}", log.size >= 25)
    }

    /** decimate=false — прежнее «наивное» кольцо (обратная совместимость). */
    @Test
    fun noDecimateBehavesLikeRing() {
        val log = SpatialLog(maxPoints = 10, decimate = false)
        repeat(25) { i -> log.add(entry(i, headingDeg = 10.0)) }
        assertEquals(10, log.size)
        // Хронология сохраняется: prune по возрасту выключен, старейшая — 15-я.
        assertEquals(1_000_000L + 15 * 12_000L, log.snapshot().first().tMs)
    }

    /** Ограничение общего объёма действует и при выключенной децимации. */
    @Test
    fun capacityIsEnforcedWithoutDecimation() {
        val log = SpatialLog(maxPoints = 4, decimate = false)
        repeat(10) { i -> log.add(entry(i, headingDeg = i * 45.0)) }
        assertEquals(4, log.size)
    }

    /** Сектор курса: границы 45° и запись без курса. */
    @Test
    fun headingBinBoundaries() {
        assertEquals(0, entry(0, headingDeg = 0.0).headingBin45)
        assertEquals(0, entry(0, headingDeg = 44.9).headingBin45)
        assertEquals(1, entry(0, headingDeg = 45.0).headingBin45)
        assertEquals(7, entry(0, headingDeg = 359.0).headingBin45)
        // Отрицательные курс нормируется.
        assertEquals(1, entry(0, headingDeg = -315.0).headingBin45)
        assertEquals(SpatialLog.UNKNOWN_HEADING_BIN, entry(0, headingDeg = null).headingBin45)
    }

    /** Хронология snapshot сохраняется, даже если запись вставлена «в прошлое». */
    @Test
    fun snapshotIsChronological() {
        val log = SpatialLog()
        log.add(entry(0, headingDeg = 0.0))
        log.add(entry(1, headingDeg = 90.0))
        log.add(entry(2, headingDeg = 180.0))
        // Вставка «старой» записи не должна ломать порядок на выходе.
        log.add(entry(0, headingDeg = 270.0, tMs = 500_000L))
        val ts = log.snapshot().map { it.tMs }
        assertEquals(listOf(500_000L, 1_000_000L, 1_012_000L, 1_024_000L), ts)
    }

    /** σ_i растёт с точностью GNSS, ω и плохим SNR (качество реально считается). */
    @Test
    fun sigmaGrowsWithNoise() {
        val base = entry(0, headingDeg = 0.0, accM = 3f, omega = 0.0, snrDb = 10.0).sigmaEstimate(6.0)
        val noisyAcc = entry(0, headingDeg = 0.0, accM = 30f, omega = 0.0, snrDb = 10.0).sigmaEstimate(6.0)
        val noisyOmega = entry(0, headingDeg = 0.0, accM = 3f, omega = 40.0, snrDb = 10.0).sigmaEstimate(6.0)
        val noisySnr = entry(0, headingDeg = 0.0, accM = 3f, omega = 0.0, snrDb = -15.0).sigmaEstimate(6.0)
        assertTrue(noisyAcc > base)
        assertTrue(noisyOmega > base)
        assertTrue(noisySnr > base)
        assertEquals(1.0, entry(0, headingDeg = 0.0).sigmaEstimate(0.0), 1e-9)
    }
}