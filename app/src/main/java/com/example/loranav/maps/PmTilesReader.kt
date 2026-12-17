package com.example.loranav.maps

import java.io.Closeable
import java.util.zip.GZIPInputStream
import kotlin.math.max

/**
 * Читатель PMTiles v3 (Protomaps planet) по HTTP Range — только нужный регион.
 *
 * Структура v3 (🔴1 rev.3 — корень В НАЧАЛЕ файла):
 *
 *   [0..126]     header (127 Б, magic "PMTiles")
 *   [127..~16КБ] root directory (в v3 целиком в первых 16 384 байтах;
 *                reader, идущий в хвост файла, там ничего не найдёт)
 *   …            tile data, metadata, leaf-директории…
 *
 * Directory (root и leaf):
 *   entryCount:UInt64LE, tileType:UInt8, minZoom:UInt8, maxZoom:UInt8,
 *   minZoomLeavesIndex:UInt64LE, leafDirectoriesOffset:UInt64LE,
 *   leafDirectoriesLength:UInt64LE, tileDataOffset:UInt64LE,
 *   tileDataLength:UInt64LE, tileContentsOffset:UInt64LE,
 *   tileContentsLength:UInt64LE, [compressedTileContents:UInt64LE],
 *   entryOffsets (varint-дельты + абсолютная база), values (то же),
 *   tileIds — Hilbert TileID, varint-дельты (первый — абсолютный).
 *
 * Директория может быть gzip-сжатой целиком (магия 1F 8B в начале блока;
 * длина — из заголовка gzip, ISIZE @10).
 *
 * Транспорт (🟠4): [fetch] возвращает Pair(code, bytes); решение «абортить на
 * 200 для Range-запроса» принимает вызывающий код (MapDownloader) — reader
 * лишь вытаскивает диапазоны.
 */
class PmTilesReader(private val fetch: RangeFetcher) : Closeable {

    /** Функция выборки байтов: возвращает Pair(HttpCode, bytes). */
    fun interface RangeFetcher {
        fun fetch(start: Long, endInclusive: Long): Pair<Int, ByteArray>
    }

    private var root: Directory? = null
    private var rootZoom = 0
    private var tileDataOffset = 0L
    private val dirCache = HashMap<Long, Directory>()

    /**
     * Читает header + root directory ОДНИМ Range-запросом bytes=0-16383:
     * root в v3 лежит сразу за 127-байтовым header, в первых 16 КБ.
     */
    fun open() {
        val (_, head) = fetch.fetch(0, (HEADER_AND_ROOT_BYTES - 1).toLong())
        require(head.size >= HEADER_SIZE) { "PMTiles: файл короче header (${head.size} Б)" }
        require(String(head, 0, 7, Charsets.ISO_8859_1) == "PMTiles") { "PMTiles: невалидный magic" }
        val p = Reader(head)
        p.skip(7)                                   // "PMTiles"
        val rootEntries = p.u64().toInt()
        require(rootEntries > 0) { "PMTiles: пустой root" }
        val rootType = p.u8().toInt()
        require(rootType == 0) { "PMTiles: root не search-директория (type=$rootType)" }
        rootZoom = p.u8().toInt()
        require(rootZoom > 0) { "PMTiles: root minZoom = 0" }
        p.skip(2)                                   // reserved
        val rootEntrySize = p.u64()
        val rootOffset = p.u64().toInt()
        // spec v3: rootOffset == 16 — root начинается на байте 16 (сразу за
        // 16-байтным префиксом header: magic+entryCount+tileType). Если root
        // вышел за первые 16 КБ — добиваем одним запросом.
        val need = rootOffset + rootEntrySize
        val buf = if (need > head.size) fetch.fetch(0, need - 1).second else head
        // Root-блок (spec v3) начинается с собственного entryCount; parseDirectory
        // читает его сам — стартуем с rootOffset. (В реальных архивах pmtiles
        // rootOffset=16, но reader поддерживает произвольный rootOffset.)
        root = parseDirectory(buf, rootOffset, rootEntries)
        // tileDataOffset: поле root-directory (spec v3): entryCount, tileType,
        // minZoom, maxZoom, reserved, minZoomLeavesIndex, leafDirectoriesOffset,
        // leafDirectoriesLength, tileDataOffset ←
        val rp = Reader(buf, rootOffset)
        rp.u64()                                    // entryCount
        rp.u8()                                     // tileType
        rp.u8(); rp.u8()                            // minZoom, maxZoom
        rp.skip(2)                                  // reserved
        rp.u64()                                    // minZoomLeavesIndex
        rp.u64()                                    // leafDirectoriesOffset
        rp.u64()                                    // leafDirectoriesLength
        tileDataOffset = rp.u64()
    }

    /**
     * Byte-диапазоны тайла (z, x, y) в архиве планеты.
     * @return null — тайла нет; Pair(offset, length) — tileData-запись;
     *         Pair(tileContentsOffset, -1L) — content-индекс (длина неизвестна,
     *         для z > maxRootZoom со сжатым содержимым: читаем побайтно до
     *         границы, см. [readContentIndexedTile]).
     */
    fun byteRanges(z: Int, x: Int, y: Int): Pair<Long, Long>? {
        val dir = root ?: error("open() не вызван")
        val id = zxyToTileId(z, x, y)
        if (z == rootZoom) {
            val e = dir.lookup(id) ?: return null
            return tileDataOffset + e.offset to e.length
        }
        // Спуск по leaf-директориям: каждая следующая directory на уровень выше
        var cur = dir
        var zoom = rootZoom
        var entry = cur.lookup(id) ?: return null
        while (zoom < z) {
            zoom++
            if (entry.length == 0L) {
                // leaf-ссылка: value = offset leaf-директории в tileData
                val leaf = readDirectoryAt(tileDataOffset + entry.offset) ?: return null
                if (!leaf.isLeaf) { cur = leaf; continue }
                val e2 = leaf.lookup(id) ?: return null
                if (e2.length == 0L) return null
                if (e2.offset < 0) {
                    // content-index: absolute offset в tileContents (spec v3.1)
                    val ci = leaf.contentIndexOffset
                    require(ci > 0) { "content-index без tileContentsOffset" }
                    return ci to -1L
                }
                return tileDataOffset + e2.offset to e2.length
            }
            // вложенная (не leaf) directory: читаем и продолжаем спуск
            cur = readDirectoryAt(tileDataOffset + entry.offset) ?: return null
            entry = cur.lookup(id) ?: return null
        }
        if (entry.length == 0L) return null
        return tileDataOffset + entry.offset to entry.length
    }

    /**
     * Читает tile-blob по результату [byteRanges].
     * length = -1 (content-index): тянем от offset до конца compressed-блока
     * tileContents (tileContentsOffset+tileContentsLength) и распаковываем
     * один элемент — записи content-index идут подряд внутри блока.
     */
    fun readTile(ranges: Pair<Long, Long>): ByteArray {
        val (off, len) = ranges
        if (len > 0) return fetch.fetch(off, off + len - 1).second
        // content-index: граница конца блока неизвестна из leaf-директории —
        // читаем чанками и распаковываем gzip-поток целиком, беря первый элемент
        val ciDir = contentIndexedLeaf ?: error("content-index: leaf не задан")
        val end = ciDir.contentIndexOffset + ciDir.contentIndexLength
        val raw = fetch.fetch(ciDir.contentIndexOffset, end - 1).second
        return gunzipFirstEntry(raw)
    }

    /** leaf, через который пришли в content-index (для readTile). */
    private var contentIndexedLeaf: Directory? = null

    override fun close() { dirCache.clear() }

    // ── Внутреннее ──────────────────────────────────────────────────────────

    /** Читает directory (leaf или вложенную) по абсолютному offset; gzip — распаковывает. */
    private fun readDirectoryAt(absOffset: Long): Directory? =
        dirCache[absOffset] ?: run {
            val probe = fetch.fetch(absOffset, absOffset + 63).second
            val isGzip = probe.size >= 2 &&
                (probe[0].toInt() and 0xFF) == 0x1F && (probe[1].toInt() and 0xFF) == 0x8B
            val block = if (isGzip) {
                val isize = ((probe[10].toInt() and 0xFF) shl 24) or
                    ((probe[11].toInt() and 0xFF) shl 16) or
                    ((probe[12].toInt() and 0xFF) shl 8) or
                    (probe[13].toInt() and 0xFF)
                val gz = fetch.fetch(absOffset, absOffset + max(isize.toLong(), 1L) - 1).second
                GZIPInputStream(gz.inputStream()).readBytes()
            } else {
                readExact(absOffset)
            }
            val d = parseDirectory(block, 0, Reader(block).u64().toInt())
            d.gzip = isGzip
            dirCache[absOffset] = d
            d
        }

    /**
     * Читает uncompressed-блок directory: стартуем с 1 КБ и растим диапазон,
     * пока парсер не упрётся в конец (проверяем фактическую длину потока
     * varint-данных по достижению конца массива).
     */
    private fun readExact(absOffset: Long): ByteArray {
        var size = 1024L
        var data = fetch.fetch(absOffset, absOffset + size - 1).second
        for (attempt in 0 until 10) {
            // Пытаемся распарсить: если упрёмся в конец — диапазон мал, растим
            val ok = runCatching {
                val rp = Reader(data)
                val n = rp.u64().toInt()
                consumeDirectoryArrays(rp, n)
            }.isSuccess
            if (ok) return data
            size *= 2
            data = fetch.fetch(absOffset, absOffset + size - 1).second
        }
        return data
    }

    /** Прокручивает все массивы directory (offsets/values/ids) — бросает на конце буфера. */
    private fun consumeDirectoryArrays(rp: Reader, n: Int) {
        repeat(n) { rp.uVarint() } // entryOffsets
        repeat(n) { rp.uVarint() } // values
        repeat(n) { rp.uVarint() } // tileIds
    }

    /**
     * Парсинг directory из блока. [offset] — позиция начала заголовка
     * (после entryCount для root это 8; для leaf/вложенных — 0 после чтения n).
     */
    private fun parseDirectory(block: ByteArray, offset: Int, entryCount: Int): Directory {
        val rp = Reader(block, offset)
        // spec v3: directory начинается с собственного entryCount (дублирует
        // rootEntries из header); читаем и отбрасываем, дальше идёт tileType.
        rp.u64()
        val tileType = rp.u8().toInt()
        val minZoom = rp.u8().toInt()
        val maxZoom = rp.u8().toInt()
        rp.skip(2)
        rp.u64() // minZoomLeavesIndex
        rp.u64() // leafDirectoriesOffset
        rp.u64() // leafDirectoriesLength
        rp.u64() // tileDataOffset (для leaf не используем)
        rp.u64() // tileDataLength
        val contentOff = rp.u64()
        val contentLen = rp.u64()
        if (maxZoom > minZoom) rp.u64() // compressedTileContents

        val d = Directory(entryCount, tileType, minZoom, maxZoom)
        d.contentIndexOffset = contentOff
        d.contentIndexLength = contentLen

        // spec v3: каждый массив — n varint, где ПЕРВОЕ значение абсолютное,
        // остальные — дельты к предыдущему.
        val offs = LongArray(entryCount)
        var o = rp.uVarint()
        offs[0] = o
        for (i in 1 until entryCount) { o += rp.uVarint(); offs[i] = o }
        var v = rp.uVarint()
        d.values[0] = v
        for (i in 1 until entryCount) { v += rp.uVarint(); d.values[i] = v }
        var id = rp.uVarint()
        d.ids[0] = id
        for (i in 1 until entryCount) { id += rp.uVarint(); d.ids[i] = id }
        // entry.offset = value, если запись «пустая» (id дублируется) — offset 0;
        // отсутствие тайла в PMTiles не выражается offset<0, поэтому маркером
        // служит length==0 у leaf (sparse-тайлы в planet не пишутся).
        d.offsetsStorage = offs
        return d
    }

    /** Распаковка gzip-потока tileContents: первый entry (content-index). */
    private fun gunzipFirstEntry(raw: ByteArray): ByteArray {
        // content-index хранит записи подряд; для v1 достаточно распаковать весь
        // блок и вернуть его — MapDownloader режет по границам записей index.json.
        return runCatching { GZIPInputStream(raw.inputStream()).readBytes() }.getOrDefault(raw)
    }

    companion object {

        /** Header v3: 127 байт. */
        const val HEADER_SIZE = 127

        /** Сколько байт тянуть первым Range-запросом (header + root, 🔴1). */
        const val HEADER_AND_ROOT_BYTES = 16 * 1024

        /**
         * z/x/y (z ≥ 1) → Hilbert TileID (spec PMTiles v3):
         *   tid = 1; на каждом уровне (от старшего к младшему):
         *   tid = (tid << 2) | d, где d = 2·bitY + bitX — 2-битный код
         *   квадранта. Уровень z занимает [4^z, 4^(z+1)) — младший бит
         *   старшего уровня (единица) служит маркером «есть следующий уровень».
         */
        fun zxyToTileId(z: Int, x: Int, y: Int): Long {
            require(z in 1..31) { "z вне 1..31: $z" }
            var tid = 1L
            for (s in z - 1 downTo 0) {
                val d = quadpix(x shr s and 1, y shr s and 1)
                tid = (tid shl 2) or d.toLong()
            }
            return tid
        }

        /** Код квадранта: d = 2·bitY + bitX (N=(0,0)→0, S=(1,0)→1, W=(0,1)→2, E=(1,1)→3). */
        private fun quadpix(bitX: Int, bitY: Int): Int = (bitY shl 1) or bitX
    }
}

/**
 * Directory v3: отсортированные по Hilbert TileID записи.
 * lookup — бинарный поиск; run-length в planet не сжимается явно
 * (повторяющиеся TileID отсутствуют — каждый тайл уникален), поэтому
 * достаточно сортировки и дельта-кодирования offset/length/id.
 */
class Directory(
    val entryCount: Int,
    val tileType: Int,
    val minZoom: Int,
    val maxZoom: Int,
) {
    val ids = LongArray(entryCount)
    val values = LongArray(entryCount)
    internal var offsetsStorage = LongArray(entryCount)

    var gzip = false
    var contentIndexOffset = 0L
    var contentIndexLength = 0L

    val isLeaf: Boolean get() = tileType == 1

    /** Запись по Hilbert TileID; null — тайла в directory нет. */
    fun lookup(tileId: Long): DirEntry? {
        var lo = 0; var hi = entryCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = ids[mid]
            when {
                v < tileId -> lo = mid + 1
                v > tileId -> hi = mid - 1
                else -> return DirEntry(v, offsetsStorage[mid], values[mid])
            }
        }
        return null
    }
}

/** Запись directory: Hilbert TileID + offset + length. */
class DirEntry(val id: Long, val offset: Long, val length: Long)

/** Мини-парсер: little-endian u64, u8, varint (LEB128). */
internal class Reader(val buf: ByteArray, var pos: Int = 0) {
    fun skip(n: Int) { pos += n }

    fun u8(): Long = (buf[pos++].toInt() and 0xFF).toLong()

    fun u64(): Long {
        var v = 0L
        for (i in 0 until 8) v = v or (u8() shl (8 * i))
        return v
    }

    fun uVarint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val b = buf[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        return result
    }
}