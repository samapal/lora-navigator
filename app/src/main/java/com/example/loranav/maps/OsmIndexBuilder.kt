package com.example.loranav.maps

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

/**
 * Фаза 7: построение лёгкого пространственного индекса OSM из скачанного
 * osm.json (Overpass, формат «out geom»). ЧИСТЫЕ JVM-функции — без Android,
 * покрыты юнит-тестами.
 *
 * Индекс — бакеты [BUCKET_M] метров по участку sizeKm×sizeKm км
 * (3 км → 12×12 бакетов). way, пересекающий границу бакета, дублируется
 * в оба бакета (culling грубый; нахлёст на границе допустим).
 *
 * Координаты в индексе — ЛОКАЛЬНЫЕ МЕТРЫ от центра региона (x восток,
 * y север), те же единицы, что R/x/y в lora-navigator.html. Пересчёт
 * lat/lon→метры выполняется ЗДЕСЬ, один раз, — не в рантайме WebView.
 *
 * Формат выхода — docs/UNDERLAY_SPEC.md:
 *   {"version":1,"lat0":…,"lon0":…,"sizeM":…,"bucketM":250,"grid":12,
 *    "buckets":[{"bx":…,"by":…,"fills":[…],"lines":[…],"labels":[…]}]}
 */
object OsmIndexBuilder {

    /** Размер бакета, м (~250 м: 3 км → 12×12). */
    const val BUCKET_M = 250

    /** Формат индекса: bump при несовместимом изменении схемы. */
    const val FORMAT_VERSION = 1

    private const val M_PER_DEG_LAT = 110_540.0

    // ── Классификация OSM-тегов (порядок = приоритет) ──────────────────────

    /**
     * Класс линии дорог (highway) или null, если тег — не дорога.
     * Классы совпадают со стилевой таблицей UNDERLAY_SPEC.md.
     */
    fun highwayClass(tags: JSONObject): String? {
        val hw = tags.optString("highway")
        if (hw.isEmpty()) return null
        return when (hw) {
            "motorway", "trunk" -> "motorway"
            "primary" -> "primary"
            "secondary", "tertiary" -> "secondary"
            else -> "residential" // residential/unclassified/track/path/прочие
        }
    }

    /**
     * Класс заливки (water/wood/landuse/leisure/…) или null.
     * Приоритет: water → wood → scrub → bare_rock → landuse → leisure.
     */
    fun fillClass(tags: JSONObject): String? {
        val natural = tags.optString("natural")
        val landuse = tags.optString("landuse")
        val leisure = tags.optString("leisure")
        return when {
            (natural == "water" || landuse == "reservoir" || landuse == "basin") -> "water"
            natural == "wood" || landuse == "forest" -> "wood"
            natural == "scrub" || natural == "heath" || natural == "wetland" -> "scrub"
            natural == "bare_rock" || natural == "scree" || natural == "beach" -> "bare_rock"
            landuse == "residential" || landuse == "commercial" ||
                landuse == "retail" || landuse == "industrial" -> "landuse"
            leisure == "park" || leisure == "pitch" || leisure == "garden" -> "leisure"
            else -> null
        }
    }

    /**
     * Линия waterway (river/stream/canal) или null. Река — толще ручья.
     */
    fun waterwayClass(tags: JSONObject): String? {
        return when (tags.optString("waterway")) {
            "river" -> "river"
            "stream", "canal" -> "stream"
            else -> null
        }
    }

    /** Класс place-подписи или null (только node c tags.name+place). */
    fun placeClass(tags: JSONObject): String? {
        return when (tags.optString("place")) {
            "city", "town", "village", "hamlet", "suburb" -> tags.optString("place")
            else -> null
        }
    }

    // ── Проекция ────────────────────────────────────────────────────────────

    /** Метр на градус долготы на широте lat0. */
    fun mPerDegLon(lat0: Double): Double = 111_320.0 * cos(Math.toRadians(lat0))

    /** lat/lon → локальные метры от центра (x восток, y север). */
    fun latLonToXY(lat: Double, lon: Double, lat0: Double, lon0: Double): DoubleArray =
        doubleArrayOf((lon - lon0) * mPerDegLon(lat0), (lat - lat0) * M_PER_DEG_LAT)

    // ── Билд ────────────────────────────────────────────────────────────────

    private class Bucket {
        val fills = mutableListOf<JSONObject>()
        val lines = mutableListOf<JSONObject>()
        val labels = mutableListOf<JSONObject>()
        /**
         * Названия УЛИЦ (highway+name): {n, cls, w, p:[[x,y],…]} — ВСЯ
         * геометрия way, чтобы рендер мог подписывать название ВДОЛЬ дороги
         * (подпись ставится у середины экранного пути + наклон по направлению).
         * (Адреса домов НЕ пишем: карта перегружалась — решение пользователя.)
         */
        val streets = mutableListOf<JSONObject>()
    }

    /**
     * Построить osm_index из JSON, скачанного Overpass («out geom»:
     * way[].geometry=[{lat,lon}], node[].lat/lon, relation[].members).
     *
     * @throws IllegalArgumentException если [osm] не содержит массив elements.
     */
    fun buildOsmIndex(osm: JSONObject, lat0: Double, lon0: Double, sizeKm: Double): JSONObject {
        val elements = osm.optJSONArray("elements")
            ?: throw IllegalArgumentException("osm.json: нет массива elements")
        val sizeM = sizeKm * 1000.0
        val grid = maxOf(1, (sizeM / BUCKET_M).toInt())
        val buckets = HashMap<Int, Bucket>()

        fun bucketMap(idx: Int): Bucket = buckets.getOrPut(idx) { Bucket() }

        fun bucketOf(x: Double, y: Double): Int {
            // bx/by: bx=0 — запад, by=0 — юг (ключ = by*grid+bx).
            val bx = floor((x + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val by = floor((y + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            return by * grid + bx
        }

        /**
         * Название улицы С ЕЁ ГЕОМЕТРИЕЙ: рендер подписывает название ВДОЛЬ
         * дороги (подпись у середины экранного пути + наклон по направлению).
         * Улица из нескольких way: каждый way даёт свою запись; дедупликация
         * по имени — на стороне рендера (по первой попавшейся записи).
         */
        fun addStreet(pts: JSONArray, name: String, cls: String, widthM: Double) {
            if (name.isEmpty() || pts.length() < 2) return
            var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
            var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
            for (i in 0 until pts.length()) {
                val p = pts.getJSONArray(i)
                val x = p.getDouble(0); val y = p.getDouble(1)
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
            val bx0 = floor((minX + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val bx1 = floor((maxX + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val by0 = floor((minY + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val by1 = floor((maxY + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val obj = JSONObject()
                .put("n", name)
                .put("cls", cls)
                .put("w", round1(widthM))
                .put("p", pts)
            for (by in by0..by1) for (bx in bx0..bx1) {
                bucketMap(by * grid + bx).streets.add(obj)
            }
        }

        /** Дублируем geometry во ВСЕ бакеты, которых касается полилиния. */
        fun addGeometry(
            geometry: JSONArray,
            isClosed: Boolean,
            cls: String,
            widthM: Double,
            fill: Boolean,
        ) {
            val pts = JSONArray()
            var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
            var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
            for (i in 0 until geometry.length()) {
                val g = geometry.optJSONObject(i) ?: continue
                val la = g.optDouble("lat")
                val lo = g.optDouble("lon")
                if (la.isNaN() || lo.isNaN()) continue
                val xy = latLonToXY(la, lo, lat0, lon0)
                val x = xy[0]; val y = xy[1]
                // Overpass: замкнутый ring может повторять первую точку в конце —
                // не пишем дубль (closePath в рендере сам замкнёт).
                if (isClosed && pts.length() > 0 &&
                    abs(x - pts.getJSONArray(0).getDouble(0)) < 1e-6 &&
                    abs(y - pts.getJSONArray(0).getDouble(1)) < 1e-6
                ) continue
                pts.put(JSONArray().put(round2(x)).put(round2(y)))
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
            if (pts.length() < 2) return
            // Bbox полилинии → множество бакетов (дубли на границах).
            val bx0 = floor((minX + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val bx1 = floor((maxX + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val by0 = floor((minY + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val by1 = floor((maxY + sizeM / 2) / BUCKET_M).toInt().coerceIn(0, grid - 1)
            val obj = JSONObject().put("cls", cls)
            if (fill) {
                obj.put("rings", JSONArray().put(pts))
            } else {
                obj.put("w", round1(widthM)).put("pts", pts)
            }
            for (by in by0..by1) for (bx in bx0..bx1) {
                val b = bucketMap(by * grid + bx)
                if (fill) b.fills.add(obj) else b.lines.add(obj)
            }
        }

        for (ei in 0 until elements.length()) {
            val el = elements.optJSONObject(ei) ?: continue
            when (el.optString("type")) {
                "way" -> {
                    val tags = el.optJSONObject("tags") ?: JSONObject()
                    val geometry = el.optJSONArray("geometry") ?: continue
                    val closed = geometry.length() >= 4 && run {
                        val f = geometry.getJSONObject(0)
                        val l = geometry.getJSONObject(geometry.length() - 1)
                        f.optDouble("lat") == l.optDouble("lat") && f.optDouble("lon") == l.optDouble("lon")
                    }
                    val isBuilding = (el.has("building") && el.opt("building") != false) ||
                        (tags.has("building") && tags.optString("building") != "no")
                    if (isBuilding) {
                        // Здание: полигон-заливка, обводка рисуется в рендере.
                        // (Адреса домов НЕ индексируем: карта перегружалась —
                        // решение пользователя; только названия улиц.)
                        addGeometry(geometry, isClosed = true, cls = "building", widthM = 0.0, fill = true)
                    } else {
                        val fill = fillClass(tags)
                        val hw = highwayClass(tags)
                        val ww = waterwayClass(tags)
                        when {
                            // waterway-линия (река/ручей); замкнутый waterway — заливка
                            ww != null && closed -> addGeometry(geometry, isClosed = true, cls = "water", widthM = 0.0, fill = true)
                            ww != null -> addGeometry(
                                geometry, isClosed = false, cls = ww,
                                widthM = if (ww == "river") 7.0 else 3.0, fill = false,
                            )
                            hw != null -> {
                                val wM = when (hw) {
                                    "motorway" -> 14.0
                                    "primary" -> 10.0
                                    "secondary" -> 8.0
                                    else -> 5.0
                                }
                                addGeometry(geometry, isClosed = false, cls = hw, widthM = wM, fill = false)
                                // Фаза 7+: название улицы — ВСЯ геометрия way, чтобы
                                // рендер мог подписывать ВДОЛЬ дороги (подпись у
                                // середины экранного пути + наклон). Дедуп по имени —
                                // в рендере (первая запись выигрывает).
                                val sname = tags.optString("name")
                                if (sname.isNotEmpty()) {
                                    val spts = JSONArray()
                                    for (gi in 0 until geometry.length()) {
                                        val g = geometry.optJSONObject(gi) ?: continue
                                        val la = g.optDouble("lat"); val lo = g.optDouble("lon")
                                        if (la.isNaN() || lo.isNaN()) continue
                                        val xy = latLonToXY(la, lo, lat0, lon0)
                                        spts.put(JSONArray().put(round2(xy[0])).put(round2(xy[1])))
                                    }
                                    if (spts.length() >= 2) addStreet(spts, sname, hw, wM)
                                }
                            }
                            fill != null -> addGeometry(geometry, isClosed = true, cls = fill, widthM = 0.0, fill = true)
                        }
                    }
                }
                "relation" -> {
                    val tags = el.optJSONObject("tags") ?: JSONObject()
                    val members = el.optJSONArray("members") ?: continue
                    val fill = fillClass(tags)
                    val isBuilding = el.has("building")
                    for (mi in 0 until members.length()) {
                        val m = members.optJSONObject(mi) ?: continue
                        if (m.optString("role") != "outer") continue
                        val geometry = m.optJSONArray("geometry") ?: continue
                        if (fill != null) {
                            addGeometry(geometry, true, fill, 0.0, fill = true)
                        } else if (isBuilding) {
                            addGeometry(geometry, true, "building", 0.0, fill = true)
                        }
                    }
                }
                "node" -> {
                    val tags = el.optJSONObject("tags") ?: continue
                    val place = placeClass(tags) ?: continue
                    val name = tags.optString("name")
                    if (name.isEmpty()) continue
                    val la = el.optDouble("lat")
                    val lo = el.optDouble("lon")
                    if (la.isNaN() || lo.isNaN()) continue
                    val xy = latLonToXY(la, lo, lat0, lon0)
                    bucketMap(bucketOf(xy[0], xy[1])).labels.add(
                        JSONObject()
                            .put("name", name)
                            .put("place", place)
                            .put("x", round2(xy[0]))
                            .put("y", round2(xy[1])),
                    )
                }
            }
        }

        val out = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("lat0", lat0)
            .put("lon0", lon0)
            .put("sizeM", sizeM)
            .put("bucketM", BUCKET_M)
            .put("grid", grid)
        val arr = JSONArray()
        // Детерминированный порядок бакетов: по ключу (by*grid+bx).
        for (key in buckets.keys.sorted()) {
            val b = buckets.getValue(key)
            arr.put(
                JSONObject()
                    .put("bx", key % grid)
                    .put("by", key / grid)
                    .put("fills", JSONArray(b.fills))
                    .put("lines", JSONArray(b.lines))
                    .put("labels", JSONArray(b.labels))
                    // Фаза 7+: названия улиц пустой список НЕ пишем (экономия).
                    .apply { if (b.streets.isNotEmpty()) put("streets", JSONArray(b.streets)) },
            )
        }
        out.put("buckets", arr)
        return out
    }

    /** Строковый overload: парсит текст osm.json. */
    fun buildOsmIndex(osmJsonText: String, lat0: Double, lon0: Double, sizeKm: Double): JSONObject =
        buildOsmIndex(JSONObject(osmJsonText), lat0, lon0, sizeKm)

    private fun round2(v: Double): Double = kotlin.math.round(v * 100) / 100.0
    private fun round1(v: Double): Double = kotlin.math.round(v * 10) / 10.0
}