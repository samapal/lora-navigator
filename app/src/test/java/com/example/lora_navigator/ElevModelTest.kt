package com.example.lora_navigator

import com.example.loranav.maps.ElevModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ElevModel (перенос из offline-maps + адаптация под Block 05):
 * декод terrarium; sentinel h ≤ −32000 → no-data; project/haversine;
 * отсутствие DEM-тайлов не роняет (PNG-хранилище dem/{z}/{x}/{y}.png).
 */
class ElevModelTest {

    @Test
    fun `terrarium decode - h = R256 + G + B256 - 32768`() {
        // Пиксель: R=128,G=0,B=0 → 32768−32768 = 0 м
        fun decode(r: Int, g: Int, b: Int): Double = r * 256.0 + g + b / 256.0 - 32768.0
        assertEquals(0.0, decode(128, 0, 0), 1e-9)
        assertEquals(100.0, decode(128, 100, 0), 1e-9)
        assertEquals(100.5, decode(128, 100, 128), 1e-9)
        // Sentinel: R=1 → −32510.996 ≤ −32000 → no-data
        assertTrue(decode(1, 1, 1) <= ElevModel.NO_DATA_THRESHOLD)
        // Мёртвое море −430 м — легитимно, НЕ sentinel:
        val deadSea = decode(126, 82, 0)
        assertTrue("Мёртвое море должно быть > порога", deadSea > ElevModel.NO_DATA_THRESHOLD)
        assertEquals(-430.0, deadSea, 1.0)
    }

    @Test
    fun `elevation without tiles - no crash on missing DEM`() {
        // tilesDir не содержит dem/ — путь «нет тайла» не роняет.
        val model = ElevModel(File("/nonexistent"))
        val e = model.elevation(47.4877, 40.0806)
        // bilinear с no-data соседями: NaN + lowConfidence, без исключения
        if (e != null) {
            assertTrue("no-data помечен lowConfidence", e.lowConfidence || e.meters.isNaN())
        }
    }

    @Test
    fun `project - Novocherkassk z12 within tile grid`() {
        // Новочеркасск 47.4877, 40.0806 в z12
        val (x, y) = ElevModel.project(47.4877, 40.0806, 12)
        val n = 1 shl 12
        assertTrue("x в диапазоне", x in 0 until n)
        assertTrue("y в диапазоне", y in 0 until n)
    }

    @Test
    fun `haversine sanity`() {
        val a = ElevModel.LatLon(45.8326, 6.8652)
        val b = ElevModel.LatLon(45.9326, 6.8652) // +0.1° широты ≈ 11.1 км
        val d = ElevModel.haversine(a, b)
        assertEquals(11_119.0, d, 200.0)
    }

    @Test
    fun `K5 TileKey equality - data class enables LruCache hits`() {
        // K5 фикс: TileKey → data class (equals/hashCode) → LruCache попадает.
        //
        // Валидный JVM-тест: проверить что два TileKey с одинаковыми параметрами равны
        // и имеют одинаковый hashCode. ДО data class: identity comparison → НЕ равны.
        // ПОСЛЕ data class: structural comparison → равны → LruCache работает.
        //
        // Примечание: android.util.LruCache в JVM-тестах — СТАБ (get()→null, put()→no-op),
        // поэтому поведенческий тест на decoder-count невалиден. Проверяем только equality.

        val key1 = ElevModel.TileKey(13, 5008, 2864)
        val key2 = ElevModel.TileKey(13, 5008, 2864)
        val key3 = ElevModel.TileKey(12, 2504, 1432)

        // Одинаковые ключи должны быть равны
        assertEquals("TileKey(13,5008,2864) должен быть равен себе", key1, key2)
        assertEquals("hashCode должен совпадать", key1.hashCode(), key2.hashCode())

        // Разные ключи не должны быть равны
        assertTrue("Разные TileKey не должны быть равны", key1 != key3)
    }
}