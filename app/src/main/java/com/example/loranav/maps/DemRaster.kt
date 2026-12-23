package com.example.loranav.maps

import kotlin.math.floor


/**
 * ЧИСТАЯ растровая математика DEM: Terrarium-кодек и нарезка тайлов.
 *
 * Здесь НИКАКОГО android.graphics — всё на [IntArray]/FloatArray, поэтому
 * файл целиком покрыт JVM-юнит-тестами (см. DemRasterTest). Bitmap-логика
 * (декод webp, PNG-compress) живёт в [MapterhornDemProvider] и проверяется
 * on-device золотым вектором.
 *
 * Контракт 256px (инвариант проекта, не менять):
 *  • выходной тайл — 256×256, стандартная slippy-map сетка;
 *  • Terrarium-кодирование: h = R·256 + G + B/256 − 32768;
 *  • sentinel void: h ≤ −32000 → NaN.
 */
object DemRaster {

    /** Сторона стандартного тайла (инвариант 256px). */
    const val TILE_PX = 256

    /** Сторона webp-тайла Mapterhorn. */
    const val MAPTERHORN_PX = 512

    /** Порог sentinel: h ≤ NO_DATA_THRESHOLD трактуем как no-data. */
    const val NO_DATA_THRESHOLD = -32000.0

    /** Смещение Terrarium: h = R·256 + G + B/256 − TERRARIUM_OFFSET. */
    const val TERRARIUM_OFFSET = 32768.0

    // ── Декод Terrarium ────────────────────────────────────────────────────

    /**
     * Декод RGB-пикселей Terrarium в метры.
     *
     * h = R·256 + G + B/256 − 32768;  h ≤ [NO_DATA_THRESHOLD] → [Float.NaN].
     *
     * @param argb пиксели в формате ARGB_8888 (альфа игнорируется).
     */
    fun decodeTerrariumPixels(argb: IntArray, size: Int): FloatArray {
        require(size > 0) { "size должен быть > 0" }
        val out = FloatArray(size * size)
        for (i in 0 until size * size) {
            val p = argb[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val h = r * 256.0 + g + b / 256.0 - TERRARIUM_OFFSET
            out[i] = if (h <= NO_DATA_THRESHOLD) Float.NaN else h.toFloat()
        }
        return out
    }

    /**
     * Террарium-пиксель для высоты [h] (без записи в массив).
     * Возвращает packed RGB (0xRRGGBB) — удобно для тестов round-trip.
     */
    fun encodeTerrariumRgb(h: Double): Int {
        val (r, g, b) = encodeTerrarium(h)
        return (r shl 16) or (g shl 8) or b
    }

    /**
     * Кодирование высоты в Terrarium RGB **с carry** через разряды.
     *
     * ```
     * v = h + 32768
     * R = floor(v/256)
     * G = floor(v − R*256)
     * B = floor((v − R*256 − G)*256 + 0.5)
     * если B == 256 { B = 0; G += 1; если G == 256 { G = 0; R += 1 } }
     * clamp 0..255
     * ```
     *
     * NaN / void → RGB(0,0,0) (sentinel h = −32768, декод даёт NaN по порогу).
     */
    fun encodeTerrarium(h: Double): Triple<Int, Int, Int> {
        if (h.isNaN() || h <= NO_DATA_THRESHOLD) return Triple(0, 0, 0)

        val v = h + TERRARIUM_OFFSET
        var r = floor(v / 256.0)
        var g = floor(v - r * 256.0)
        var b = floor((v - r * 256.0 - g) * 256.0 + 0.5)

        // Carry: младший разряд переполняется в старший.
        if (b >= 256.0) {
            b = 0.0
            g += 1.0
            if (g >= 256.0) {
                g = 0.0
                r += 1.0
            }
        }

        return Triple(
            r.toInt().coerceIn(0, 255),
            g.toInt().coerceIn(0, 255),
            b.toInt().coerceIn(0, 255),
        )
    }

    // ── Нарезка: 512px → 4 квадранта 256px ────────────────────────────────

    /** Половина выходного тайла: 256px при источнике 512px. */
    const val QUADRANT_PX = MAPTERHORN_PX / 2

    /**
     * Слайс одного квадранта источника в выходной буфер.
     *
     * Квадрант (dx, dy), dx,dy ∈ {0,1}: (0,0) = верхний левый.
     * Пиксель квадранта (qx,qy) = source[(dy*256+qy)*srcSize + (dx*256+qx)].
     *
     * Ресемплинга НЕТ — только копия пиксель-в-пиксель, поэтому lossless
     * VP8L-источник даёт бит-в-бит точный выход.
     *
     * @param src пиксели источника (512×512), ARGB_8888.
     * @param srcSize сторона источника ([MAPTERHORN_PX]).
     * @param dx сдвиг тайла по X (0 = левый, 1 = правый).
     * @param dy сдвиг тайла по Y (0 = верхний, 1 = нижний).
     * @return буфер [TILE_PX]×[TILE_PX] (или srcSize/2, если источник не 512).
     */
    fun sliceQuadrant(
        src: IntArray,
        srcSize: Int,
        dx: Int,
        dy: Int,
    ): IntArray {
        require(dx in 0..1 && dy in 0..1) { "dx/dy должны быть 0 или 1" }
        require(srcSize % 2 == 0) { "сторона источника должна быть чётной" }
        val half = srcSize / 2
        val out = IntArray(half * half)
        val xOff = dx * half
        val yOff = dy * half
        for (qy in 0 until half) {
            val srcRow = (yOff + qy) * srcSize + xOff
            val dstRow = qy * half
            System.arraycopy(src, srcRow, out, dstRow, half)
        }
        return out
    }

    /**
     * Координаты тайла-rodu для выходного тайла (z, x, y).
     *
     * @return родитель (z−1, x/2, y/2) либо null, если z = 0.
     */
    fun parentOf(z: Int, x: Int, y: Int): Triple<Int, Int, Int>? =
        if (z <= 0) null else Triple(z - 1, x / 2, y / 2)

    /**
     * План загрузки: какие Родители (z≤12) нужны и какой квадрант брать
     * для каждого выходного тайла.
     *
     * Дедупликация относится ТОЛЬКО к сети: выходных тайлов записывается
     * [MapterhornParents.plan][MapterhornParentsPlan.outputs] столько, сколько
     * в [outputs], и каждый со своего квадрантом (N1 — без дыр в dem/,
     * иначе Region.demZoomRange врёт о покрытии).
     */
    fun planParents(outputs: List<Triple<Int, Int, Int>>): MapterhornParentsPlan {
        val parents = LinkedHashMap<Triple<Int, Int, Int>, Unit>()
        val mapped = ArrayList<Pair<Triple<Int, Int, Int>, Pair<Int, Int>>>(outputs.size)
        for ((z, x, y) in outputs) {
            // z=0 не бывает в DEM-диапазоне, но защищаемся явно.
            val p = parentOf(z, x, y) ?: Triple(0, 0, 0)
            parents[p] = Unit
            mapped.add(p to (x % 2 to y % 2))
        }
        return MapterhornParentsPlan(parents.keys.toList(), outputs, mapped)
    }

    /**
     * План загрузки родителей Mapterhorn.
     *
     * @property parents уникальные родители z≤12 для скачивания (дедуп — только сеть).
     * @property outputs выходные тайлы standard 256px, которые ОБЯЗАНЫ быть записаны.
     * @property outputParents парa (родитель → (dx, dy)) для каждого выходного тайла.
     */
    data class MapterhornParentsPlan(
        val parents: List<Triple<Int, Int, Int>>,
        val outputs: List<Triple<Int, Int, Int>>,
        val outputParents: List<Pair<Triple<Int, Int, Int>, Pair<Int, Int>>>,
    )

    // ── Формула сетки dem_grid (revизия 3.1: ВСЕ расстояния в МЕТРАХ) ──────

    /** Метров в градусе широты (константа bridge.js — parity точный). */
    const val M_PER_DEG_LAT = 110_540.0

    /** Метров в градусе долготы на экваторе (константа bridge.js). */
    const val M_PER_DEG_LON_EQUATOR = 111_320.0

    /**
     * Параметры адаптивной сетки dem_grid.
     *
     * @property gridN число узлов по каждой оси (row0 = СЕВЕР).
     * @property latNorth широта СЕВЕРНОЙ кромки (град).
     * @property lonWest долгота ЗАПАДНОЙ кромки (град).
     * @property dLat шаг на юг (град, > 0).
     * @property dLon шаг на восток (град, > 0).
     */
    data class GridGeometry(
        val gridN: Int,
        val latNorth: Double,
        val lonWest: Double,
        val dLat: Double,
        val dLon: Double,
    )

    /**
     * Адаптивная сетка: `gridN = clamp(round(sizeKm*1000/30), 111, 320)`.
     *
     * > [!IMPORTANT] ЕДИНИЦЫ (регрессия N2): `sizeKm` — КИЛОМЕТРЫ, а
     * > [M_PER_DEG_LAT]/[M_PER_DEG_LON_EQUATOR] — МЕТРЫ В ГРАДУСЕ. Делить км
     * > на м/град нельзя: получится 1000× ошибка (9 м вместо 9 км).
     * >
     * > [!IMPORTANT] РАДИАНЫ (U1): всегда `cos(Math.toRadians(lat0))`.
     * > `cos(47.4877 as rad)` = −0.93455 против +0.67575 — инвертирует
     * > знак [GridGeometry.dLon], то есть зеркалит долготу.
     */
    fun gridGeometry(lat0: Double, lon0: Double, sizeKm: Double): GridGeometry {
        val gridN = (Math.round(sizeKm * 1000.0 / 30.0)).toInt()
            .coerceIn(111, 320)
        val cosLat = Math.cos(Math.toRadians(lat0))
        val mPerDegLon = (M_PER_DEG_LON_EQUATOR * cosLat).coerceAtLeast(1.0)
        val halfM = sizeKm * 1000.0 / 2.0
        val stepN = gridN - 1
        return GridGeometry(
            gridN = gridN,
            latNorth = lat0 + halfM / M_PER_DEG_LAT,
            lonWest = lon0 - halfM / mPerDegLon,
            dLat = (sizeKm * 1000.0) / stepN / M_PER_DEG_LAT,
            dLon = (sizeKm * 1000.0) / stepN / mPerDegLon,
        )
    }

    /** Широта узла [r] (row0 = север): latNorth − r·dLat. */
    fun gridLat(g: GridGeometry, r: Int): Double = g.latNorth - r * g.dLat

    /** Долгота узла [c]: lonWest + c·dLon. */
    fun gridLon(g: GridGeometry, c: Int): Double = g.lonWest + c * g.dLon

    /** Максимальный зум DEM, который отдаёт Mapterhorn (TileJSON maxzoom нет). */
    const val MAPTERHORN_MAX_ZOOM = 12

    /** Зум, с которого квадранты z12 дают нативный z13 без ресемплинга. */
    const val NATIVE_DEM_ZOOM = 13
}