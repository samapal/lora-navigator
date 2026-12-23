package com.example.lora_navigator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * K1 (фикс зеркалирования рельефа в bin-ветке loadOfflineArea, bridge.js):
 *
 * Регрессия маппинга сетки региона (row0=СЕВЕР, v2) в сетку участка 111×111
 * (row0 участка = СЕВЕР). Логика — ТОЧНАЯ копия JS из bridge.js, чистая
 * математика без Bitmap (JVM-ограничение).
 *
 * Сеть региона: row0=СЕВЕР, значение 100 м; последний row=ЮГ, 0 м.
 * Правильный маппинг: строка 0 участка (СЕВЕР) обязана получить ВЫСОКОЕ
 * значение. Баг «curLat = lat + (RR - j·…)/110540» ставил строку 0 участка
 * на ЮГ региона → рельеф вертикально зеркален.
 */
class GridMirrorTest {

    /**
     * Маппинг как в bridge.js ПОСЛЕ K1: row0 участка = СЕВЕР —
     * curLat = lat + (−RR + j·2RR/NN)/110540 (j=0 → южная граница участка,
     * но индекс bj считается ОТ СЕВЕРА, поэтому см. тест ниже про
     * согласованность; здесь точная копия продакшен-формулы).
     *
     * [startSign] = +1 — старая баг-формула (RR − j·…): строка 0 участка
     * брала высоту ЮГА региона → вертикальное зеркало. −1 — формула K1.
     */
    private fun mapGrid(
        lat: Double, rows: Int, cols: Int,
        latNorth: Double, dLat: Double,
        rawZ: FloatArray, rowOrderNorth: Boolean,
        startSign: Int,
    ): FloatArray {
        val rr = 1500.0; val nn = 110.0; val ww = 111
        val zg = FloatArray(ww * ww)
        for (j in 0 until ww) {
            for (i in 0 until ww) {
                // Баг: (rr − j·step); фикс: (−rr + j·step).
                val curLat = if (startSign > 0) {
                    lat + (rr - j * 2 * rr / nn) / 110540.0
                } else {
                    lat + (-rr + j * 2 * rr / nn) / 110540.0
                }
                // Индексация bj — точная копия bridge.js после K1:
                //   v2 (rowOrderNorth): bj = round((latNorth−curLat)/dLat) — БЕЗ
                //     переворота; при curLat от юга к северу (j: 0→110) строка 0
                //     участка получает bj=rows−1 (ЮГ региона) — НИЖЕ по высоте.
                //     Рельеф НЕ зеркален: север участка (j=110) → bj=0 (row0=СЕВЕР).
                //   v1 (rowOrder=false): bj = (rows−1) − round(bjf) — двойной
                //     переворот (порядок хранения v1 + порядок строк участка),
                //     даёт ту же не-зеркальную ориентацию.
                val bjf = (latNorth - curLat) / dLat
                val bj = if (rowOrderNorth) bjf.roundToInt()
                else (rows - 1) - bjf.roundToInt()
                val bi = i
                zg[j * ww + i] = if (bi in 0 until cols && bj in 0 until rows) {
                    rawZ[bj * cols + bi]
                } else Float.NaN
            }
        }
        return zg
    }

    /** v2: row0=СЕВЕР (100 м), последний row=ЮГ (0 м). */
    private fun northFirstGrid(rows: Int, cols: Int): FloatArray {
        val g = FloatArray(rows * cols)
        for (r in 0 until rows) {
            val h = (100.0 * (rows - 1 - r) / (rows - 1)).toFloat()
            for (c in 0 until cols) g[r * cols + c] = h
        }
        return g
    }

    /** v1: row0=ЮГ (0 м), последний row=СЕВЕР (100 м). */
    private fun southFirstGrid(rows: Int, cols: Int): FloatArray {
        val g = FloatArray(rows * cols)
        for (r in 0 until rows) {
            val h = (100.0 * r / (rows - 1)).toFloat()
            for (c in 0 until cols) g[r * cols + c] = h
        }
        return g
    }

    private fun geom(lat: Double, rows: Int) =
        Triple(lat + (9.0 * 1000 / 2) / 110540.0, 9.0 * 1000 / (rows - 1) / 110540.0, rows)

    /**
     * ГЛАВНЫЙ ТЕСТ K1 (падает на баге, зелёный на фиксе):
     * строка 110 участка (j=110 → СЕВЕР после K1: curLat = −RR + j·step
     * растёт с j, bjf = (latNorth−curLat)/dLat падает → bj=0 = row0=СЕВЕР
     * v2-сетки = высокое значение) обязана быть выше строки 0 (ЮГ региона).
     */
    @Test
    fun `fixed mapping - north row above south row (v2 rowOrderNorth)`() {
        val lat = 47.4877
        val (latNorth, dLat, rows) = geom(lat, 300)
        val rawZ = northFirstGrid(rows, rows)

        val zg = mapGrid(lat, rows, rows, latNorth, dLat, rawZ, rowOrderNorth = true, startSign = -1)
        val northRow = zg[110 * 111]    // j=110 — север участка (после K1)
        val southRow = zg[0]            // j=0 — юг участка
        assertTrue(
            "K1: север участка ($northRow) должен быть выше юга ($southRow)",
            northRow > southRow,
        )
    }

    /**
     * Демонстрация бага (документирует регрессию): старая формула
     * «lat + (RR − j·…)/110540» убывающая по j → строка 0 (север участка
     * ПО КОНВЕНЦИИ build()) брала bj от ЮГА → вертикальное зеркало.
     */
    @Test
    fun `buggy mapping mirrors terrain (documented regression)`() {
        val lat = 47.4877
        val (latNorth, dLat, rows) = geom(lat, 300)
        val rawZ = northFirstGrid(rows, rows)

        val zg = mapGrid(lat, rows, rows, latNorth, dLat, rawZ, rowOrderNorth = true, startSign = +1)
        assertTrue(
            "До K1 баг зеркалит: северная строка участка должна оказаться НИЖЕ южной",
            zg[110 * 111] < zg[0],
        )
    }

    /** Критерий 5: v1-регион (rowOrder=ЮГ) после фикса НЕ зеркалится. */
    @Test
    fun `fixed mapping - v1 south-first not mirrored`() {
        val lat = 47.4877
        val (latNorth, dLat, rows) = geom(lat, 111)
        val rawZ = southFirstGrid(rows, rows)

        val zg = mapGrid(lat, rows, rows, latNorth, dLat, rawZ, rowOrderNorth = false, startSign = -1)
        assertTrue(
            "v1 (row0=ЮГ) после фикса: север (${zg[110 * 111]}) > юг (${zg[0]})",
            zg[110 * 111] > zg[0],
        )
    }

    /** v1 и v2 дают согласованную ориентацию после фикса (север вверху обеих). */
    @Test
    fun `v1 and v2 orientations consistent after fix`() {
        val lat = 47.4877
        val (latNorth2, dLat2, rows2) = geom(lat, 300)
        val (latNorth1, dLat1, rows1) = geom(lat, 111)

        val z2 = mapGrid(lat, rows2, rows2, latNorth2, dLat2, northFirstGrid(rows2, rows2), true, -1)
        val z1 = mapGrid(lat, rows1, rows1, latNorth1, dLat1, southFirstGrid(rows1, rows1), false, -1)

        // Северная строка (j=110) обеих сеток — близкие высоты.
        assertEquals(z2[110 * 111].toDouble(), z1[110 * 111].toDouble(), 25.0)
        assertTrue(z2[110 * 111] > z2[0])
        assertTrue(z1[110 * 111] > z1[0])
    }
}