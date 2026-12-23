package com.example.lora_navigator

import com.example.loranav.maps.MapDownloader
import com.example.loranav.maps.TileFileServer
import com.example.loranav.maps.TileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * MapDownloader (Block 05): сетка Terrarium-тайлов по bbox (Web Mercator),
 * клампинг к сетке тайлов, предохранитель 250 тайлов и зумы T1.3 (z10..14).
 * Сеть не поднимается — проверяется чистая логика tilesForBbox/overpassQuery.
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
    }

    /**
     * T1.3: дефолтные зумы DEM — z10..14. Проверено по ТЗ: 9×9 км = 66 тайлов,
     * 15×15 км = 156 при широте 47.5 — укладывается в MAX_TILES = 250.
     */
    @Test
    fun `default DEM zooms are 10 to 14`() {
        assertEquals(10, TileStore.DEFAULT_DEM_ZOOMS.first)
        assertEquals(14, TileStore.DEFAULT_DEM_ZOOMS.last)
    }

    @Test
    fun `default region 9x9 km fits guard at default zooms`() {
        val all = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, TileStore.DEFAULT_DEM_ZOOMS)
        assertTrue(
            "дефолтный регион: ${all.size} тайлов ≤ ${MapDownloader.MAX_TILES}",
            all.size <= MapDownloader.MAX_TILES,
        )
        assertTrue("ожидалось ≈66 тайлов, получено ${all.size}", all.size in 40..120)
    }

    @Test
    fun `15x15 km fits guard at default zooms`() {
        val all = MapDownloader.tilesForBbox(47.4877, 40.0806, 15.0, TileStore.DEFAULT_DEM_ZOOMS)
        assertTrue(
            "15×15 км: ${all.size} тайлов ≤ ${MapDownloader.MAX_TILES}",
            all.size <= MapDownloader.MAX_TILES,
        )
    }

    @Test
    fun `highest z14 tiles present in default set`() {
        val all = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, TileStore.DEFAULT_DEM_ZOOMS)
        val zooms = all.map { it.first }.toSet()
        assertTrue("z14 должен скачиваться (иначе «DEM ПУСТ» при pageZoom ≥1.3)", 14 in zooms)
        assertTrue("z13 должен скачиваться", 13 in zooms)
    }

    @Test
    fun `default region constants - Novocherkassk`() {
        assertEquals(47.4877, MapDownloader.DEFAULT_LAT, 1e-9)
        assertEquals(40.0806, MapDownloader.DEFAULT_LON, 1e-9)
        assertEquals(9.0, MapDownloader.DEFAULT_SIZE_KM, 1e-9)
    }

    /**
     * T1.2: ключ региона.locale-независим. На ru-локали String.format без
     * Locale.ROOT давал «47,488_40,081_9» — другой ключ для того же квадрата.
     */
    @Test
    fun `region key is locale independent`() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ru", "RU"))
            val key = TileStore.Region.makeKey(47.4877, 40.0806, 9.0)
            assertTrue("ключ не должен содержать запятую: $key", !key.contains(','))
            assertTrue("ключ: $key", key.startsWith("47.488_40.081_9"))
        } finally {
            Locale.setDefault(prev)
        }
    }

    /** T1.2 миграция: старый «запятный» ключ нормализуется к точечному. */
    @Test
    fun `legacy comma key normalizes to dot key`() {
        assertEquals("47.488_40.081_9", TileStore.Region.normalizeKey("47,488_40,081_9"))
        assertEquals("47.488_40.081_9", TileStore.Region.normalizeKey("47.488_40.081_9"))
    }

    /**
     * T0.1: Overpass-запрос — все фильтры в скобках. Запрос без скобок
     * (way"building") давал Overpass 400.
     */
    @Test
    fun `overpass query uses bracketed selectors only`() {
        val q = MapDownloader.overpassQuery(47.4877, 40.0806, 9.0)
        assertTrue("должен быть way[\"building\"]", q.contains("way[\"building\"]"))
        assertTrue("должен быть relation[\"landuse\"=\"forest\"]", q.contains("relation[\"landuse\"=\"forest\"]"))
        assertTrue("должен быть node[\"place\"]", q.contains("node[\"place\"]"))
        assertTrue("должен быть way[\"natural\"~", q.contains("way[\"natural\"~"))
        // Никаких селекторов БЕЗ скобок: «way"building»» (Overpass вернул бы 400).
        // Ищем именно имя типа сразу с кавычкой — т.е. отсутствие «[» после way/node/relation.
        val withoutBracketed = q.replace(Regex("""(way|node|relation)\["""), "")
        assertFalse(
            "селектор без скобок в запросе: $withoutBracketed",
            Regex("""(^|[^\w])(way|node|relation)""").containsMatchIn(withoutBracketed),
        )
        // bbox в формате south,west,north,east с 5 знаками (в круглых скобках селектора)
        assertTrue("bbox: $q", Regex("""\(-?\d+\.\d{5},-?\d+\.\d{5},-?\d+\.\d{5},-?\d+\.\d{5}\);""").containsMatchIn(q))
    }

    /** T0.3/T2.1: MIME-контракт всех трёх маршрутов локального сервера. */
    @Test
    fun `tile server content types for dem osm topo`() {
        assertEquals("image/png", TileFileServer.tileContentType("/dem/k/12/2503/1266.png"))
        assertEquals("image/png", TileFileServer.contentType("/dem/k/12/2503/1266.png"))
        assertEquals("application/json", TileFileServer.contentType("/osm/k.json"))
        assertEquals("image/png", TileFileServer.contentType("/topo/k/12/2503/1266.png"))
        assertNull("чужой путь — 404", TileFileServer.contentType("/etc/passwd"))
        assertNull("path traversal — 404", TileFileServer.contentType("/osm/../../x.json"))
        assertNull("не png в /topo/ — 404", TileFileServer.contentType("/topo/k/12/2503/1266.jpg"))
    }

    /** T0.2: список диагностических эндпоинтов содержит только доступные источники. */
    @Test
    fun `diagnostics targets cover all sources`() {
        val list = MapDownloader.DIAG_TARGETS
        assertTrue(list.isNotEmpty())
        assertFalse("AWS Terrarium DEM недоступен из текущей сети", list.any { it.contains("s3.amazonaws.com/elevation-tiles-prod") })
        assertFalse("AWS Terrarium DEM недоступен из текущей сети", list.any { it.contains("elevation-tiles-prod.s3.amazonaws.com") })
        assertFalse("overpass-api.de отвечает 406 для этого клиента", list.any { it.contains("overpass-api.de") })
        assertTrue(list.any { it.contains("overpass.kumi.systems") })
        assertTrue(list.any { it.contains("overpass.private.coffee") })
        assertTrue(list.any { it.contains("opentopomap.org") })
    }

    /** T2.1: ротация зеркал Overpass — только доступные зеркала. */
    @Test
    fun `overpass mirrors rotation list`() {
        assertEquals(2, MapDownloader.OSM_MIRRORS.size)
        assertNotNull(MapDownloader.OSM_MIRRORS.firstOrNull { it.contains("overpass.kumi.systems") })
        assertNotNull(MapDownloader.OSM_MIRRORS.firstOrNull { it.contains("overpass.private.coffee") })
    }

    // ══ D1: правило покрытия региона (parity с regionCovers в bridge.js) ══

    /** Точка в центре региона 9×9 км — покрывается. */
    @Test
    fun `point at region center is covered`() {
        assertTrue(
            MapDownloader.regionCovers(47.4877, 40.0806, 9.0, 47.4877, 40.0806),
        )
    }

    /**
     * Критерий F: точка на границе региона с допуском 1 км — ПОКРЫВАЕТСЯ.
     * 9×9 км: половина стороны ≈ 0.0407° по широте; допуск (sizeKm/2+1)/110.54
     * строго больше половины стороны — значит точка на границе внутри.
     */
    @Test
    fun `point at boundary within 1 km tolerance is covered`() {
        val halfSideLat = 9.0 / 2.0 / 110.54
        val tolLat = (9.0 / 2.0 + 1.0) / 110.54
        assertTrue("допуск должен превышать половину стороны", tolLat > halfSideLat)
        assertTrue(
            "точка на границе (±1 км) должна покрываться",
            MapDownloader.regionCovers(47.4877, 40.0806, 9.0, 47.4877 + halfSideLat + 0.005, 40.0806),
        )
    }

    /**
     * Критерий F: точка в 10 км за границей — НЕ покрывается (никакой
     * молчаливой подмены чужим регионом; старый порог «0.25° по центру» это
     * пропускал: 10 км ≈ 0.09° < 0.25°).
     */
    @Test
    fun `point 10 km beyond boundary is NOT covered`() {
        val halfSideLat = 9.0 / 2.0 / 110.54
        assertFalse(
            "10 км за границей по широте не должны покрываться",
            MapDownloader.regionCovers(47.4877, 40.0806, 9.0, 47.4877 + halfSideLat + 10.0 / 110.54, 40.0806),
        )
        val mLon = 111.32 * Math.cos(Math.toRadians(47.4877))
        val halfSideLon = 9.0 / 2.0 / mLon
        assertFalse(
            "10 км за границей по долготе не должны покрываться",
            MapDownloader.regionCovers(47.4877, 40.0806, 9.0, 47.4877, 40.0806 + halfSideLon + 10.0 / mLon),
        )
    }

    /** D1: старого порога «0.25° по центру» больше нет — точка в ~20 км
     *  от центра региона 9×9 км вне покрытия. */
    @Test
    fun `old center-threshold behavior is gone`() {
        assertFalse(
            MapDownloader.regionCovers(47.4877, 40.0806, 9.0, 47.4877 + 0.18, 40.0806),
        )
    }

    /** D1: допуск по долготе сжимается с широтой (111.32·cos(lat)). */
    @Test
    fun `longitude tolerance shrinks with latitude`() {
        val m60 = 111.32 * Math.cos(Math.toRadians(60.0))
        val dLon60 = (9.0 / 2.0 + 1.0) / m60
        assertTrue(
            MapDownloader.regionCovers(60.0, 40.0, 9.0, 60.0, 40.0 + dLon60 - 1e-9),
        )
        assertFalse(
            MapDownloader.regionCovers(60.0, 40.0, 9.0, 60.0, 40.0 + dLon60 + 1e-4),
        )
    }

    /**
     * C1: контракт размера региона для regionsJson — ключ детерминирован
     * (тот же квадрат = тот же каталог = тот же sizeBytes), HOME_KEY защищён.
     */
    @Test
    fun `region size key contract for sizeBytes`() {
        assertEquals(TileStore.HOME_KEY, "home")
        assertEquals(
            TileStore.Region.makeKey(47.4877, 40.0806, 9.0),
            TileStore.Region.makeKey(47.4877, 40.0806, 9.0),
        )
    }

    /**
     * R1 (регрессия): теги задачи докачки ОБЯЗАНЫ включать TAG_PUBLIC.
     *
     * По этому тегу MainActivity.observeMapsWork() подписан на прогресс
     * (getWorkInfosByTagFlow) и читает activeDownloads(). Если задача
     * помечена только приватным TAG («MapDownloader») + тегом региона —
     * для Activity она невидима: «прогресс: 0%» навеки, «регионов нет», C2 мёртв.
     */
    @Test
    fun `tagsFor includes TAG_PUBLIC and region tag`() {
        val key = "47.487_40.080_9"
        val tags = MapDownloader.tagsFor(key)
        assertTrue(
            "tagsFor($key) = $tags должен содержать TAG_PUBLIC", MapDownloader.TAG_PUBLIC in tags,
        )
        assertTrue(
            "tagsFor($key) = $tags должен содержать ${MapDownloader.REGION_TAG_PREFIX}$key",
            MapDownloader.regionTag(key) in tags,
        )
    }

    /**
     * R1: TAG_PUBLIC / REGION_TAG_PREFIX — стабильный публичный контракт;
     * смена значений ломает наблюдатель прогресса и список регионов.
     */
    @Test
    fun `TAG_PUBLIC is the stable public contract`() {
        assertEquals("map_download", MapDownloader.TAG_PUBLIC)
        assertEquals("map_region_", MapDownloader.REGION_TAG_PREFIX)
    }
}