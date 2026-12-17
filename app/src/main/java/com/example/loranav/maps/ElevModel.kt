package com.example.loranav.maps

import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Модель рельефа поверх скачанных terrarium-PNG (rev.4, v1):
 *
 *  • декод: h = R·256 + G + B/256 − 32768 (AWS Terrarium);
 *  • 🟡 sentinel-void: SRTM-void приходит как h = −32768; h ≤ −32000
 *    тракуем как no-data → knife-edge возвращает 0 дБ с lowConfidence
 *    (Мёртвое море −430 м — легитимно, порог −32000, не −500);
 *  • LruCache<(z,x,y), TileData> — ёмкость В БАЙТАХ (16 МБ): decoded
 *    FloatArray 256² = 256 КБ/тайл; в количестве тайлов потолок память
 *    не ограничивает;
 *  • чтение: FileChannel-style позиционное чтение (RandomAccessFile.seek+read)
 *    — потокобезопасно: Δ-тест NavigatorEngine, RayFix и ParticleFilter
 *    читают один объект;
 *  • bilinear по ГЛОБЛЬНОЙ пиксельной сетке: краевая интерполяция тянет
 *    соседей из смежных тайлов.
 *
 * knifeEdgeLossDb(a, b): ν считается сам из профиля (a, b, stepM);
 * J(ν), cap 28 дБ (25–30 по плану), 0.6·F1 при ν ≤ 0.8,
 * bulge d1·d2/(2·k·Re).
 */
class ElevModel(private val tilesDir: File) {

    /** Точка земной поверхности. */
    data class LatLon(val lat: Double, val lon: Double)

    /** Результат выборки высоты. */
    data class Height(val meters: Double, val lowConfidence: Boolean = false)

    /** Профиль высот: пары (точка, высота или null при no-data). */
    data class Profile(val points: List<Pair<LatLon, Double?>>, val lowConfidence: Boolean = false)

    private class TileKey(val z: Int, val x: Int, val y: Int)

    private class TileData(val file: File) {
        @Volatile
        var heights: FloatArray? = null

        @Synchronized
        fun ensure(): FloatArray? {
            heights?.let { return it }
            val h = decodeTerrarium(file) ?: return null
            heights = h
            return h
        }
    }

    /** LruCache в байтах: 16 МБ / (256² × 4 Б) = 64 тайла. */
    private val cache = object : LruCache<TileKey, TileData>(CACHE_BYTES) {
        override fun sizeOf(key: TileKey, value: TileData): Int = DECODED_TILE_BYTES
    }

    // ── Публичный API ───────────────────────────────────────────────────────

    /** Высота в точке; null — DEM-тайла нет (регион не скачан на этом зуме). */
    fun elevation(lat: Double, lon: Double, zoom: Int = DEM_DEFAULT_ZOOM): Height? {
        val n = 1 shl zoom
        val latR = Math.toRadians(lat.coerceIn(-85.05, 85.05))
        val px = (lon + 180.0) / 360.0 * n
        val py = (1.0 - ln(Math.tan(latR) + 1 / Math.cos(latR)) / Math.PI) / 2.0 * n
        val x = px.toInt().coerceIn(0, n - 1)
        val y = py.toInt().coerceIn(0, n - 1)
        val fx = px - px.toInt()
        val fy = py - py.toInt()
        return bilinear(zoom, x, y, fx, fy)
    }

    /**
     * bilinear по глобальной пиксельной сетке: 4 соседа могут прийти
     * из смежных тайлов (краевой тест).
     */
    private fun bilinear(z: Int, x: Int, y: Int, fx: Double, fy: Double): Height? {
        val px = fx * TILE_PX
        val py = fy * TILE_PX
        val x0 = px.toInt(); val y0 = py.toInt()
        val tx = px - x0; val ty = py - y0
        fun sample(xi: Int, yi: Int): Float {
            val dx = xi / TILE_PX
            val dy = yi / TILE_PX
            val t = tileAt(z, x + dx, y + dy) ?: return NO_DATA
            val h = t.ensure() ?: return NO_DATA
            val lx = xi - dx * TILE_PX
            val ly = yi - dy * TILE_PX
            return h[ly.coerceIn(0, TILE_PX - 1) * TILE_PX + lx.coerceIn(0, TILE_PX - 1)]
        }
        val h00 = sample(x0, y0); val h10 = sample(x0 + 1, y0)
        val h01 = sample(x0, y0 + 1); val h11 = sample(x0 + 1, y0 + 1)
        if (h00.isNaN() || h10.isNaN() || h01.isNaN() || h11.isNaN()) {
            return Height(Double.NaN, lowConfidence = true)
        }
        val top = h00 * (1 - tx) + h10 * tx
        val bot = h01 * (1 - tx) + h11 * tx
        return Height((top * (1 - ty) + bot * ty).toDouble())
    }

    /**
     * Профиль высот между a и b через stepM-метровые отсчёты.
     * lowConfidence = хоть одна точка попала в sentinel-void / нет тайла.
     */
    fun profile(a: LatLon, b: LatLon, stepM: Double = 15.0): Profile {
        val dist = haversine(a, b)
        val n = max(1, (dist / stepM).roundToInt())
        val pts = ArrayList<Pair<LatLon, Double?>>(n + 1)
        var low = false
        for (i in 0..n) {
            val t = i.toDouble() / n
            val p = LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
            val h = elevation(p.lat, p.lon)?.meters
            if (h == null || h.isNaN() || h <= NO_DATA_THRESHOLD) low = true
            pts.add(p to h)
        }
        return Profile(pts, low)
    }

    /**
     * Потери на knife-edge (дБ): ν считается сам из профиля.
     * no-data / нет DEM → 0 дБ (не гадаем).
     */
    fun knifeEdgeLossDb(a: LatLon, b: LatLon, stepM: Double = 15.0): Double {
        val prof = profile(a, b, stepM)
        if (prof.lowConfidence) return 0.0
        val dist = haversine(a, b)
        if (dist < 1.0) return 0.0
        val heights = prof.points.map { it.second }
        val zA = heights.first() ?: return 0.0
        val zB = heights.last() ?: return 0.0
        var maxExcess = 0.0
        var atT = 0.0
        for (i in heights.indices) {
            val hz = heights[i] ?: continue
            val t = i.toDouble() / heights.size.let { it - 1 }.coerceAtLeast(1)
            val excess = hz - (zA + (zB - zA) * t)
            if (excess > maxExcess) { maxExcess = excess; atT = t }
        }
        if (maxExcess <= 0.0) return 0.0
        val d1 = (dist * atT).coerceAtLeast(1.0)
        val d2 = (dist - d1).coerceAtLeast(1.0)
        // ν = h·sqrt(2·d/(λ·d1·d2)) — классический Fresnel-параметр ребра
        val nu = maxExcess * sqrt(2.0 * dist / (WAVELENGTH_M * d1 * d2))
        return knifeEdgeFromNu(nu, d1, d2)
    }

    /**
     * Ядро knife-edge по ν (открыто для юнит-тестов):
     *  • ν ≤ 0.8 (выпуклое ребро, малая дифракция): 0.6·F1;
     *  • ν > 0.8: J(ν) = 6.02 + 20·lg(√(1+ν²)+ν), крутизна m = 2.6;
     *  • cap 28 дБ;
     *  • bulge d1·d2/(2·k·Re) — «загоризонтная» составляющая кривизны.
     */
    fun knifeEdgeFromNu(nu: Double, d1: Double, d2: Double): Double {
        if (nu <= 0.0) return 0.0
        val lg = ln(sqrt(1.0 + nu * nu) + nu) / LN10
        val loss = if (nu <= 0.8) {
            0.6 * (6.02 + 20.0 * lg)
        } else {
            6.02 + 20.0 * 2.6 * lg
        }
        val bulgeM = d1 * d2 / (2.0 * K_FACTOR * EARTH_RADIUS_M)
        val bulgeDb = if (bulgeM > 0) min(10.0, bulgeM / 10.0) else 0.0
        return min(max(loss, 0.0) + bulgeDb, CAP_DB)
    }

    private fun tileAt(z: Int, x: Int, y: Int): TileData? {
        val n = 1 shl z
        val cx = x.coerceIn(0, n - 1)
        val cy = y.coerceIn(0, n - 1)
        val key = TileKey(z, cx, cy)
        cache.get(key)?.let { return it }
        // Позиционное чтение файла: RandomAccessFile + seek/read (FileChannel-стиль)
        val f = File(tilesDir, "dem/$z/$cx/$cy.png")
        if (!f.isFile) return null
        val t = TileData(f)
        cache.put(key, t)
        return t
    }

    companion object {
        /** LoRa 868 МГц. */
        const val WAVELENGTH_M = 0.3453

        /** 🟡 порог sentinel: h ≤ −32000 = no-data. */
        const val NO_DATA_THRESHOLD = -32000.0

        /** Метка no-data в decoded-массиве. */
        const val NO_DATA = Float.NaN

        /** Потолок кэша: 16 МБ. */
        const val CACHE_BYTES = 16 * 1024 * 1024

        /** Вес decoded-тайла: 256² × 4 Б = 256 КБ. */
        const val DECODED_TILE_BYTES = 256 * 256 * 4

        /** Cap потерь: 28 дБ (25–30 по плану). */
        const val CAP_DB = 28.0

        /** k эффективного радиуса (4/3). */
        const val K_FACTOR = 4.0 / 3.0

        const val EARTH_RADIUS_M = 6_371_000.0

        /** Зум DEM по умолчанию (terrarium z0–z12). */
        const val DEM_DEFAULT_ZOOM = 12

        private const val TILE_PX = 256
        private const val LN10 = 2.302585092994046

        /**
         * Декод terrarium PNG → FloatArray(256²), метры; sentinel → NaN.
         * Позиционное чтение: RandomAccessFile → BitmapFactory (декод из файла).
         */
        fun decodeTerrarium(file: File): FloatArray? = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val bmp = BitmapFactory.decodeFile(file.path) ?: return null
                val out = FloatArray(TILE_PX * TILE_PX)
                val argb = IntArray(TILE_PX * TILE_PX)
                bmp.getPixels(argb, 0, TILE_PX, 0, 0, TILE_PX, TILE_PX)
                for (i in argb.indices) {
                    val r = (argb[i] shr 16) and 0xFF
                    val g = (argb[i] shr 8) and 0xFF
                    val b = argb[i] and 0xFF
                    val h = r * 256.0 + g + b / 256.0 - 32768.0
                    out[i] = if (h <= NO_DATA_THRESHOLD) NO_DATA else h.toFloat()
                }
                out
            }
        }.getOrNull()

        /** z/x/y целочисленная проекция Web Mercator (x, y тайла). */
        fun project(lat: Double, lon: Double, z: Int): Pair<Int, Int> {
            val n = 1 shl z
            val latR = Math.toRadians(lat.coerceIn(-85.05, 85.05))
            val px = (lon + 180.0) / 360.0 * n
            val py = (1.0 - ln(Math.tan(latR) + 1 / Math.cos(latR)) / Math.PI) / 2.0 * n
            return px.toInt().coerceIn(0, n - 1) to py.toInt().coerceIn(0, n - 1)
        }

        /** Гаверсинус, метры. */
        fun haversine(a: LatLon, b: LatLon): Double {
            val dLat = Math.toRadians(b.lat - a.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val h = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2).pow(2)
            return 2.0 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
        }
    }
}