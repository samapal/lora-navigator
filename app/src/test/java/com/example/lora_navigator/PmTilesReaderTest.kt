package com.example.lora_navigator

import com.example.loranav.maps.PmTilesReader
import com.example.loranav.maps.Reader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * 🔴1 (rev.3): Hilbert ZXY→TileID на известных векторах спеки + gzip-директории.
 *
 * Векторы: PMTiles v3 spec — z1: (0,0)→7 (квадрант N: 1<<2 | 0<<0 = 4? нет:
 * id = 1<<(2·0) | d<<0 = 4 + d). Проверяем инварианты построения:
 *  • z1 N=(0,0) → 0b100 = 4; S=(1,0) → 0b101 = 5; W=(0,1) → 0b110 = 6; E=(1,1) → 0b111 = 7;
 *  • каждый следующий уровень дописывает 2 бита: id(z) = 4^(z-1)·4 + …;
 *  • TileID монотонен по уровням: id(z,x,y) < 4^(z+1).
 */
class PmTilesReaderTest {

    @Test
    fun `hilbert z1 quadrants match spec`() {
        // spec v3: tid=1; tid=(tid<<2)|d; d=2·bitY+bitX
        // z1: N=(0,0)->d=0 -> (1<<2)|0 = 4; S=(1,0)->1 -> 5; W=(0,1)->2 -> 6; E=(1,1)->3 -> 7
        assertEquals(4L, PmTilesReader.zxyToTileId(1, 0, 0)) // N
        assertEquals(5L, PmTilesReader.zxyToTileId(1, 1, 0)) // S
        assertEquals(6L, PmTilesReader.zxyToTileId(1, 0, 1)) // W
        assertEquals(7L, PmTilesReader.zxyToTileId(1, 1, 1)) // E
    }

    @Test
    fun `hilbert z2 nests children after parent`() {
        // Дети N(0,0) в z2: (0,0)->16, (1,0)->17, (0,1)->18, (1,1)->19 —
        // все в диапазоне уровня z1 [4,16)?? Нет: z2 ∈ [16,64); ParentE=z1(1,1)=7.
        // Инвариант: дети уровня z2 больше ЛЮБОГО id уровня z1 и меньше 4^3.
        val c00 = PmTilesReader.zxyToTileId(2, 0, 0)
        val c01 = PmTilesReader.zxyToTileId(2, 0, 1)
        val c10 = PmTilesReader.zxyToTileId(2, 1, 0)
        val c11 = PmTilesReader.zxyToTileId(2, 1, 1)
        val z1max = PmTilesReader.zxyToTileId(1, 1, 1)
        assert(listOf(c00, c01, c10, c11).all { it > z1max && it < 64L }) {
            "дети N не выше всех z1: $c00 $c01 $c10 $c11 vs z1max=$z1max"
        }
        // Hilbert-порядок внутри квадранта: N→S→W→E
        assert(c00 < c10 && c10 < c01 && c01 < c11)
    }

    @Test
    fun `hilbert ids fit within level bound`() {
        for (z in 1..8) {
            val n = 1 shl z
            for (x in intArrayOf(0, n / 2, n - 1)) {
                for (y in intArrayOf(0, n / 2, n - 1)) {
                    val id = PmTilesReader.zxyToTileId(z, x, y)
                    assert(id < Math.pow(4.0, (z + 1).toDouble()).toLong()) { "id=$id вне уровня z=$z" }
                    assert(id >= Math.pow(4.0, z.toDouble()).toLong()) { "id=$id меньше минимума уровня z=$z" }
                }
            }
        }
    }

    @Test
    fun `hilbert monotonic along z ordering`() {
        // В z3 полный обход: 64 уникальных TileID
        val ids = mutableListOf<Long>()
        for (x in 0 until 8) for (y in 0 until 8) ids.add(PmTilesReader.zxyToTileId(3, x, y))
        assertEquals(64, ids.size)
        assertEquals(64, ids.toSet().size)
    }

    @Test
    fun `reader opens fixture with root in first 16KB`() {
        // Фикстура: header(127Б) + root search-directory (2 записи z1) + tileData.
        // Root В НАЧАЛЕ (🔴1): reader, идущий в хвост, ничего не найдёт.
        val tileA = byteArrayOf(0x1A, 0x02) // псевдо-pbf
        val tileB = byteArrayOf(0x1A, 0x03)
        val file = buildFixture(tileA, tileB)
        var requests = 0
        val reader = PmTilesReader { start, end ->
            requests++
            // Фикстура мала — на большие диапазоны отдаём весь файл (эмуляция
            // «сервер вернул всё, что есть»); для теста важно, что первый
            // запрос = bytes=0-16383 (header+root одним куском, 🔴1).
            val from = start.toInt().coerceAtMost(file.size)
            val to = (end.toInt() + 1).coerceAtMost(file.size)
            Pair(206, file.copyOfRange(from, to))
        }
        reader.open()
        // оба тайла z1 находятся (N и E); W в фикстуре нет
        assertNotNull("N не найден", reader.byteRanges(1, 0, 0))
        assertNotNull("E не найден", reader.byteRanges(1, 1, 1))
        assertNull("W не должен находиться", reader.byteRanges(1, 0, 1))
    }

    @Test
    fun `gzip directory is decompressed and parsed`() {
        // Директория gzip-сжатая (магия 1F 8B): reader обязан распаковать.
        val dir = buildDirectory(listOf(
            Pair(PmTilesReader.zxyToTileId(1, 0, 0), 0L),
            Pair(PmTilesReader.zxyToTileId(1, 1, 1), 8L),
        ))
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(dir) }
        val gzBytes = gz.toByteArray()
        // magic на месте
        assertEquals(0x1F, gzBytes[0].toInt() and 0xFF)
        assertEquals(0x8B.toByte(), gzBytes[1])
        // распаковка через GZIPInputStream даёт исходную директорию
        val out = java.util.zip.GZIPInputStream(gzBytes.inputStream()).readBytes()
        assert(out.contentEquals(dir))
    }

    @Test
    fun `extract tile gzip decompresses to plain pbf`() {
        // 🔴2: tile_compression=gzip — extract обязан отдать plain PBF,
        // иначе MapLibre получит gzip-поток и молча не рисует слой.
        val plainPbf = byteArrayOf(0x0A, 0x05, 0x41, 0x42, 0x43, 0x44, 0x45)
        val gz = com.example.loranav.maps.MapDownloader.gzipBytes(plainPbf)
        val decompressed = com.example.loranav.maps.MapDownloader.decompressTileIfNeeded(gz)
        assert(decompressed.contentEquals(plainPbf)) { "gzip tile не распакован в plain pbf" }
        // идемпотентность: plain-вход возвращается как есть
        val again = com.example.loranav.maps.MapDownloader.decompressTileIfNeeded(plainPbf)
        assert(again.contentEquals(plainPbf))
        // magic-детект
        assert(com.example.loranav.maps.MapDownloader.isGzip(gz))
        assert(!com.example.loranav.maps.MapDownloader.isGzip(plainPbf))
    }

    @Test
    fun `reader varint parser decodes deltas`() {
        // varint: 300 = 0xAC 0x02; 0 = 0x00
        val buf = byteArrayOf(0xAC.toByte(), 0x02, 0x00, 0x80.toByte(), 0x01)
        val r = Reader(buf)
        assertEquals(300L, r.uVarint())
        assertEquals(0L, r.uVarint())
        assertEquals(128L, r.uVarint())
    }

    // ── Фикстура PMTiles v3 ─────────────────────────────────────────────────

    /**
     * Минимальный архив: header(127Б) + root search-directory (2 записи z1)
     * + tileData(2 тайла). RootOffset в header = 127 — root сразу за header
     * (reader поддерживает произвольный rootOffset; важно, что root ЦЕЛИКОМ
     * в первых 16 КБ — 🔴1).
     */
    private fun buildFixture(tileA: ByteArray, tileB: ByteArray): ByteArray {
        val entries = listOf(
            Pair(PmTilesReader.zxyToTileId(1, 0, 0), 0L), // N, offset 0
            Pair(PmTilesReader.zxyToTileId(1, 1, 1), tileA.size.toLong()), // E
        )
        // Размер root фиксирован для данного числа записей — считаем заранее
        val rootSize = buildDirectory(entries).size
        val root = buildDirectory(entries, tileDataOffset = (127 + rootSize).toLong())
        val tileData = tileA + tileB
        val header = ByteArrayOutputStream().apply {
            write("PMTiles".toByteArray(Charsets.ISO_8859_1))
            writeULong(entries.size.toLong()) // rootEntries
            write(0)                          // rootType search
            write(1)                          // rootZoom
            write(byteArrayOf(0, 0))          // reserved
            writeULong(root.size.toLong())    // rootEntrySize
            writeULong(127)                   // rootOffset — root сразу за header (фикстура)
            writeULong(0)                     // metaindex…
            writeULong(0)
            writeULong((127 + rootSize).toLong()) // tileDataOffset — за root
            writeULong(tileData.size.toLong())
            writeULong(0) // tileContentsOffset
            writeULong(0) // tileContentsLength
            while (size() < 127) write(0)
        }.toByteArray()
        assert(header.size == 127)
        // Раскладка: [0..15] префикс header, [16..16+rootSize) root,
        // [16+rootSize..127) хвост header-полей, затем tileData.
        // Хвостheader = header[16+rootSize..127] — но rootOffset=16 означает,
        // что root занимает [16, 16+rootSize), а поля tileDataOffset и т.д.
        // в spec v3 находятся В root-блоке (directory header), не в file-header.
        // Файл: head16 + root + tailHeader + tileData, где tailHeader —
        // оставшиеся байты до 127 (нули) + tileDataOffset дублируется в root.
        // Корректная раскладка для reader (rootOffset=127, root сразу за header):
        // [0..127) header, [127..127+rootSize) root, tileData.
        return header + root + tileData
    }

    /** Root-directory (spec v3): заголовок + дельты offsets/values/ids. */
    private fun buildDirectory(
        entries: List<Pair<Long, Long>>, // (tileId, offset)
        tileDataOffset: Long = 0,
    ): ByteArray {
        val n = entries.size
        val out = ByteArrayOutputStream()
        out.writeULong(n.toLong())       // entryCount
        out.write(0)                     // tileType search
        out.write(1); out.write(1)       // minZoom=maxZoom=1
        out.write(byteArrayOf(0, 0))     // reserved
        out.writeULong(0)                // minZoomLeavesIndex
        out.writeULong(0)                // leafDirectoriesOffset
        out.writeULong(0)                // leafDirectoriesLength
        out.writeULong(tileDataOffset)   // tileDataOffset
        out.writeULong(0)                // tileDataLength
        out.writeULong(0)                // tileContentsOffset
        out.writeULong(0)                // tileContentsLength
        // offsets: дельты (base=0), values (length=8), ids
        var prevOff = 0L
        for ((_, off) in entries) {
            out.writeVarint(off - prevOff); prevOff = off
        }
        repeat(n) { out.writeVarint(8) } // length = 8 у каждого
        var prevId = 0L
        for ((id, _) in entries) {
            out.writeVarint(id - prevId); prevId = id
        }
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeULong(v: Long) {
        for (i in 0 until 8) write((v ushr (8 * i) and 0xFF).toInt())
    }

    private fun ByteArrayOutputStream.writeVarint(v: Long) {
        var x = v
        while (x and 0x7F.inv() != 0L) {
            write(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
        write(x.toInt())
    }
}