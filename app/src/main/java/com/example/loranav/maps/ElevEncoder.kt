package com.example.loranav.maps

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Кодирует массив высот в компактный бинарный формат.
 *
 * Формат файла dem_grid.bin:
 *   [4 bytes] rows (Int32, little-endian)
 *   [4 bytes] cols (Int32, little-endian)
 *   [rows*cols * 4 bytes] heights (Float32, little-endian)
 *
 * Sentinel: Float.NaN для отсутствующих данных.
 */
object ElevEncoder {

    fun encodeToBinary(
        heights: FloatArray,
        rows: Int,
        cols: Int,
        outFile: File
    ) {
        require(heights.size == rows * cols) {
            "Размер массива ${heights.size} не равен $rows × $cols"
        }

        outFile.parentFile?.mkdirs()

        val buffer = ByteBuffer.allocate(8 + heights.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)

        buffer.putInt(rows)
        buffer.putInt(cols)
        for (h in heights) {
            buffer.putFloat(h)
        }

        FileOutputStream(outFile).use { out ->
            out.write(buffer.array())
        }
    }

    /**
     * Читает бинарный DEM-файл и возвращает (rows, cols, heights).
     * При ошибке или отсутствии файла возвращает null.
     */
    fun decodeFromBinary(file: File): Triple<Int, Int, FloatArray>? {
        if (!file.isFile || file.length() < 8) return null
        return runCatching {
            val bytes = file.readBytes()
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val rows = buffer.int
            val cols = buffer.int
            require(rows > 0 && cols > 0) { "Некорректные размеры: $rows × $cols" }
            require(bytes.size >= 8 + rows * cols * 4) {
                "Файл слишком мал: ${bytes.size} байт для $rows×$cols"
            }
            val heights = FloatArray(rows * cols)
            for (i in heights.indices) {
                heights[i] = buffer.float
            }
            Triple(rows, cols, heights)
        }.getOrNull()
    }
}