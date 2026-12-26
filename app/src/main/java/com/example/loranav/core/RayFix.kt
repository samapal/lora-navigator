package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Оценка координат цели пересечением лучей сканов 360° («приблизительные
 * координаты по одному сигналу» без GPS маяка).
 *
 * Каждый завершённый скан — луч из точки замера (азимут, confidence, время).
 * Итог — взвешенный МНК 2×2: нормаль к лучу с азимутом θ (от севера) —
 * (cosθ, −sinθ); вес w = confidence. Решаем Σ w·n·nᵀ · p = Σ w·n·(n·pᵢ)
 * в локальной ENU-системе и переводим обратно в lat/lon.
 *
 * Вырожденный случай: лучи с близкими азимутами (разнос базы < MIN_BASE_DEG)
 * дают det ≈ 0 — оценка неустойчива, [solution] возвращает null и UI должен
 * подсказать «отойдите вбок и повторите скан».
 *
 * Чистая математика — тестируется без Android.
 */
object RayFix {

    /** Один скан как луч. */
    data class Ray(
        val lat: Double,
        val lon: Double,
        /** Истинный азимут на цель, градусы (0 = север). */
        val bearingDeg: Double,
        /** Уверенность 0..1 — вес луча. */
        val confidence: Double,
        val timeSec: Long,
    )

    data class Solution(
        val lat: Double,
        val lon: Double,
        /** Эллипс неопределённости: большая и малая полуоси, метры. */
        val sigmaMajorM: Double,
        val sigmaMinorM: Double,
        /** Минимальный угловой разнос базы между лучами, градусы. */
        val baseSpreadDeg: Double,
    )

    /** Разнос базы, при котором лучи ещё считают считаем независимыми. */
    const val MIN_BASE_DEG = 20.0

    /** T2.3: число IRLS-итераций робастного пересечения (2–3 по плану). */
    const val IRLS_ITERS = 3

    /**
     * Взвешенное МНК-пересечение лучей + IRLS (T2.3). null, если лучей < 2,
     * разнос базы < [MIN_BASE_DEG] или матрица вырождена.
     */
    fun solve(rays: List<Ray>, originLat: Double, originLon: Double): Solution? {
        if (rays.size < 2) return null

        // Проверка углового разноса базы
        var minSpread = 360.0
        for (i in rays.indices) {
            for (j in i + 1 until rays.size) {
                val spread = Geo.angularDistance(rays[i].bearingDeg, rays[j].bearingDeg)
                if (spread < minSpread) minSpread = spread
            }
        }
        if (minSpread < MIN_BASE_DEG) return null

        // Σ w·n·nᵀ · p = Σ w·n·(n·pᵢ), p — в ENU от origin.
        /* T2.3 IRLS: 3 итерации; невязка луча = расстояние от линии луча до
           решения; при невязке > 3·σ_ray вес луча ×0.5 и пересчёт — один
           грубо неверный луч (multipath-отражение) не уводит решение. */
        val nArr = DoubleArray(rays.size)
        val nyArr = DoubleArray(rays.size)
        val peArr = DoubleArray(rays.size)
        val pnArr = DoubleArray(rays.size)
        val wArr = DoubleArray(rays.size)
        for (i in rays.indices) {
            val th = Math.toRadians(rays[i].bearingDeg)
            nArr[i] = cos(th)          // восток компоненты нормали
            nyArr[i] = -sin(th)        // север
            val (pe, pn) = Geo.toENU(originLat, originLon, rays[i].lat, rays[i].lon)
            peArr[i] = pe; pnArr[i] = pn
            wArr[i] = rays[i].confidence.coerceIn(0.05, 1.0)
        }
        // σ луча в метрах на типичной базе ~100 м: грубый, но достаточный порог.
        val sigmaRayM = bearingSigmaDeg(rays.map { it.confidence }.average()) * 1.75

        var pe = 0.0
        var pn = 0.0
        var det = 0.0
        var a = 0.0; var b = 0.0; var c = 0.0
        repeat(IRLS_ITERS) {
            a = 0.0; b = 0.0; c = 0.0
            var rhsE = 0.0; var rhsN = 0.0
            for (i in rays.indices) {
                val w = wArr[i]
                val nx = nArr[i]; val ny = nyArr[i]
                val proj = nx * peArr[i] + ny * pnArr[i]
                a += w * nx * nx
                b += w * nx * ny
                c += w * ny * ny
                rhsE += w * nx * proj
                rhsN += w * ny * proj
            }
            det = a * c - b * b
            val scale = a + c
            if (det <= 1e-9 * scale * scale) return null // лучи почти параллельны
            pe = (c * rhsE - b * rhsN) / det
            pn = (a * rhsN - b * rhsE) / det
            // Невязка: расстояние от линии луча до решения (проекция нормали).
            for (i in rays.indices) {
                val residual = abs(nArr[i] * (pe - peArr[i]) + nyArr[i] * (pn - pnArr[i]))
                if (residual > 3.0 * sigmaRayM) wArr[i] *= 0.5
            }
        }

        // Эллипс неопределённости из обратный матрицы: covariance ∝ M⁻¹
        val invA = c / det
        val invB = -b / det
        val invC = a / det
        // Собственные числа симметричной 2×2 матрицы
        val tr = invA + invC
        val detSq = ((invA - invC) * (invA - invC) + 4.0 * invB * invB).let { kotlin.math.sqrt(it) }
        val l1 = (tr + detSq) / 2.0
        val l2 = ((tr - detSq) / 2.0).coerceAtLeast(1e-12)
        // Масштаб: confidence 1.0 при σ азимута ~8° даёт σ ≈ 15 м на 100 м базы
        val sigmaMajorM = kotlin.math.sqrt(l1) * 150.0
        val sigmaMinorM = kotlin.math.sqrt(l2) * 150.0

        // ENU → lat/lon
        val lat = originLat + pn / 110540.0
        val lon = originLon + pe / (111320.0 * cos(Math.toRadians(originLat)))
        return Solution(lat, lon, sigmaMajorM, sigmaMinorM, minSpread)
    }

    /** Угловая сигма луча по confidence (грубо: 25° при conf=0 … 5° при conf=1). */
    fun bearingSigmaDeg(confidence: Double): Double =
        25.0 - 20.0 * confidence.coerceIn(0.0, 1.0)

    /**
     * Трекер лучей: хранит завершённые сканы за окно времени [MAX_RAY_AGE_SEC];
     * [estimate] считает пересечение или null с причиной вырождения.
     */
    class Tracker(private val maxRays: Int = 6, private val maxRayAgeSec: Long = 3600L) {
        private val rays = ArrayDeque<Ray>()
        var lastRejectReason: String? = null
            private set

        fun add(ray: Ray) {
            rays.addLast(ray)
            while (rays.size > maxRays) rays.removeFirst()
            prune(System.currentTimeMillis() / 1000L)
        }

        fun clear() { rays.clear(); lastRejectReason = null }

        fun size(): Int = rays.size

        /**
         * Снимок лучей ( Block C: слой «Лучи» на карте — bridge.js рисует их
         * от точки замера вдоль [Ray.bearingDeg]). Копия: внутренний deque
         * мутируется [add]/[prune] и не должен «протекать» наружу.
         */
        fun snapshot(): List<Ray> = rays.toList()

        private fun prune(nowSec: Long) {
            while (rays.isNotEmpty() && nowSec - rays.first().timeSec > maxRayAgeSec) {
                rays.removeFirst()
            }
        }

        fun estimate(originLat: Double, originLon: Double): Solution? {
            prune(System.currentTimeMillis() / 1000L)
            if (rays.size < 2) {
                lastRejectReason = "нужен второй скан с другой точки (≥20–30° по азимуту)"
                return null
            }
            val sol = solve(rays.toList(), originLat, originLon)
            lastRejectReason = if (sol == null)
                "лучи почти параллельны — отойдите вбок (база ≥20°) и повторите скан"
            else null
            return sol
        }
    }

    /** Расстояние между точками (обёртка Geo для тестов). */
    fun distM(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double =
        Geo.distance(aLat, aLon, bLat, bLon)

    /** Угловой разнос базы лучей, градусы. */
    fun spreadDeg(rays: List<Ray>): Double {
        if (rays.size < 2) return 0.0
        var m = 360.0
        for (i in rays.indices) for (j in i + 1 until rays.size) {
            m = minOf(m, Geo.angularDistance(rays[i].bearingDeg, rays[j].bearingDeg))
        }
        return m
    }

    /** Длина базы между крайними точками лучей, метры. */
    fun baseLengthM(rays: List<Ray>): Double {
        if (rays.size < 2) return 0.0
        return hypot(
            rays.maxOf { it.lat } - rays.minOf { it.lat },
            rays.maxOf { it.lon } - rays.minOf { it.lon },
        ) * 111320.0
    }
}