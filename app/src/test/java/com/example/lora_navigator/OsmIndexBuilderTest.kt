package com.example.lora_navigator

import com.example.loranav.maps.OsmIndexBuilder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Фаза 7: юнит-тесты билдера osm_index.json.
 * Чистый JVM (org.json из testImplementation) — НИКАКИХ Android-классов.
 */
class OsmIndexBuilderTest {

    private val lat0 = 47.488
    private val lon0 = 40.081
    private val sizeKm = 3.0 // → grid 12×12 бакетов по 250 м

    private fun way(
        id: Long,
        tags: JSONObject,
        points: List<Pair<Double, Double>>, // (lat, lon)
        closed: Boolean = false,
    ): JSONObject {
        val geom = JSONArray()
        points.forEach { (la, lo) -> geom.put(JSONObject().put("lat", la).put("lon", lo)) }
        if (closed && points.size >= 2) {
            geom.put(JSONObject().put("lat", points[0].first).put("lon", points[0].second))
        }
        return JSONObject().put("type", "way").put("id", id)
            .put("tags", tags).put("geometry", geom)
    }

    @Test
    fun `highway way lands in lines with class and width`() {
        // Дорога по центру региона: lat0, lon0 → (0,0) м → бакет(6,6) при grid=12.
        val osm = JSONObject().put("elements", JSONArray().apply {
            put(way(1L, JSONObject().put("highway", "primary"), listOf(
                Pair(lat0, lon0),
                Pair(lat0 + 0.001, lon0 + 0.001),
            )))
        })
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        assertEquals(OsmIndexBuilder.FORMAT_VERSION, idx.getInt("version"))
        assertEquals(OsmIndexBuilder.BUCKET_M, idx.getInt("bucketM"))
        assertEquals(12, idx.getInt("grid"))

        val buckets = idx.getJSONArray("buckets")
        assertTrue("бакетов больше нуля", buckets.length() > 0)
        var foundLine = false
        for (i in 0 until buckets.length()) {
            val b = buckets.getJSONObject(i)
            val lines = b.getJSONArray("lines")
            for (j in 0 until lines.length()) {
                val l = lines.getJSONObject(j)
                if (l.getString("cls") == "primary") {
                    foundLine = true
                    assertEquals(10.0, l.getDouble("w"), 0.001)
                    assertTrue(l.getJSONArray("pts").length() >= 2)
                }
            }
        }
        assertTrue("дорога primary найдена в индексе", foundLine)
    }

    @Test
    fun `building way becomes closed fill`() {
        val osm = JSONObject().put("elements", JSONArray().apply {
            put(way(2L, JSONObject().put("building", "yes"), listOf(
                Pair(lat0, lon0),
                Pair(lat0, lon0 + 0.0002),
                Pair(lat0 + 0.0002, lon0 + 0.0002),
                Pair(lat0 + 0.0002, lon0),
            ), closed = true))
        })
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        val buckets = idx.getJSONArray("buckets")
        var foundFill = false
        for (i in 0 until buckets.length()) {
            val fills = buckets.getJSONObject(i).getJSONArray("fills")
            for (j in 0 until fills.length()) {
                val f = fills.getJSONObject(j)
                if (f.getString("cls") == "building") {
                    foundFill = true
                    // Дубль замыкающей точки отброшен: 4 вершины, не 5.
                    assertEquals(4, f.getJSONArray("rings").getJSONArray(0).length())
                }
            }
        }
        assertTrue("здание найдено в заливках", foundFill)
    }

    @Test
    fun `empty elements produce empty index without crash`() {
        val osm = JSONObject().put("elements", JSONArray())
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        assertEquals(0, idx.getJSONArray("buckets").length())
    }

    @Test
    fun `missing elements array throws`() {
        var thrown = false
        try {
            OsmIndexBuilder.buildOsmIndex(JSONObject(), lat0, lon0, sizeKm)
        } catch (e: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("отсутствующий elements → IllegalArgumentException (fallback снаружи)", thrown)
    }

    @Test
    fun `place node becomes label in bucket`() {
        val node = JSONObject().put("type", "node")
            .put("lat", lat0).put("lon", lon0)
            .put("tags", JSONObject().put("name", "Хмыров").put("place", "village"))
        val osm = JSONObject().put("elements", JSONArray().put(node))
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        val buckets = idx.getJSONArray("buckets")
        var foundLabel = false
        for (i in 0 until buckets.length()) {
            val labels = buckets.getJSONObject(i).getJSONArray("labels")
            for (j in 0 until labels.length()) {
                val l = labels.getJSONObject(j)
                if (l.getString("name") == "Хмыров") {
                    foundLabel = true
                    assertEquals("village", l.getString("place"))
                }
            }
        }
        assertTrue("place-подпись найдена", foundLabel)
    }

    @Test
    fun `named highway produces street entry with geometry`() {
        // Улица с name: геометрия way в бакете (для подписи ВДОЛЬ дороги).
        val tags = JSONObject().put("highway", "primary").put("name", "ул. Ленина")
        val osm = JSONObject().put("elements", JSONArray().apply {
            put(way(10L, tags, listOf(
                Pair(lat0, lon0),
                Pair(lat0 + 0.001, lon0 + 0.001),
            )))
        })
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        val buckets = idx.getJSONArray("buckets")
        var found = false
        for (i in 0 until buckets.length()) {
            val b = buckets.getJSONObject(i)
            if (!b.has("streets")) continue
            val arr = b.getJSONArray("streets")
            for (j in 0 until arr.length()) {
                val s = arr.getJSONObject(j)
                if (s.getString("n") == "ул. Ленина") {
                    found = true
                    assertEquals("primary", s.getString("cls"))
                    assertEquals(10.0, s.getDouble("w"), 0.001)
                    // Геометрия: ≥2 точки [[x,y],…] в локальных метрах.
                    val p = s.getJSONArray("p")
                    assertTrue(p.length() >= 2)
                    assertTrue(p.getJSONArray(0).length() == 2)
                }
            }
        }
        assertTrue("улица с геометрией найдена в бакете", found)
    }

    @Test
    fun `building never produces street or addr keys`() {
        // Решение пользователя: дома не подписываем вообще.
        val osm = JSONObject().put("elements", JSONArray().apply {
            put(way(11L, JSONObject().put("building", "yes")
                .put("addr:housenumber", "12"), listOf(
                Pair(lat0, lon0),
                Pair(lat0, lon0 + 0.0002),
                Pair(lat0 + 0.0002, lon0 + 0.0002),
            ), closed = false))
        })
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        val buckets = idx.getJSONArray("buckets")
        for (i in 0 until buckets.length()) {
            val b = buckets.getJSONObject(i)
            assertTrue("building: нет addr", !b.has("addr"))
            assertTrue("building: нет streets", !b.has("streets"))
        }
    }

    @Test
    fun `highway without name produces no streets key`() {
        val osm = JSONObject().put("elements", JSONArray().apply {
            put(way(12L, JSONObject().put("highway", "residential"), listOf(
                Pair(lat0, lon0),
                Pair(lat0 + 0.001, lon0),
            )))
        })
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        val buckets = idx.getJSONArray("buckets")
        for (i in 0 until buckets.length()) {
            assertTrue("безымянная дорога: нет streets",
                !buckets.getJSONObject(i).has("streets"))
        }
    }

    @Test
    fun `geometry crossing bucket border is duplicated to both buckets`() {
        // Линия от (-100м, 0) до (+100м, 0) пересекает границу bx=6|bx=7 при y=0.
        val kx = OsmIndexBuilder.mPerDegLon(lat0)
        val dLat = 0.0
        val dLon1 = -100.0 / kx
        val dLon2 = 100.0 / kx
        val osm = JSONObject().put("elements", JSONArray().apply {
            put(way(3L, JSONObject().put("highway", "residential"), listOf(
                Pair(lat0 + dLat, lon0 + dLon1),
                Pair(lat0 + dLat, lon0 + dLon2),
            )))
        })
        val idx = OsmIndexBuilder.buildOsmIndex(osm, lat0, lon0, sizeKm)
        val buckets = idx.getJSONArray("buckets")
        var count = 0
        for (i in 0 until buckets.length()) {
            val lines = buckets.getJSONObject(i).getJSONArray("lines")
            count += lines.length()
        }
        assertEquals("линия продублирована в 2 бакета", 2, count)
    }

    @Test
    fun `highway class mapping matches spec table`() {
        assertEquals("motorway", OsmIndexBuilder.highwayClass(JSONObject().put("highway", "motorway")))
        assertEquals("motorway", OsmIndexBuilder.highwayClass(JSONObject().put("highway", "trunk")))
        assertEquals("primary", OsmIndexBuilder.highwayClass(JSONObject().put("highway", "primary")))
        assertEquals("secondary", OsmIndexBuilder.highwayClass(JSONObject().put("highway", "secondary")))
        assertEquals("secondary", OsmIndexBuilder.highwayClass(JSONObject().put("highway", "tertiary")))
        assertEquals("residential", OsmIndexBuilder.highwayClass(JSONObject().put("highway", "residential")))
        assertNull(OsmIndexBuilder.highwayClass(JSONObject().put("building", "yes")))
        assertNull(OsmIndexBuilder.highwayClass(JSONObject()))
    }

    @Test
    fun `fill class priority water over wood`() {
        val tags = JSONObject().put("natural", "wood").put("landuse", "reservoir")
        assertEquals("water", OsmIndexBuilder.fillClass(tags))
    }

    @Test
    fun `projection converts degrees to local meters`() {
        val xy = OsmIndexBuilder.latLonToXY(lat0, lon0 + 0.001, lat0, lon0)
        // 0.001° долготы на 47.488°: 111320·cos(47.488°)·0.001 ≈ 75.2 м востока.
        assertEquals(75.2, xy[0], 1.0)
        assertEquals(0.0, xy[1], 0.001)
        val xyN = OsmIndexBuilder.latLonToXY(lat0 + 0.001, lon0, lat0, lon0)
        // 0.001° широты ≈ 110.5 м на север.
        assertEquals(110.5, xyN[1], 1.0)
    }

    @Test
    fun `string overload parses json text`() {
        val text = """{"elements":[]}"""
        val idx = OsmIndexBuilder.buildOsmIndex(text, lat0, lon0, sizeKm)
        assertNotNull(idx)
        assertEquals(0, idx.getJSONArray("buckets").length())
    }
}