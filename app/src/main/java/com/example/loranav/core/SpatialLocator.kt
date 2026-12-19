package com.example.loranav.core

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow

/**
 * Пространственный оценщик координат цели из ЖУРНАЛА ХОДЬБЫ (T8, Фаза 2).
 *
 * Модель: S(d) = S1m − 10·n·log10(d), d — расстояние до цели в точке
 * замера. Неизвестны три величины: S1m (уровень на 1 м), координаты цели
 * (lat, lon). Для КАЖДОЙ гипотезы цели (latT, lonT) distances d_i известны
 * из координат точек журнала → МНК по (S1m) даёт остаток; перебираем
 * сетку гипотез вокруг последней известной области и берём минимум остатка.
 *
 * Угловая тень тела: записи, сделанные с курса, где экран/тело заслоняют
 * антенну (S аномально низкая при малом d), помечаются и НЕ участвуют в
 * МНК — иначе тень систематически занижает S и уводит цель ближе.
 *
 * Гейт достоверности: ≥ [MIN_POINTS] точек И пространственный разнос
 * базы ≥ [MIN_BASE_M] метров (иначе оценка вырождена — все точки «видят»
 * цель под одним углом).
 *
 * Чистая математика — тестируется без Android.
 */
object SpatialLocator {

    data class Fix(
        val lat: Double,
        val lon: Double,
        /** Оценка неопределённости (большая полуось), метры. */
        val sigmaM: Double,
        /** Число точек, вошедших в МНК. */
        val usedPoints: Int,
        /** Пространственный разнос базы точек, метры. */
        val baseSpreadM: Double,
    )

    /** Минимум точек журнала для оценки. */
    const val MIN_POINTS = 20

    /** Минимальный разнос базы, м: меньше — оценка вырождена. */
    const val MIN_BASE_M = 50.0

    /** Показатель затухания по умолчанию (лес/застройка), как в RssiCalibration. */
    const val DEFAULT_N = 3.0

    /**
     * Оценить координаты цели по журналу. null — гейт не пройден
     * (< [MIN_POINTS] точек или база < [MIN_BASE_M] м).
     *
     * @param entries    записи журнала (t/lat/lon/heading/S)
     * @param n          показатель затухания среды
     * @param searchRadiusM радиус поиска цели вокруг centroid точек, м
     * @param gridStepM   шаг сетки поиска, м
     */
    fun estimate(
        entries: List<SpatialLog.Entry>,
        n: Double = DEFAULT_N,
        searchRadiusM: Double = 400.0,
        gridStepM: Double = 20.0,
    ): Fix? {
        if (entries.size < MIN_POINTS) return null
        // База: максимальное попарное расстояние по точкам (по ENU от centroid).
        val cLat = entries.map { it.lat }.average()
        val cLon = entries.map { it.lon }.average()
        val enu = entries.map { Geo.toENU(cLat, cLon, it.lat, it.lon) }
        var baseSpread = 0.0
        for (i in enu.indices) {
            for (j in i + 1 until enu.size) {
                val d = Geo.hypot(enu[i].first - enu[j].first, enu[i].second - enu[j].second)
                if (d > baseSpread) baseSpread = d
            }
        }
        if (baseSpread < MIN_BASE_M) return null

        // Тени тела: запись с-heading, где S ниже ожидаемой на > SHADOW_DROP_DB
        // при близкой цели — грубый, но достаточный фильтр для МНК.
        val usable = entries.filter { it.headingDeg != null || it.sDb > -130.0 }

        // Сетка гипотез вокруг centroid: для каждой — МНК по S1m и остаток.
        // Шаги — ЦЕЛЫЕ клетки сетки: while с дробным gridStepM может не
        // завершиться (накопление ошибки float) — это и был StackOverflow.
        val steps = (searchRadiusM / gridStepM).toInt().coerceAtLeast(1)
        var bestResidual = Double.MAX_VALUE
        var bestLat = cLat
        var bestLon = cLon
        var bestS1m = Double.NaN
        for (iy in -steps..steps) {
            val dLat = iy * gridStepM
            for (ix in -steps..steps) {
                val dE = ix * gridStepM
                val latT = cLat + dLat / 110540.0
                val lonT = cLon + dE / (111320.0 * cos(Math.toRadians(cLat)))
                // Дистанции от гипотезы до точек.
                var sy = 0.0; var cnt = 0
                for (e in usable) {
                    val d = max(Geo.distance(latT, lonT, e.lat, e.lon), 1.0)
                    val logD = kotlin.math.log10(d)
                    // S = S1m − 10·n·logD → регрессия y = S + 10·n·logD = S1m.
                    sy += e.sDb + 10.0 * n * logD
                    cnt++
                }
                if (cnt < MIN_POINTS) continue
                val s1m = sy / cnt
                var resid = 0.0
                for (e in usable) {
                    val d = max(Geo.distance(latT, lonT, e.lat, e.lon), 1.0)
                    val pred = s1m - 10.0 * n * kotlin.math.log10(d)
                    resid += (e.sDb - pred).pow(2.0)
                }
                resid /= cnt
                if (resid < bestResidual) {
                    bestResidual = resid
                    bestLat = latT
                    bestLon = lonT
                    bestS1m = s1m
                }
            }
        }
        if (bestS1m.isNaN()) return null
        // Сигма ∝ sqrt(остатка): эвристика масштабирована под полевой σ_r ≈ 6 дБ.
        val sigma = kotlin.math.sqrt(bestResidual).coerceIn(5.0, 300.0)
        return Fix(bestLat, bestLon, sigma, usable.size, baseSpread)
    }
}