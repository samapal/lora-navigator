package com.example.loranav.maps

import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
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
 * Модель рельефа поверх скачанных terrarium-PNG (перенос из offline-maps,
 * логика без изменений):
 *
 *  • декод: h = R·256 + G + B/256 − 32768 (AWS Terrarium);
 *  • sentinel-void: SRTM-void приходит как h = −32768; h ≤ −32000
 *    тракуем как no-data (Мёртвое море −430 м — легитимно, порог −32000);
 *  • LruCache<(z,x,y), TileData> — ёмкость В БАЙТАХ (16 МБ);
 *  • bilinear по ГЛОБЛЬНОЙ пиксельной сетке: краевая интерполяция тянет
 *    соседей из смежных тайлов.
 */
class ElevModel(
    private val tilesDir: File,
    private val decoder: (File) -> FloatArray? = { decodeTerrarium(it) }
) {

    /** Точка земной поверхности. */
    data class LatLon(val lat: Double, val lon: Double)

    /** Результат выборки высоты. */
    data class Height(val meters: Double, val lowConfidence: Boolean = false)

    /** Профиль высот: пары (точка, высота или null при no-data). */
    data class Profile(val points: List<Pair<LatLon, Double?>>, val lowConfidence: Boolean = false)

    internal data class TileKey(val z: Int, val x: Int, val y: Int)

    private inner class TileData(val file: File) {
        @Volatile
        var heights: FloatArray? = null

        @Synchronized
        fun ensure(): FloatArray? {
            heights?.let { return it }
            val h = decoder(file) ?: return null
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
    private fun bilinear(z: Int, x: Int, y: Int, fx: Double, fy: Double): Height {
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
        return Height(top * (1 - ty) + bot * ty)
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

    private fun tileAt(z: Int, x: Int, y: Int): TileData? {
        val n = 1 shl z
        val cx = x.coerceIn(0, n - 1)
        val cy = y.coerceIn(0, n - 1)
        val key = TileKey(z, cx, cy)
        cache.get(key)?.let { return it }
        val f = File(tilesDir, "dem/$z/$cx/$cy.png")
        if (!f.isFile) return null
        val t = TileData(f)
        cache.put(key, t)
        return t
    }

    /** Отрезок горизонтали: узлы сетки (start, end) и индекс уровня. */
    data class ContourSegment(val start: Int, val end: Int, val levelIndex: Int)

    /**
     * Сетка горизонталей: (N узлов сетки, min/max высота, отрезки
     * в координатах узлов 0..gridN−1).
     */
    data class Contours(
        val gridN: Int,
        val minH: Double,
        val maxH: Double,
        val segments: List<ContourSegment>,
    )

    companion object {
        /** 🟡 порог sentinel: h ≤ −32000 = no-data. */
        const val NO_DATA_THRESHOLD = -32000.0

        /** Метка no-data в decoded-массиве. */
        const val NO_DATA = Float.NaN

        /** Потолок кэша: 16 МБ. */
        const val CACHE_BYTES = 16 * 1024 * 1024

        /** Вес decoded-тайла: 256² × 4 Б = 256 КБ. */
        const val DECODED_TILE_BYTES = 256 * 256 * 4

        /** Зум DEM по умолчанию (terrarium z0–z12). */
        const val DEM_DEFAULT_ZOOM = 12

        private const val TILE_PX = 256

        /**
         * Декод terrarium PNG → FloatArray(256²), метры; sentinel → NaN.
         */
        fun decodeTerrarium(file: File): FloatArray? = runCatching {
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

        const val EARTH_RADIUS_M = 6_371_000.0

        /**
         * Горизонтали региона: шаг (intervalM) метров; сетка gridN×gridN точек,
         * bilinear-выборка высоты из dem/{z}/{x}/{y}.png; отрезки marching
         * squares между соседними узлами — для JS-рендера контуров.
         *
         * T4.2 (исправлено):
         *  • долгота пересчитывается в градусы ЧЕРЕЗ 1/(111320·cos(lat)) —
         *    раньше использовалась «плоская» сетка с делением на 111.32 без
         *    косинуса (на широте 47.5° ошибка ≈ 1.5× по долготе);
         *  • функция принимает явный экземпляр model: использует реальный
         *    tilesDir и LruCache вместо мёртвого ElevModel(File("."));
         *  • случай marching squares cnt==4 (седло) разрешается по значению
         *    центра квадрата: два отрезка (1-3, 2-0), cnt∈{0,4 без седла} — 0.
         *
         * @return (gridN, minH, maxH, отрезки) или null, если нет ни одного тайла.
         */
        fun buildContours(
            model: ElevModel,
            lat0: Double, lon0: Double, sizeKm: Double,
            gridN: Int = 128, intervalM: Double = 10.0, zoom: Int = DEM_DEFAULT_ZOOM,
        ): Contours? {
            val halfKm = sizeKm / 2.0
            val h = FloatArray(gridN * gridN)
            var minH = Double.POSITIVE_INFINITY
            var maxH = Double.NEGATIVE_INFINITY
            var any = false
            // T4.2: метр на градус долготы НА ШИРОТЕ региона
            val mPerDegLon = (111_320.0 * cos(Math.toRadians(lat0))).coerceAtLeast(1.0)
            val halfDegLat = halfKm / 111.32
            val halfDegLon = halfKm / mPerDegLon
            for (j in 0 until gridN) for (i in 0 until gridN) {
                // j=0 — север (lat0 + halfLat), i=0 — запад
                val lat = lat0 + halfDegLat - (j.toDouble() / (gridN - 1)) * 2 * halfDegLat
                val lon = lon0 - halfDegLon + (i.toDouble() / (gridN - 1)) * 2 * halfDegLon
                val e = runCatching { model.elevation(lat, lon, zoom)?.meters }.getOrNull()
                if (e != null && !e.isNaN() && e > NO_DATA_THRESHOLD) {
                    h[j * gridN + i] = e.toFloat()
                    if (e < minH) minH = e
                    if (e > maxH) maxH = e
                    any = true
                } else h[j * gridN + i] = Float.NaN
            }
            if (!any) return null
            // Уровни горизонталей, кратные intervalM
            val levels = ArrayList<Double>()
            var lvl = Math.ceil(minH / intervalM) * intervalM
            while (lvl <= maxH) { levels.add(lvl); lvl += intervalM }
            val segs = ArrayList<ContourSegment>()
            for (j in 0 until gridN - 1) for (i in 0 until gridN - 1) {
                val a = h[j * gridN + i]; val b = h[j * gridN + i + 1]
                val c = h[(j + 1) * gridN + i + 1]; val d = h[(j + 1) * gridN + i]
                if (a.isNaN() || b.isNaN() || c.isNaN() || d.isNaN()) continue
                for (lv in levels) {
                    val l = lv.toFloat()
                    val above = booleanArrayOf(a > l, b > l, c > l, d > l)
                    val cnt = above.count { it }
                    if (cnt == 0 || cnt == 4) {
                        // Седло (1-3 и 2-0 выше/ниже): решаем по центру квадрата
                        if (cnt == 0) continue
                        val center = (a + b + c + d) / 4.0f
                        val sCenter = center > l
                        if (sCenter == above[0]) {
                            // a,b выше; c,d ниже — отрезок d-a ... b-c
                            segs.add(ContourSegment(j * gridN + i, (j + 1) * gridN + i, levels.indexOf(lv)))
                            segs.add(ContourSegment((j + 1) * gridN + i + 1, j * gridN + i + 1, levels.indexOf(lv)))
                        } else {
                            segs.add(ContourSegment(j * gridN + i, j * gridN + i + 1, levels.indexOf(lv)))
                            segs.add(ContourSegment((j + 1) * gridN + i + 1, (j + 1) * gridN + i, levels.indexOf(lv)))
                        }
                        continue
                    }
                    // Пересечения рёбер quadrilateral (a-b верх, b-c право, c-d низ, d-a лево)
                    val pts = ArrayList<Int>()
                    fun cross(v0: Float, v1: Float, p0: Int, p1: Int) {
                        if ((v0 > l) != (v1 > l)) { pts.add(p0); pts.add(p1) }
                    }
                    cross(a, b, j * gridN + i, j * gridN + i + 1)
                    cross(b, c, j * gridN + i + 1, (j + 1) * gridN + i + 1)
                    cross(c, d, (j + 1) * gridN + i + 1, (j + 1) * gridN + i)
                    cross(d, a, (j + 1) * gridN + i, j * gridN + i)
                    val li = levels.indexOf(lv)
                    for (k in 0 until pts.size - 1 step 2)
                        segs.add(ContourSegment(pts[k], pts[k + 1], li))
                }
            }
            return Contours(gridN, minH, maxH, segs)
        }
    }
}