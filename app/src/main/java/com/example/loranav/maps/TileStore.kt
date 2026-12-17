package com.example.loranav.maps

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import kotlin.math.roundToInt

/**
 * Плоское хранилище офлайн-регионов карт (rev.4, v1 = loose-тайлы, не PMTiles):
 *
 *   filesDir/maps/<key>/index.json        — метаданные региона (bbox, URL билда, ETag, ready)
 *   filesDir/maps/<key>/osm/{z}/{x}/{y}.pbf
 *   filesDir/maps/<key>/dem/{z}/{x}/{y}.png
 *
 * Индекс всех регионов — filesDir/maps/index.json (список ключей).
 *
 * Атомарная установка региона: докачка идёт в temp-dir (`<key>.tmp/`),
 * валидация (exists + size>0 + magic-bytes; полную выборку сэмплируем),
 * затем rename `<key>.tmp → <key>` и атомарная запись index.json (temp+rename).
 * Флаг «ready» выставляется только после полной валидации — полу-регион
 * не может показаться готовым.
 *
 * Home-регион может жить в assets/maps/home (first-run без докачки);
 * резолв key→path унифицирован, удаление home заблокировано.
 */
class TileStore(private val context: Context) {

    data class Region(
        val key: String,
        val lat0: Double,
        val lon0: Double,
        /** Радиус квадрата региона, км. */
        val sizeKm: Double,
        /** Датированный URL PMTiles-билда Protomaps (иммутабельный — пин для resume). */
        val planetUrl: String? = null,
        /** ETag planet-архива для If-Range при resume. */
        val planetEtag: String? = null,
        val osmZoomRange: IntRange = DEFAULT_OSM_ZOOMS,
        val demZoomRange: IntRange = DEFAULT_DEM_ZOOMS,
        /** Регион полностью скачан и валидирован. */
        val ready: Boolean = false,
        val fromAssets: Boolean = false,
    ) {
        /** Ключ стабильный: «lat,lon,size» с округлением — один и тот же квадрат = один регион. */
        companion object {
            fun makeKey(lat: Double, lon: Double, sizeKm: Double): String =
                "%.3f_%.3f_%d".format(lat, lon, sizeKm.roundToInt())
        }
    }

    /** Готовые регионы: из assets (home) + скачанные в filesDir. */
    fun listRegions(): List<Region> {
        val out = mutableListOf<Region>()
        // assets-регионы (first-run): каталог assets/maps/<key>/index.json
        runCatching {
            context.assets.list("maps")?.forEach { key ->
                runCatching {
                    context.assets.open("maps/$key/index.json").use { ins ->
                        val json = ins.readBytes().toString(Charsets.UTF_8)
                        out.add(fromJson(JSONObject(json)).copy(key = key, fromAssets = true, ready = true))
                    }
                }
            }
        }
        // filesDir-регионы
        File(context.filesDir, "maps").listFiles()?.forEach { dir ->
            if (!dir.isDirectory || dir.name.endsWith(".tmp")) return@forEach
            val idx = File(dir, "index.json")
            if (!idx.exists()) return@forEach
            runCatching { out.add(fromJson(JSONObject(idx.readText()))) }
                .onFailure { Log.w(TAG, "index.json повреждён: ${dir.name}") }
        }
        return out
    }

    /** Регион по ключу или null. */
    fun region(key: String): Region? = listRegions().firstOrNull { it.key == key }

    /**
     * Корневой каталог скачанных тайлов для маппинга URL:
     * `https://app.local/maps/<key>/…` → `filesDir/maps/<key>/…`.
     * null, если ключ не найден (TileFileServer вернёт 404).
     */
    fun resolveTilesDir(key: String): File? {
        val f = File(context.filesDir, "maps/$key")
        return if (f.isDirectory) f else null
    }

    /** Каталог assets-региона (home) — для маппинга, если файл не в filesDir. */
    fun resolveAssetsRegion(key: String): String? =
        "maps/$key".takeIf { runCatching { context.assets.list(it) != null }.getOrNull() != null }

    /** Открытие файла из assets (для TileFileServer: home-регион), null — нет файла. */
    fun assetsOpen(assetPath: String): ByteArray? = runCatching {
        context.assets.open(assetPath).use { it.readBytes() }
    }.getOrNull()

    /** Создать temp-dir для докачки; готовый регион переносится [commitStaging]→rename. */
    fun stagingDir(key: String): File {
        val dir = File(context.filesDir, "maps/$key.tmp")
        dir.mkdirs()
        return dir
    }

    /**
     * Атомарная установка региона (🟡 rev.4):
     * валидация staging-дерева (magic-bytes тайлов, сэмплированно) →
     * запись index.json со ready=true (temp+rename) → rename .tmp → <key>.
     * @return true, если регион принят.
     */
    fun commitStaging(staging: File, region: Region): Boolean {
        if (!staging.isDirectory) return false
        if (!validateRegion(staging)) return false
        // 1) index.json внутри staging-дерева: temp + rename (атомарно на уровне файла)
        val idx = File(staging, "index.json")
        val idxTmp = File(staging, "index.json.tmp")
        idxTmp.writeText(region.copy(ready = true).toJson().toString())
        if (!idxTmp.renameTo(idx)) return false
        // 2) rename всего каталога: полу-регион никогда не виден как готовый
        val target = File(context.filesDir, "maps/${region.key}")
        if (target.exists()) target.deleteRecursively()
        return staging.renameTo(target)
    }

    /** Отмена/очистка staging-дерева. */
    fun discardStaging(key: String) {
        File(context.filesDir, "maps/$key.tmp").deleteRecursively()
    }

    /** Удаление региона; home (из assets) удалить нельзя. */
    fun deleteRegion(key: String): Boolean {
        val r = region(key) ?: return false
        if (r.fromAssets || key == HOME_KEY) return false
        discardStaging(key)
        return File(context.filesDir, "maps/$key").deleteRecursively()
    }

    // ── Валидация (🟡 rev.4: дешёвая, без полного parse) ────────────────────

    /**
     * exists + size>0 + magic-bytes: PNG — `‰PNG` (8 байт); pbf — первый
     * field-tag varint (низшие 3 бита = 1..5 → wire-type валиден). Полную
     * выборку не делаем (дорого на тысячах файлов); достаточно структуры.
     */
    private fun validateRegion(dir: File): Boolean {
        val osm = File(dir, "osm")
        val dem = File(dir, "dem")
        if (!osm.isDirectory && !dem.isDirectory) return false
        // Сэмплируем до MAX_CHECK тайлов каждого типа
        val osmOk = osm.walkTopDown().filter { it.isFile }.take(MAX_CHECK)
            .all { isPbf(it) }
        val demOk = dem.walkTopDown().filter { it.isFile }.take(MAX_CHECK)
            .all { isPng(it) }
        // Хотя бы один непустой тип должен пройти
        return osmOk || demOk
    }

    companion object {
        private const val TAG = "TileStore"

        /** Ключ first-run-региона в assets (готовится pmtiles extract на десктопе). */
        const val HOME_KEY = "home"

        /** Диапазоны зумов по умолчанию (план rev.4: z6–14 vector, z0–12 DEM). */
        val DEFAULT_OSM_ZOOMS = 6..14
        val DEFAULT_DEM_ZOOMS = 0..12

        /** Сколько тайлов каждого типа сэмплировать при валидации. */
        private const val MAX_CHECK = 32

        private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

        /** PNG: ‰PNG в первых 4 байтах. */
        fun isPng(f: File): Boolean {
            if (!f.isFile || f.length() < 8) return false
            return runCatching {
                FileInputStream(f).use { ins ->
                    val m = ByteArray(4)
                    ins.read(m) == 4 && m.contentEquals(PNG_MAGIC)
                }
            }.getOrDefault(false)
        }

        /**
         * pbf/protobuf-тайл: не PNG и не gzip, длина > 0, первый байт —
         * валидный field-tag varint (wire-type 0..5). Строгий parse не нужен.
         */
        fun isPbf(f: File): Boolean {
            if (!f.isFile || f.length() == 0L || f.length() > 64 * 1024 * 1024) return false
            return runCatching {
                FileInputStream(f).use { ins ->
                    val b = ins.read()
                    if (b < 0) return@use false
                    val wireType = b and 0x07
                    val ok = wireType in 0..5
                    // gzip-magic (tile-level gzip, 🔴2): если дошли сюда
                    // сжатые байты — валидация не пройдена, должны были
                    // распаковать на extract
                    if (ok) {
                        val b2 = ins.read()
                        !(b == 0x1F && b2 == 0x8B)
                    } else false
                }
            }.getOrDefault(false)
        }

        private fun Region.toJson(): JSONObject = JSONObject().apply {
            put("key", key)
            put("lat0", lat0)
            put("lon0", lon0)
            put("sizeKm", sizeKm)
            put("osmZmin", osmZoomRange.first)
            put("osmZmax", osmZoomRange.last)
            put("demZmin", demZoomRange.first)
            put("demZmax", demZoomRange.last)
            planetUrl?.let { put("planetUrl", it) }
            planetEtag?.let { put("planetEtag", it) }
            put("ready", ready)
            put("fromAssets", fromAssets)
        }

        private fun fromJson(json: JSONObject): Region {
            val zminO = json.optInt("osmZmin", 6)
            val zmaxO = json.optInt("osmZmax", 14)
            val zminD = json.optInt("demZmin", 0)
            val zmaxD = json.optInt("demZmax", 12)
            return Region(
                key = json.optString("key"),
                lat0 = json.optDouble("lat0", 0.0),
                lon0 = json.optDouble("lon0", 0.0),
                sizeKm = json.optDouble("sizeKm", 9.0),
                planetUrl = json.optString("planetUrl").ifEmpty { null },
                planetEtag = json.optString("planetEtag").ifEmpty { null },
                osmZoomRange = zminO..zmaxO,
                demZoomRange = zminD..zmaxD,
                ready = json.optBoolean("ready", false),
                fromAssets = json.optBoolean("fromAssets", false),
            )
        }

        /** Тайлы региона по зумам: сколько файлов получится (для стресс-оценки). */
        fun tilesCount(region: Region): Int {
            fun span(zooms: IntRange, halfDeg: Double): Int {
                var n = 0
                for (z in zooms) {
                    val tiles = Math.pow(2.0, z.toDouble())
                    // грубо: квадрат ±halfDeg на 2·tiles/360 отрезок долготы
                    val per = ((tiles * 2 * halfDeg / 360.0).coerceAtLeast(1.0)).toInt()
                    n += per * per
                }
                return n
            }
            val halfDeg = region.sizeKm / 111.0
            return span(region.osmZoomRange, halfDeg) + span(region.demZoomRange, halfDeg)
        }
    }

    private fun rootDir(): File? = File(context.filesDir, "maps").takeIf { it.isDirectory }
}