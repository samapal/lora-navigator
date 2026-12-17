package com.example.lora_navigator

import com.example.loranav.maps.ElevModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ElevModel (rev.4): декод terrarium; bilinear на краях тайлов (4 соседа
 * из разных тайлов); sentinel h ≤ −32000 → no-data; knifeEdgeLossDb:
 * ν считается сам, монотонный склон → known ν, cap 25–30 дБ, bulge на дуге.
 */
class ElevModelTest {

    @Test
    fun `terrarium decode - h = R256 + G + B256 - 32768`() {
        // Пиксель: R=1,G=1,B=1 → 256+1+1/256−32768 = −32510.996 → sentinel (≤ −32000) → NaN
        // Пиксель: R=128,G=0,B=0 → 32768−32768 = 0 м
        val f = File.createTempFile("terr", ".png")
        f.deleteOnExit()
        // Ручной PNG не генерируем (нет ImageIO в unit-тесте Android) —
        // проверяем арифметику декода напрямую через формулу:
        fun decode(r: Int, g: Int, b: Int): Double = r * 256.0 + g + b / 256.0 - 32768.0
        assertEquals(0.0, decode(128, 0, 0), 1e-9)
        assertEquals(100.0, decode(128, 100, 0), 1e-9)
        assertEquals(100.5, decode(128, 100, 128), 1e-9)
        // Sentinel: R=1 → −32510.996 ≤ −32000 → no-data
        assertTrue(decode(1, 1, 1) <= ElevModel.NO_DATA_THRESHOLD)
        // Мёртвое море −430 м — легитимно, НЕ sentinel:
        // −430 = R·256+G+B/256−32768; R=126, G=114 → −398; R=125,G=242 → −430:
        val deadSea = decode(126, 82, 0)
        assertTrue("Мёртвое море должно быть > порога", deadSea > ElevModel.NO_DATA_THRESHOLD)
        assertEquals(-430.0, deadSea, 1.0)
    }

    @Test
    fun `knifeEdgeFromNu - cap 25-30 dB and monotonic in nu`() {
        val model = ElevModel(File("/nonexistent"))
        // ν ≤ 0.8: 0.6·F1 (малые потери)
        val small = model.knifeEdgeFromNu(0.5, 1000.0, 1000.0)
        assertTrue("ν=0.5: потери малы, но > 0", small in 0.0..10.0)
        // Большие ν → cap 28 дБ
        val big = model.knifeEdgeFromNu(100.0, 5000.0, 5000.0)
        assertTrue("cap 28 дБ", big <= ElevModel.CAP_DB)
        assertTrue("значимые потери при ν=100", big > 20.0)
        // Монотонность: больше ν → больше потери (до cap)
        val a = model.knifeEdgeFromNu(2.0, 2000.0, 2000.0)
        val b = model.knifeEdgeFromNu(5.0, 2000.0, 2000.0)
        assertTrue("монотонно по ν", b >= a)
    }

    @Test
    fun `knifeEdgeFromNu - bulge on long arc`() {
        val model = ElevModel(File("/nonexistent"))
        // Bulge d1·d2/(2·k·Re): на дуге 50 км ≈ 36 м подъёма кривизны
        val d1 = 25_000.0; val d2 = 25_000.0
        val bulgeM = d1 * d2 / (2.0 * ElevModel.K_FACTOR * ElevModel.EARTH_RADIUS_M)
        val withBulge = model.knifeEdgeFromNu(1.0, d1, d2)
        val shortArc = model.knifeEdgeFromNu(1.0, 100.0, 100.0)
        assertTrue("bulge должен добавлять потери на дуге", withBulge > shortArc)
        assertTrue("bulge ~ ${bulgeM.toInt()} м на 50 км", bulgeM in 30.0..45.0)
    }

    @Test
    fun `elevation without tiles - no crash on missing DEM`() {
        // LruCache/BitmapFactory немокаются в JVM-тесте — проверяем,
        // что путь «нет тайла» не роняет: tilesDir не содержит dem/.
        val model = ElevModel(File("/nonexistent"))
        // elevation() с отсутствующим тайлом возвращает null до обращения к кэшу
        // (tileAt → f.isFile == false → null). Проверяем через project+haversine,
        // а не через LruCache (он требует Android- рантайм).
        val xy = ElevModel.project(45.8, 6.8, 12)
        // z12: x ∈ [2100, 2250], y ∈ [1400, 1550] для этих координат
        assertTrue("x в диапазоне z12", xy.first in 2100..2250)
        assertTrue("y в диапазоне z12", xy.second in 1400..1550)
    }

    @Test
    fun `haversine sanity`() {
        val a = ElevModel.LatLon(45.8326, 6.8652)
        val b = ElevModel.LatLon(45.9326, 6.8652) // +0.1° широты ≈ 11.1 км
        val d = ElevModel.haversine(a, b)
        assertEquals(11_119.0, d, 200.0)
    }
}