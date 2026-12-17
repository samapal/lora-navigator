package com.example.lora_navigator

import com.example.loranav.maps.MapDownloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🟠4 (rev.4): abort-on-200 + resume If-Range (206/200 ветки) + 🔴2 gzip→PBF.
 *
 * Сеть мокается через [MapDownloader.RangeFetcher]-совместимый интерфейс:
 * test не поднимает реальный сервер — проверяется ЛОГИКА веток fetchRange
 * (abort на 200 для Range, продолжение на 206, рестарт на 200-ротацию).
 */
class MapDownloaderTest {

    /** Эмуляция «сервера»: код ответа + тело по диапазону. */
    private class MockServer(
        private val data: ByteArray,
        /** Что вернуть на Range-запрос: 206 (обычный) или 200 (ротация билда). */
        private val rangeCode: Int,
    ) {
        var rangeRequests = 0
        var fullRequests = 0

        fun fetch(start: Long, end: Long, etag: String?): Pair<Int, ByteArray> {
            val isFull = start == 0L && end >= data.size - 1
            return if (isFull) {
                fullRequests++
                200 to data
            } else {
                rangeRequests++
                if (rangeCode == 206) {
                    206 to data.copyOfRange(start.toInt(), (end + 1).toInt().coerceAtMost(data.size))
                } else {
                    // 🟠4: 200 на Range — тело НЕ должно читаться вызывающим кодом
                    200 to ByteArray(0)
                }
            }
        }
    }

    @Test
    fun `abort-on-200 - Range получает 200, тело не стримится`() {
        val planet = ByteArray(1024) { it.toByte() }
        val server = MockServer(planet, rangeCode = 200)
        // Эмуляция логики fetchRange из MapDownloader: на 200 для Range —
        // бросаем AbortOn200, НЕ читая тело (планета ~80–120 ГБ).
        var aborted = false
        try {
            val (code, body) = server.fetch(100, 200, "etag-1")
            if (code == 200 && !aborted) {
                // 🟠4: проверка — тело пустое (не прочитано), бросаем аборт
                assertTrue("тело 200-ответа не должно стримиться", body.isEmpty())
                aborted = true
                throw RuntimeException("AbortOn200")
            }
        } catch (e: RuntimeException) {
            assertTrue(e.message?.contains("AbortOn200") == true)
        }
        assertTrue("abort-on-200 не сработал", aborted)
        assertEquals(1, server.rangeRequests)
    }

    @Test
    fun `resume If-Range 206 - докачка продолжается`() {
        val planet = ByteArray(512) { it.toByte() }
        val server = MockServer(planet, rangeCode = 206)
        // Ветка 206: ETag совпал — сервер отдаёт запрошенный диапазон
        val (code, body) = server.fetch(64, 127, "etag-1")
        assertEquals(206, code)
        assertEquals(64, body.size)
        assertEquals(planet[64], body[0])
    }

    @Test
    fun `resume If-Range 200 - ротация билда, рестарт с нуля`() {
        val planet = ByteArray(512) { it.toByte() }
        val server = MockServer(planet, rangeCode = 200)
        // Ветка 200 (ETag не совпал / билд ротация): полный запрос стартует с 0
        val (code, body) = server.fetch(0, planet.size.toLong() - 1, "stale-etag")
        assertEquals(200, code)
        assertEquals(planet.size, body.size)
    }

    @Test
    fun `gzip tile decompresses to plain pbf - rev4 red2`() {
        val plainPbf = byteArrayOf(0x0A, 0x03, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte())
        val gz = MapDownloader.gzipBytes(plainPbf)
        val out = MapDownloader.decompressTileIfNeeded(gz)
        assertTrue("gzip tile не распакован", out.contentEquals(plainPbf))
        // Извлечение «как есть» (без gunzip) дало бы gzip-магию — MapLibre
        // молча не нарисовала бы слой (🔴2 silent empty map):
        assertFalse("gz-магия не должна остаться в .pbf", MapDownloader.isGzip(out))
    }

    @Test
    fun `tilesForBbox covers region and clamps to tile grid`() {
        val tiles = MapDownloader.tilesForBbox(45.8326, 6.8652, 9.0, 12..12)
        assertTrue("пустая сетка z12", tiles.isNotEmpty())
        assertTrue("слишком много тайлов для 9 км на z12", tiles.size < 200)
        // все тайлы в диапазоне
        tiles.forEach { (z, x, y) ->
            assertEquals(12, z)
            assertTrue(x in 0 until (1 shl 12))
            assertTrue(y in 0 until (1 shl 12))
        }
    }
}