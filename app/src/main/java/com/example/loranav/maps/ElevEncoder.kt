package com.example.loranav.maps

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Кодирование/чтение бинарной сетки высот `dem_grid.bin`.
 *
 * ## Формат v1 (устарел, только чтение — старые регионы)
 *   [0..3]   rows   Int32 LE
 *   [4..7]   cols   Int32 LE
 *   [8..]    heights Float32[rows*cols] LE, NaN = no-data
 *
 * ## Формат v2 (актуальный; writer+reader — ОДИН коммит с bridge.js)
 * Заголовок = 68 БАЙТ (Float64-полей ЧЕТЫРЕ: 4·8 = 32):
 *
 * | offset | поле      | тип                  |
 * |--------|-----------|----------------------|
 * | 0      | magic[4]  | ASCII "LNDM"         |
 * | 4      | version   | Int32 = 2            |
 * | 8      | rows      | Int32                |
 * | 12     | cols      | Int32                |
 * | 16     | latNorth  | Float64 (север. кромка) |
 * | 24     | lonWest   | Float64 (запад. кромка) |
 * | 32     | dLat      | Float64 (>0, шаг на юг) |
 * | 40     | dLon      | Float64 (>0, шаг на восток) |
 * | 48     | rowOrder  | Int32 (1 = NORTH_FIRST) |
 * | 52     | source[16]| ASCII zero-padded    |
 * | **68** | heights   | Float32[rows*cols] LE, NaN = no-data |
 *
 * Сумма: 4+4+4+4+8·4+4+16 = **68**.
 *
 * Orientation: v2 всегда row0 = СЕВЕР (rowOrder=1); v1-ридер возвращает
 * rowOrder=ЮГ и bbox не знает — его вычисляет вызывающий из индекса региона.
 *
 * Endianness (U2): ВСЕ чтения в JS — `DataView.get*(…, true)`; любое чтение
 * по умолчанию (BIG) даёт мусор. Kotlin здесь — LITTLE_ENDIAN явно.
 */
object ElevEncoder {

    /** Магическая метка v2: первые 4 байта файла. */
    val MAGIC: ByteArray = "LNDM".toByteArray(StandardCharsets.US_ASCII)

    /** Размер заголовка v2, байт. Heights начинаются со смещения 68. */
    const val HEADER_V2_BYTES = 68

    /** Источник по умолчанию для v1-совместимой записи. */
    const val SOURCE_V1 = "open-meteo"

    /** Размер поля source в заголовке v2. */
    const val SOURCE_FIELD_BYTES = 16

    /**
     * Записать сетку v2: геометрия/источник — из [DemRaster.GridGeometry].
     * rowOrder всегда NORTH_FIRST (1).
     */
    fun encodeGridV2(
        heights: FloatArray,
        geometry: DemRaster.GridGeometry,
        sourceId: String,
        outFile: File,
    ) {
        encodeV2(heights, geometry.gridN, geometry.gridN, geometry, sourceId, outFile)
    }

    /** Явная форма [encodeGridV2] (rows/cols могут отличаться от gridN). */
    fun encodeV2(
        heights: FloatArray,
        rows: Int,
        cols: Int,
        geometry: DemRaster.GridGeometry,
        sourceId: String,
        outFile: File,
    ) {
        require(heights.size == rows * cols) {
            "Размер массива ${heights.size} не равен $rows × $cols"
        }
        outFile.parentFile?.mkdirs()

        val buffer = ByteBuffer.allocate(HEADER_V2_BYTES + heights.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(MAGIC)
        buffer.putInt(2) // version
        buffer.putInt(rows)
        buffer.putInt(cols)
        buffer.putDouble(geometry.latNorth)
        buffer.putDouble(geometry.lonWest)
        buffer.putDouble(geometry.dLat)
        buffer.putDouble(geometry.dLon)
        buffer.putInt(ROW_ORDER_NORTH_FIRST)
        buffer.put(sourceBytes(sourceId))
        for (h in heights) {
            buffer.putFloat(h)
        }

        FileOutputStream(outFile).use { out ->
            out.write(buffer.array())
        }
    }

    /**
     * Старая запись v1 (без заголовка). ОСТАВЛЕНА только для отладки/миграции:
     * новый код пишет [encodeGridV2].
     */
    @Deprecated("Используйте encodeGridV2: v1 не несёт геометрию и ориентацию")
    fun encodeToBinary(heights: FloatArray, rows: Int, cols: Int, outFile: File) {
        require(heights.size == rows * cols) {
            "Размер массива ${heights.size} не равен $rows × $cols"
        }
        outFile.parentFile?.mkdirs()
        val buffer = ByteBuffer.allocate(8 + heights.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(rows)
        buffer.putInt(cols)
        for (h in heights) buffer.putFloat(h)
        FileOutputStream(outFile).use { out -> out.write(buffer.array()) }
    }

    /**
     * Прочитать файл: v2 (magic "LNDM") или v1.
     *
     * v1-ридер: rowOrder=ЮГ (SOUTH_FIRST), геометрия не известна —
     * [GridMeta] содержит null-поля, bbox вычисляет вызывающий.
     */
    fun decode(file: File): GridMeta? {
        if (!file.isFile || file.length() < 8) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes.size >= HEADER_V2_BYTES &&
                bytes.copyOfRange(0, 4).contentEquals(MAGIC)
            ) {
                decodeV2(bytes)
            } else {
                decodeV1(bytes)
            }
        }.getOrNull()
    }

    private fun decodeV2(bytes: ByteArray): GridMeta {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(4) // skip magic
        val version = buffer.int
        val rows = buffer.int
        val cols = buffer.int
        val latNorth = buffer.double
        val lonWest = buffer.double
        val dLat = buffer.double
        val dLon = buffer.double
        val rowOrder = buffer.int
        val sourceBytes = ByteArray(SOURCE_FIELD_BYTES)
        buffer.get(sourceBytes)
        require(version == 2) { "Неизвестная версия v2-заголовка: $version" }
        require(rows > 0 && cols > 0) { "Некорректные размеры: $rows × $cols" }
        require(bytes.size >= HEADER_V2_BYTES + rows * cols * 4) {
            "Файл слишком мал: ${bytes.size} байт для $rows×$cols"
        }
        val heights = FloatArray(rows * cols)
        for (i in heights.indices) heights[i] = buffer.float
        return GridMeta(
            version = 2,
            rows = rows,
            cols = cols,
            heights = heights,
            rowOrder = if (rowOrder == ROW_ORDER_NORTH_FIRST) RowOrder.NORTH_FIRST
            else RowOrder.SOUTH_FIRST,
            geometry = DemRaster.GridGeometry(rows, latNorth, lonWest, dLat, dLon),
            source = String(sourceBytes, StandardCharsets.US_ASCII).trim('\u0000'),
        )
    }

    private fun decodeV1(bytes: ByteArray): GridMeta {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rows = buffer.int
        val cols = buffer.int
        require(rows > 0 && cols > 0) { "Некорректные размеры: $rows × $cols" }
        require(bytes.size >= 8 + rows * cols * 4) {
            "Файл слишком мал: ${bytes.size} байт для $rows×$cols"
        }
        val heights = FloatArray(rows * cols)
        for (i in heights.indices) heights[i] = buffer.float
        return GridMeta(
            version = 1,
            rows = rows,
            cols = cols,
            heights = heights,
            // v1 не знает ориентацию: исторически row0 = ЮГ.
            rowOrder = RowOrder.SOUTH_FIRST,
            geometry = null,
            source = SOURCE_V1,
        )
    }

    /** source → 16 байт ASCII с zero-pad (обрезка хвоста, если длиннее). */
    private fun sourceBytes(source: String): ByteArray {
        val raw = source.toByteArray(StandardCharsets.US_ASCII)
        val out = ByteArray(SOURCE_FIELD_BYTES)
        System.arraycopy(raw, 0, out, 0, minOf(raw.size, SOURCE_FIELD_BYTES))
        return out
    }

    /** Ориентация первой строки сетки. */
    enum class RowOrder { NORTH_FIRST, SOUTH_FIRST }

    const val ROW_ORDER_NORTH_FIRST = 1

    /**
     * Результат чтения: поля заголовка v2 (U4) + heights.
     *
     * НЕ data class: внутри FloatArray, .equals по ссылке дал бы ложные
     * desiguals при одинаковом содержимом.
     */
    class GridMeta(
        val version: Int,
        val rows: Int,
        val cols: Int,
        /** row0 по [rowOrder]; NaN = no-data. */
        val heights: FloatArray,
        val rowOrder: RowOrder,
        /** Геометрия сетки; null для v1 (её нет в файле). */
        val geometry: DemRaster.GridGeometry?,
        /** Идентификатор источника ("mapterhorn"/"opentopodata"/…). */
        val source: String,
    )

    /**
     * Читает бинарный DEM-файл и возвращает (rows, cols, heights).
     * При ошибке или отсутствии файла возвращает null.
     *
     * @deprecated используйте [decode] — он возвращает и заголовок v2 (U4).
     */
    @Deprecated("Используйте decode(): v2-ридер возвращает поля заголовка")
    fun decodeFromBinary(file: File): Triple<Int, Int, FloatArray>? =
        decode(file)?.let { Triple(it.rows, it.cols, it.heights) }
}