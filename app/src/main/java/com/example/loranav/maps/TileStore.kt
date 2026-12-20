package com.example.loranav.maps

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import kotlin.math.roundToInt

/**
 * Плоское хранилище офлайн-регионов карт (Block 05, Вариант B):
 * ТОЛЬКО PNG-тайлы Terrarium DEM 256×256, без OSM/PBF.
 *
 *   filesDir/maps/<key>/index.json        — метаданные региона (bbox, ready)
 *   filesDir/maps/<key>/dem/{z}/{x}/{y}.png
 *
 * Индекс всех регионов — filesDir/maps/index.json (список ключей).
 *
 * Атомарная установка региона: докачка идёт в temp-dir (`<key>.tmp/`),
 * валидация (exists + size>0 + PNG magic-bytes, сэмплированно),
 * затем rename `<key>.tmp → <key>` и атомарная запись index.json
 * (temp+rename). Флаг «ready» выставляется только после полной валидации —
 * полу-регион не может показаться готовым.
 *
 * Перенесено из ветки offline-maps (TileStore rev.4), упрощено под PNG-хранилище:
 * убраны OSM/pbf-ветки, assets-регионы и PMTiles-метаданные.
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
    ) {
        /** Ключ стабильный: «lat,lon,size» с округлением — один и тот же квадрат = один регион. */
        companion object {
            fun makeKey(lat: Double, lon: Double, sizeKm: Double): String =
                "%.3f_%.3f_%d".format(lat, lon, sizeKm.roundToInt())
        }
    }

    /** Готовые и скачанные регионы из filesDir. */
    fun listRegions(): List<Region> {
        val out = mutableListOf<Region>()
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
     * Корневой каталог тайлов региона: `filesDir/maps/<key>/`.
     * null, если ключ не найден (TileFileServer вернёт 404).
     */
    fun resolveTilesDir(key: String): File? {
        val f = File(context.filesDir, "maps/$key")
        return if (f.isDirectory) f else null
    }

    /** Создать temp-dir для докачки; готовый регион переносится [commitStaging]→rename. */
    fun stagingDir(key: String): File {
        val dir = File(context.filesDir, "maps/$key.tmp")
        dir.mkdirs()
        return dir
    }

    /**
     * Атомарная установка региона:
     * валидация staging-дерева (PNG magic-bytes, сэмплированно) →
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

    /** Удаление региона (home-ключ заблокирован — защита от удаления « Doma → home»). */
    fun deleteRegion(key: String): Boolean {
        if (key == HOME_KEY) return false
        if (region(key) == null) return false
        discardStaging(key)
        return File(context.filesDir, "maps/$key").deleteRecursively()
    }

    // ── Валидация: дешёвая, без полного parse ──────────────────────────────

    /**
     * exists + size>0 + PNG magic (`‰PNG`, 4 байта), сэмплированно
     * до MAX_CHECK файлов (дорого на тысячах файлов; достаточно структуры).
     */
    private fun validateRegion(dir: File): Boolean {
        val dem = File(dir, "dem")
        if (!dem.isDirectory) return false
        val files = dem.walkTopDown().filter { it.isFile }.toList()
        if (files.isEmpty()) return false
        return files.take(MAX_CHECK).all { isPng(it) }
    }

    companion object {
        private const val TAG = "TileStore"

        /** Зарезервированный ключ «домашнего» региона — удаление заблокировано. */
        const val HOME_KEY = "home"

        /** Диапазон зумов DEM Terrarium (z0–12 по плану Block 05). */
        val DEFAULT_DEM_ZOOMS = 0..12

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

        private fun Region.toJson(): JSONObject = JSONObject().apply {
            put("key", key)
            put("lat0", lat0)
            put("lon0", lon0)
            put("sizeKm", sizeKm)
            put("demZmin", demZoomRange.first)
            put("demZmax", demZoomRange.last)
            put("ready", ready)
        }

        private fun fromJson(json: JSONObject): Region {
            val zminD = json.optInt("demZmin", 0)
            val zmaxD = json.optInt("demZmax", 12)
            return Region(
                key = json.optString("key"),
                lat0 = json.optDouble("lat0", 0.0),
                lon0 = json.optDouble("lon0", 0.0),
                sizeKm = json.optDouble("sizeKm", 9.0),
                demZoomRange = zminD..zmaxD,
                ready = json.optBoolean("ready", false),
            )
        }
    }
}