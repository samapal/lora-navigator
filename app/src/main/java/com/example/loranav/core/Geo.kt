package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.asin
import kotlin.math.sqrt

/** Геометрические утилиты: гаверсинус, пеленг, локальная плоскость ENU. */
object Geo {
    private const val EARTH_R = 6371000.0

    /** Большое круговое расстояние, метры. */
    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return EARTH_R * 2 * asin(sqrt(a))
    }

    /** Начальный пеленг, градусы (0 = север, 90 = восток). */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(Math.toRadians(lat2))
        val x = cos(Math.toRadians(lat1)) * sin(Math.toRadians(lat2)) -
            sin(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /**
     * Локальные координаты [lat, lon] в метрах относительно (lat0, lon0):
     * возвращает Pair(восток, север).
     */
    fun toENU(lat0: Double, lon0: Double, lat: Double, lon: Double): Pair<Double, Double> {
        val north = (lat - lat0) * 110540.0
        val east = (lon - lon0) * 111320.0 * cos(Math.toRadians(lat0))
        return east to north
    }

    /** Знаковая разность углов a-b в диапазоне (-180, 180]. */
    fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180.0) d -= 360.0
        if (d <= -180.0) d += 360.0
        return d
    }

    /** Круговая величина модуля разницы двух углов, 0..180. */
    fun angularDistance(a: Double, b: Double): Double = kotlin.math.abs(angleDiff(a, b))

    /**
     * Гипотенуза. Реализация НЕ делегирует stdlib.hypot (имя同一个 объекта):
     * ранняя версия вызывала сама себя — бесконечная рекурсия → StackOverflow.
     */
    fun hypot(x: Double, y: Double): Double {
        val ax = abs(x); val ay = abs(y)
        return when {
            ax == 0.0 -> ay
            ay == 0.0 -> ax
            ax >= ay -> ax * sqrt(1.0 + (ay / ax) * (ay / ax))
            else -> ay * sqrt(1.0 + (ax / ay) * (ax / ay))
        }
    }
}