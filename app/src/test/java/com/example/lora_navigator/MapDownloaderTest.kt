package com.example.lora_navigator

import com.example.loranav.maps.MapDownloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MapDownloader (адаптация под Block 05, Вариант B): сетка Terrarium-тайлов
 * по bbox (Web Mercator), клампинг к сетке тайлов и предохранитель 250 тайлов.
 * Сеть не поднимается — проверяется чистая логика tilesForBbox.
 */
class MapDownloaderTest {

    @Test
    fun `tilesForBbox covers Novocherkassk 9x9 km at z12`() {
        val tiles = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, 12..12)
        assertTrue("пустая сетка z12", tiles.isNotEmpty())
        assertTrue("слишком много тайлов для 9 км на z12", tiles.size < 200)
        // Все тайлы в диапазоне сетки z12
        tiles.forEach { (z, x, y) ->
            assertEquals(12, z)
            assertTrue(x in 0 until (1 shl 12))
            assertTrue(y in 0 until (1 shl 12))
        }
    }

    @Test
    fun `tilesForBbox zero zoom returns few tiles`() {
        val tiles = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, 0..0)
        assertTrue("z0 — 1–4 тайла", tiles.size in 1..4)
        tiles.forEach { (z, _, _) -> assertEquals(0, z) }
    }

    @Test
    fun `max tiles guard - 250 limit constant`() {
        // Жёсткий предохранитель: > 250 тайлов — загрузка отклоняется
        assertEquals(250, MapDownloader.MAX_TILES)
        // Дефолтный регион Новочеркасск 9×9 км, z0–12 — укладывается в предохранитель
        val all = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, 0..12)
        assertTrue(
            "дефолтный регион: ${all.size} тайлов ≤ ${MapDownloader.MAX_TILES}",
            all.size <= MapDownloader.MAX_TILES,
        )
    }

    @Test
    fun `default region constants - Novocherkassk`() {
        assertEquals(47.4877, MapDownloader.DEFAULT_LAT, 1e-9)
        assertEquals(40.0806, MapDownloader.DEFAULT_LON, 1e-9)
        assertEquals(9.0, MapDownloader.DEFAULT_SIZE_KM, 1e-9)
    }
}