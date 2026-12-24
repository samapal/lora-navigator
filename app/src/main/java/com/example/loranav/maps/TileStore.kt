package com.example.loranav.maps

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Плоское хранилище офлайн-регионов карт (Block 05): PNG-тайлы Terrarium DEM
 * 256×256, векторные OSM-данные (Overpass, JSON) и опциональный растр
 * OpenTopoMap (Фаза 4).
 *
 *   filesDir/maps/index.json                 — список ключей регионов
 *   filesDir/maps/<key>/index.json           — метаданные региона (bbox, ready)
 *   filesDir/maps/<key>/dem/{z}/{x}/{y}.png  — рельеф
 *   filesDir/maps/<key>/osm.json             — OSM-объекты Overpass (опционально)
 *   filesDir/maps/<key>/topo/{z}/{x}/{y}.png — растр OpenTopoMap (опционально)
 *
 * Индекс всех регионов — filesDir/maps/index.json (список ключей).
 *
 * Атомарная установка региона: докачка идёт в temp-dir (`<key>.tmp/`),
 * валидация (dem/ существует + PNG magic-bytes, сэмплированно), затем
 * rename `<key>.tmp → <key>` и атомарная запись index.json (temp+rename).
 * Флаг «ready» выставляется только после полной валидации — полу-регион не
 * может показаться готовым. osm.json/topo остаются полезным офлайн-кэшем,
 * даже если DEM-источник временно недоступен.
 *
 * T1.2: ключ региона собирается с Locale.ROOT — на ru-локали `%f` давал
 * «47,488» вместо «47.488», и один и тот же квадрат порождал РАЗНЫЕ ключи
 * (дубли регионов, промах по /dem/). Старые ключи с запятой при листинге
 * допускаются (Migration), новые пишутся с точкой.
 */
class TileStore(private val context: Context) {

    data class Region(
        val key: String,
        val lat0: Double,
        val lon0: Double,
        /** Радиус квадрата региона, км. */
        val sizeKm: Double,
        val demZoomRange: IntRange = DEFAULT_DEM_ZOOMS,
        /** Регион полностью скачан и валидирован. */
        val ready: Boolean = false,
        /** Есть скачанный osm.json — карта отрисуется с подложкой. */
        val hasOsm: Boolean = false,
        /** Есть dem_grid.bin — карта отрисуется с DEM-рельефом. */
        val hasDem: Boolean = false,
        /**
         * Есть DEM-источник ЛЮБОГО типа (PNG-тайлы Terrarium ИЛИ
         * dem_grid.bin) — UI-бейдж «реальность». hasDem — только про
         * бинарную сетку; для подписи в списке нужен объединённый флаг.
         */
        val hasDemAny: Boolean = false,
        /**
         * Фаза 7: есть osm_index.json — WebView рисует векторный OSM-оверлей.
         * false (в т.ч. у старых регионов) → fallback на растровый путь.
         */
        val hasOsmIndex: Boolean = false,
    ) {
        companion object {
            /**
             * Ключ стабильный: «lat,lon,size» с округлением — один и тот же
             * квадрат = один регион. ТРИ ЗНАКА после точки ≈ 100 м: Regions с
             * таким ключом не дублируются при дрожании ownPos.
             *
             * Locale.ROOT обязателен: ru-локаль форматировала бы «47,488».
             */
            fun makeKey(lat: Double, lon: Double, sizeKm: Double): String =
                String.format(Locale.ROOT, "%.3f_%.3f_%d", lat, lon, sizeKm.roundToInt())

            /**
             * T1.2 миграция: старый ключ мог содержать запятые (ru-локаль) и
             * десятичную запятую внутри чисел. Нормализуем к «точечному»
             * виду, чтобы старые загрузки находились по новому ключу.
             */
            fun normalizeKey(key: String): String {
                if (key.isEmpty()) return key
                // «47,488_40,081_9» → «47.488_40.081_9»: запятая внутри числа.
                // Разделитель полей — «_», поэтому одна замена ',' → '.' безопасна.
                val dot = key.replace(',', '.')
                return dot
            }
        }
    }

    /** Готовые и скачанные регионы из filesDir (старые ключи допускаются). */
    fun listRegions(): List<Region> {
        val out = mutableListOf<Region>()
        File(context.filesDir, "maps").listFiles()?.forEach { dir ->
            if (!dir.isDirectory || dir.name.endsWith(".tmp")) return@forEach
            val idx = File(dir, "index.json")
            if (!idx.exists()) return@forEach
            runCatching {
                val r = fromJson(JSONObject(idx.readText()))
                if (r.key.isNotEmpty()) out.add(r)
            }.onFailure { Log.w(TAG, "index.json повреждён: ${dir.name}") }
        }
        return out
    }

    /**
     * Регион по ключу или null. Допускает совпадение по нормализованному
     * ключу (T1.2): старые каталоги с запятыми находятся по новому ключу.
     */
    fun region(key: String): Region? {
        val wanted = Region.normalizeKey(key)
        return listRegions().firstOrNull {
            it.key == key || Region.normalizeKey(it.key) == wanted
        }
    }

    /**
     * Корневой каталог тайлов региона: `filesDir/maps/<key>/`.
     * null, если ключ не найден (TileFileServer вернёт 404).
     */
    fun resolveTilesDir(key: String): File? {
        // 1) точное имя каталога (новый ключ)
        val direct = File(context.filesDir, "maps/$key")
        if (direct.isDirectory) return direct
        // 2) миграционный поиск: листинг и сравнение нормализованных ключей
        val wanted = Region.normalizeKey(key)
        val root = File(context.filesDir, "maps")
        val found = root.listFiles()?.firstOrNull { d ->
            d.isDirectory && Region.normalizeKey(d.name) == wanted
        }
        if (found != null) return found
        // Диагностика: ключ не найден — видно, что реально лежит в maps/
        Log.w(TAG, "resolveTilesDir: регион '$key' не найден в ${root.path}; " +
            "есть: ${root.listFiles()?.joinToString { it.name } ?: "нет каталога maps"}")
        return null
    }

    /** Создать temp-dir для докачки; готовый регион переносится [commitStaging]→rename. */
    fun stagingDir(key: String): File {
        val dir = File(context.filesDir, "maps/$key.tmp")
        dir.mkdirs()
        return dir
    }

    /**
     * Путь к бинарному файлу DEM-сетки для ГОТОВОГО региона.
     * Файл dem_grid.bin содержит Heights[111×111] Float32 LE.
     */
    fun demGridFile(key: String): File {
        val base = resolveTilesDir(key) ?: return File(context.filesDir, "maps/$key/dem_grid.bin")
        return File(base, "dem_grid.bin")
    }

    /**
     * Путь к бинарному файлу DEM-сетки в STAGING-директории (во время загрузки).
     * ВАЖНО: downloadDem должен писать сюда, а не в demGridFile(key).
     * commitStaging() переименует .tmp → <key> и файл окажется в правильном месте.
     */
    fun stagingDemGridFile(key: String): File {
        val stagingDir = File(context.filesDir, "maps/$key.tmp")
        return File(stagingDir, "dem_grid.bin")
    }

    /**
     * Атомарная установка региона:
     * валидация staging-дерева (PNG magic-bytes, сэмплированно) →
     * запись index.json со ready=true (temp+rename) → rename .tmp → <key>.
     *
     * Старый каталог с «запятным» ключом (T1.2) удаляется до rename — иначе
     * миграция оставляла бы два региона на один квадрат.
     *
     * @return true, если регион принят.
     */
    fun commitStaging(staging: File, region: Region): Boolean {
        if (!staging.isDirectory) return false
        if (!validateRegion(staging)) return false
        // 1) index.json внутри staging-дерева: temp + rename (атомарно на уровне файла)
        val idx = File(staging, "index.json")
        val idxTmp = File(staging, "index.json.tmp")
        val hasDem = File(staging, "dem_grid.bin").let { it.isFile && it.length() > 0 }
        // hasDemAny: бинарная сетка ИЛИ Terrarium PNG-тайлы — реальный
        // флаг «рельеф есть» для бейджа в списке регионов.
        val demPng = File(staging, "dem").let { d ->
            d.isDirectory && d.walkTopDown().any { it.isFile && it.length() > 0 }
        }
        idxTmp.writeText(
            region.copy(
                ready = true,
                hasOsm = File(staging, "osm.json").isFile,
                hasDemAny = hasDem || demPng,
                // Фаза 7: индекс существует в staging — фиксируем в метаданных.
                hasOsmIndex = File(staging, "osm_index.json").let { it.isFile && it.length() > 0 },
            ).toJson(hasDem).toString(),
        )
        if (!idxTmp.renameTo(idx)) return false
        // 2) вычищаем старый вариант ключа (миграция запятых)
        val wanted = Region.normalizeKey(region.key)
        File(context.filesDir, "maps").listFiles()?.forEach { d ->
            if (d.isDirectory && !d.name.endsWith(".tmp") && Region.normalizeKey(d.name) == wanted) {
                d.deleteRecursively()
            }
        }
        // 3) rename всего каталога: полу-регион никогда не виден как готовый
        val target = File(context.filesDir, "maps/${region.key}")
        if (target.exists()) {
            Log.w(TAG, "commitStaging: target exists, deleting ${target.path}")
            target.deleteRecursively()
        }
        val ok = staging.renameTo(target)
        if (ok) {
            Log.i(TAG, "commitStaging: success ${target.path}")
            writeGlobalIndex()
        } else {
            Log.e(TAG, "commitStaging: renameTo FAILED ${staging.path} -> ${target.path}")
        }
        return ok
    }

    /** Отмена/очистка staging-дерева. */
    fun discardStaging(key: String) {
        File(context.filesDir, "maps/$key.tmp").deleteRecursively()
    }

    /**
     * Рекурсивный размер каталога региона в байтах (C1: «Занято: … МБ»).
     * Принимает как ключ готового региона, так и «<key>.tmp» (staging).
     * Несуществующий каталог = 0; недоступные файлы пропускаются.
     */
    fun dirSizeBytes(key: String): Long {
        val dir = File(context.filesDir, "maps/$key")
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown()
            .filter { it.isFile }
            .sumOf { runCatching { it.length() }.getOrDefault(0L) }
    }

    /**
     * E2: у региона есть скачанные топотайлы (topo/ непуст) — JS рисует их
     * как подложку ВСЕГДА, без переключателя.
     */
    fun hasTopo(key: String): Boolean {
        val base = resolveTilesDir(key) ?: return false
        val topo = File(base, "topo")
        return topo.isDirectory && topo.walkTopDown().any { it.isFile && it.length() > 0 }
    }

    /** Удаление региона (home-ключ заблокирован — защита от удаления « home»). */
    fun deleteRegion(key: String): Boolean {
        if (key == HOME_KEY) return false
        val dir = resolveTilesDir(key) ?: return false
        discardStaging(key)
        val ok = dir.deleteRecursively()
        if (ok) writeGlobalIndex()
        return ok
    }

    /**
     * Глобальный индекс ключей: JS получает список регионов одним вызовом
     * (LN.maps.regions()), без обхода файловой системы на стороне WebView.
     */
    private fun writeGlobalIndex() {
        val keys = org.json.JSONArray(listRegions().map { it.key }).toString()
        runCatching { File(context.filesDir, "maps/index.json").writeText(keys) }
            .onFailure { Log.w(TAG, "index.json (global) не записан: ${it.message}") }
    }

    // ── Валидация: дешёвая, без полного parse ──────────────────────────────

    /**
     * exists + size>0 + PNG magic (`‰PNG`, 4 байта), сэмплированно
     * до MAX_CHECK файлов (дорого на тысячах файлов; достаточно структуры).
     * osm.json не проверяется: регион с рельефом остаётся готовым.
     *
     * Расширено: dem_grid.bin (Open-Meteo DEM) — валидный источник рельефа
     * наравне с Terrarium PNG-тайлами.
     */
    private fun validateRegion(dir: File): Boolean {
        val dem = File(dir, "dem")
        if (dem.isDirectory) {
            val files = dem.walkTopDown().filter { it.isFile }.toList()
            if (files.isNotEmpty() && !files.take(MAX_CHECK).all { isPng(it) }) return false
        }
        // Регион валиден, если есть osm.json ИЛИ dem_grid.bin ИЛИ топо-тайлы
        // ИЛИ DEM-тайлы (Terrarium PNG) с хотя бы одним файлом.
        val hasOsm = File(dir, "osm.json").let { it.isFile && it.length() > 0 }
        val hasDem = File(dir, "dem_grid.bin").let { it.isFile && it.length() > 0 }
        val hasTopo = File(dir, "topo").let { it.isDirectory && it.walkTopDown().any { f -> f.isFile && f.length() > 0 } }
        val hasTerrariumDem = dem.isDirectory && dem.walkTopDown().any { it.isFile && it.length() > 0 }
        return hasOsm || hasDem || hasTopo || hasTerrariumDem
    }

    companion object {
        private const val TAG = "TileStore"

        /** Зарезервированный ключ «домашнего» региона — удаление заблокировано. */
        const val HOME_KEY = "home"

        /**
         * T1.3 + ревизия 3.1: зумы DEM z10..13. z10–z12 — общий контекст
         * района, z13 — реальное разрешение под зум страницы (Mapterhorn
         * z12@512px = standard z13@256px нативно). z14 источник НЕ отдаёт
         * (404) — ЗАПРЕЩЕНО просить. Проверено: 9×9 км = 30 тайлов,
         * 15×15 = 56 при широте 47.5 — MAX_TILES = 250 не срабатывает.
         */
        val DEFAULT_DEM_ZOOMS = 10..13

        /** Зум растра OpenTopoMap (Фаза 4): z12..15. */
        val DEFAULT_TOPO_ZOOMS = 12..15

        /** Сколько тайлов сэмплировать при валидации. */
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

        private fun Region.toJson(hasDem: Boolean = false): JSONObject = JSONObject().apply {
            put("key", key)
            put("lat0", lat0)
            put("lon0", lon0)
            put("sizeKm", sizeKm)
            put("demZmin", demZoomRange.first)
            put("demZmax", demZoomRange.last)
            put("ready", ready)
            put("hasOsm", hasOsm)
            put("hasDem", hasDem)
            put("hasDemAny", hasDemAny)
            put("hasOsmIndex", hasOsmIndex)
        }

        private fun fromJson(json: JSONObject): Region {
            val zminD = json.optInt("demZmin", DEFAULT_DEM_ZOOMS.first)
            val zmaxD = json.optInt("demZmax", DEFAULT_DEM_ZOOMS.last)
            return Region(
                key = json.optString("key"),
                lat0 = json.optDouble("lat0", 0.0),
                lon0 = json.optDouble("lon0", 0.0),
                sizeKm = json.optDouble("sizeKm", 9.0),
                demZoomRange = zminD..zmaxD,
                ready = json.optBoolean("ready", false),
                hasOsm = json.optBoolean("hasOsm", false),
                hasDem = json.optBoolean("hasDem", false),
                // Старые index.json без hasDemAny — считаем по hasDem.
                hasDemAny = json.optBoolean("hasDemAny", json.optBoolean("hasDem", false)),
                // Фаза 7: старые index.json без hasOsmIndex → false (растровый путь).
                hasOsmIndex = json.optBoolean("hasOsmIndex", false),
            )
        }
    }
}