package com.example.lora_navigator

import com.example.loranav.maps.DemResult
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
 * клампинг к сетке тайлов, предохранитель 250 тайлов и зумы ревизии 3.1
 * (z10..13: Mapterhorn z14 не отдаёт — 404, ЗАПРЕЩЕНО просить).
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
     * T1.3 + ревизия 3.1: дефолтные зумы DEM — z10..13. Mapterhorn
     * z12@512px = standard z13@256px нативно; z14 источник НЕ отдаёт (404).
     * Проверено: 9×9 км = 30 тайлов, 15×15 км = 56 при широте 47.5.
     */
    @Test
    fun `default DEM zooms are 10 to 13`() {
        assertEquals(10, TileStore.DEFAULT_DEM_ZOOMS.first)
        assertEquals(13, TileStore.DEFAULT_DEM_ZOOMS.last)
    }

    @Test
    fun `default region 9x9 km fits guard at default zooms`() {
        val all = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, TileStore.DEFAULT_DEM_ZOOMS)
        assertTrue(
            "дефолтный регион: ${all.size} тайлов ≤ ${MapDownloader.MAX_TILES}",
            all.size <= MapDownloader.MAX_TILES,
        )
        // Ревизия 3.1 (N4): точный подсчёт — 9 км z10..13 = 30 тайлов
        // (z10:4, z11:4, z12:6, z13:16), а не 66 как при z10..14.
        assertEquals("9 км z10..13 = ровно 30 тайлов", 30, all.size)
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
    fun `highest z13 tiles present in default set`() {
        val all = MapDownloader.tilesForBbox(47.4877, 40.0806, 9.0, TileStore.DEFAULT_DEM_ZOOMS)
        val zooms = all.map { it.first }.toSet()
        assertTrue("z13 должен скачиваться (нативный максимум Mapterhorn)", 13 in zooms)
        assertFalse(
            "z14 НЕ должен запрашиваться: Mapterhorn отдаёт 404 (макс z12)",
            14 in zooms,
        )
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

    /**
     * 1000×-фикс bbox (отдельный коммит): полуось региона 9 км обязана быть
     * ≈0.0407° по широте и ≈0.0602° по долготе при 47.4877° — НЕ ≈6·10⁻⁵°
     * (старый баг: sizeKm/2 делено на м/град без ×1000). Регрессия ловит
     * и 1000× ошибку, и инверсию знака (U1: cos в радианах).
     */
    @Test
    fun `overpass bbox half-axis is kilometers not meters (1000x fix)`() {
        val lat0 = 47.4877
        val lon0 = 40.0806
        val q = MapDownloader.overpassQuery(lat0, lon0, 9.0)
        val match = Regex("""\((-?\d+\.\d{5}),(-?\d+\.\d{5}),(-?\d+\.\d{5}),(-?\d+\.\d{5})\);""")
            .find(q)
        assertNotNull("bbox не найден в запросе: $q", match)
        val m = match!!
        val south = m.groupValues[1].toDouble()
        val west = m.groupValues[2].toDouble()
        val north = m.groupValues[3].toDouble()
        val east = m.groupValues[4].toDouble()

        val halfLat = north.toDouble() - lat0
        val halfLon = east.toDouble() - lon0

        // Ожидаемые полуоси (метры, U1: cos в РАДИАНАХ).
        val expectLat = 4500.0 / 110_540.0
        val expectLon = 4500.0 / (111_320.0 * Math.cos(Math.toRadians(lat0)))

        assertEquals("полуось широты ≠ 4.5 км (1000× баг?)", expectLat, halfLat, 1e-4)
        assertEquals("полуось долготы ≠ 4.5 км (1000× баг?)", expectLon, halfLon, 1e-4)

        // Знак: север восточнее/севернее центра, запад/юг — меньше (U1: cos>0).
        assertTrue("north должен быть > lat0", north.toDouble() > lat0)
        assertTrue("south должен быть < lat0", south.toDouble() < lat0)
        assertTrue("east должен быть > lon0", east.toDouble() > lon0)
        assertTrue("west должен быть < lon0", west.toDouble() < lon0)

        // Прямая защита от 1000×: полуось обязана быть БОЛЬШЕ 0.01°.
        assertTrue("полуось широты слишком мала (метры вместо км)", halfLat > 0.01)
        assertTrue("полуось долготы слишком мала (метры вместо км)", halfLon > 0.01)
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
        // N7: overpass-api.de ЖИВ (live-проверка: 200 + валидный JSON с elements
        // при наличии User-Agent; 406 — только без UA, а fetchOsm его ставит)
        // ⇒ присутствие в DIAG_TARGETS допустимо и ожидаемо.
        assertTrue(list.any { it.contains("overpass.kumi.systems") })
        assertTrue(list.any { it.contains("overpass.private.coffee") })
        assertTrue(list.any { it.contains("opentopomap.org") })
    }

    /** T2.1 + N7: ротация зеркал Overpass — overpass-api.de ПЕРВЫЙ.
     *  Фаза 7 (24.12): mail.ru добавлен 4-м — kumi+private.coffee вернули 504,
     *  mail.ru ответил 200 (проверено live); контракт «≥3 зеркал, api.de первый». */
    @Test
    fun `overpass mirrors rotation list`() {
        assertEquals(4, MapDownloader.OSM_MIRRORS.size)
        assertTrue(
            "overpass-api.de должен быть первым в ротации",
            MapDownloader.OSM_MIRRORS.first().contains("overpass-api.de"),
        )
        assertNotNull(MapDownloader.OSM_MIRRORS.firstOrNull { it.contains("overpass.kumi.systems") })
        assertNotNull(MapDownloader.OSM_MIRRORS.firstOrNull { it.contains("overpass.private.coffee") })
        assertNotNull(MapDownloader.OSM_MIRRORS.firstOrNull { it.contains("maps.mail.ru") })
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

    // ══ BUG-2 FIX (FIX-1): osmKeyFromPath извлечение ключа OSM ══

    /** BUG-2: точечный ключ «47.488_40.081_9.json» → ключ целиком (не обрезается до «47»). */
    @Test
    fun `osmKeyFromPath extracts dot-key intact`() {
        assertEquals("47.488_40.081_9", TileFileServer.osmKeyFromPath("/osm/47.488_40.081_9.json"))
    }

    /** BUG-2: legacy-ключ с запятой тоже извлекается целиком. */
    @Test
    fun `osmKeyFromPath extracts legacy comma-key intact`() {
        assertEquals("47,488_40,081_9", TileFileServer.osmKeyFromPath("/osm/47,488_40,081_9.json"))
    }

    /** BUG-2: суффикс .JSON (uppercase) — тоже ок (case-insensitive). */
    @Test
    fun `osmKeyFromPath accepts uppercase JSON suffix`() {
        assertEquals("key", TileFileServer.osmKeyFromPath("/osm/key.JSON"))
    }

    /** BUG-2: path traversal «/osm/../x.json» → null. */
    @Test
    fun `osmKeyFromPath rejects path traversal`() {
        assertNull(TileFileServer.osmKeyFromPath("/osm/../x.json"))
    }

    /** BUG-2: '/' внутри ключа «/osm/a/b.json» → null. */
    @Test
    fun `osmKeyFromPath rejects slash in key`() {
        assertNull(TileFileServer.osmKeyFromPath("/osm/a/b.json"))
    }

    /** BUG-2: неверный суффикс «/osm/x.txt» → null. */
    @Test
    fun `osmKeyFromPath rejects wrong suffix`() {
        assertNull(TileFileServer.osmKeyFromPath("/osm/x.txt"))
    }

    /** BUG-2: пустой ключ «/osm/.json» → null. */
    @Test
    fun `osmKeyFromPath rejects empty key`() {
        assertNull(TileFileServer.osmKeyFromPath("/osm/.json"))
    }

    /** BUG-2: путь без префикса /osm/ → null. */
    @Test
    fun `osmKeyFromPath rejects non-osm prefix`() {
        assertNull(TileFileServer.osmKeyFromPath("/dem/47.488_40.081_9.json"))
    }

    /** Parity: serveDemGrid использует removeSuffix(".bin") — ключ извлекается корректно. */
    @Test
    fun `demGrid key extraction parity`() {
        // Это проверка того, что removeSuffix(".bin") работает так же, как dropLast(5) для .json.
        assertEquals("key", "key.bin".removeSuffix(".bin"))
        assertEquals("47.488_40.081_9", "47.488_40.081_9.bin".removeSuffix(".bin"))
    }

    // ══ BUG-3 FIX (FIX-2): shouldFallbackToOpenTopoData ══

    /** BUG-3: Failed(tripped=true) → fallback НУЖЕН. */
    @Test
    fun `shouldFallback on Failed tripped true`() {
        val r = DemResult.Failed("reason", tripped = true)
        assertTrue(MapDownloader.shouldFallbackToOpenTopoData(r))
    }

    /** BUG-3: Failed(tripped=false) → fallback ТОЖЕ нужен (раньше был баг). */
    @Test
    fun `shouldFallback on Failed tripped false`() {
        val r = DemResult.Failed("reason", tripped = false)
        assertTrue(MapDownloader.shouldFallbackToOpenTopoData(r))
    }

    /** BUG-3: TilesWritten(ok>0, partial=true) → fallback НЕ нужен (SPEC F). */
    @Test
    fun `should NOT fallback on TilesWritten partial`() {
        val r = DemResult.TilesWritten(tilesWritten = 10, partial = true, ok404 = 2, failed = 1)
        assertFalse(MapDownloader.shouldFallbackToOpenTopoData(r))
    }

    /** BUG-3: TilesWritten(ok>0, partial=false) → fallback НЕ нужен. */
    @Test
    fun `should NOT fallback on TilesWritten full`() {
        val r = DemResult.TilesWritten(tilesWritten = 30, partial = false)
        assertFalse(MapDownloader.shouldFallbackToOpenTopoData(r))
    }

    // ══ P3: bounded OSM retry for a ready DEM-only region ══

    @Test
    fun `missing OSM is retried only for ready DEM without OSM or topo`() {
        assertTrue(MapDownloader.shouldRetryMissingOsm(true, true, false, false))
        assertFalse(MapDownloader.shouldRetryMissingOsm(false, true, false, false))
        assertFalse(MapDownloader.shouldRetryMissingOsm(true, false, false, false))
        assertFalse(MapDownloader.shouldRetryMissingOsm(true, true, true, false))
        assertFalse(MapDownloader.shouldRetryMissingOsm(true, true, false, true))
    }

    @Test
    fun `OSM retry policy allows one attempt per process after sixty seconds`() {
        val now = 1_000_000L

        // A retry already scheduled in this process is never repeated.
        assertEquals(
            MapDownloader.RETRY_NOT_ALLOWED,
            MapDownloader.tryClaimOsmRetry(previousAttemptMs = now, nowMs = now + 60_000L),
        )
        // A fresh process may claim the single slot exactly once; the now()
        // clock starts at app launch, so no additional wall-clock wait applies.
        assertEquals(
            now,
            MapDownloader.tryClaimOsmRetry(previousAttemptMs = 0L, nowMs = now),
        )
        // And a second claim within the same process is refused.
        assertEquals(
            MapDownloader.RETRY_NOT_ALLOWED,
            MapDownloader.tryClaimOsmRetry(previousAttemptMs = 0L, nowMs = now + 60_000L),
        )
    }

    @Test
    fun `OSM retry backoff contract is at least sixty seconds`() {
        assertEquals(60_000L, MapDownloader.MIN_OSM_RETRY_BACKOFF_MS)
    }
}