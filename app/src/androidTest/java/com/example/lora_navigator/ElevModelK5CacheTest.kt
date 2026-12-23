package com.example.lora_navigator

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.loranav.maps.ElevModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * K5 Instrumented test: verifies LruCache hit with real android.util.LruCache.
 *
 * Unlike JVM unit tests where LruCache is stubbed, this test runs on device
 * with real LruCache implementation, proving that data class TileKey enables
 * cache hits and reduces decoder calls from ~4000 to 1 for 1024 points in one tile.
 */
@RunWith(AndroidJUnit4::class)
class ElevModelK5CacheTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        tempDir = File(context.cacheDir, "elevmodel_k5_cache_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
    }

    @Test
    fun cacheHit_1024PointsInOneTile_decoderCalledOnce() {
        // Arrange: create a fake tile file and counting decoder
        val decoderCalls = AtomicInteger(0)
        val countingDecoder: (File) -> FloatArray? = {
            decoderCalls.incrementAndGet()
            // Return fixed height 10m for all pixels
            FloatArray(256 * 256) { 10f }
        }

        // Create tile structure: dem/13/5008/2864.png
        val tileZ = 13
        val tileX = 5008
        val tileY = 2864
        val tileFile = File(tempDir, "dem/$tileZ/$tileX/$tileY.png")
        tileFile.parentFile?.mkdirs()
        tileFile.createNewFile()

        // Act: create ElevModel with counting decoder and sample 1024 points
        val model = ElevModel(tempDir, decoder = countingDecoder)

        // Sample 32x32 = 1024 points around the center of the tile
        val centerLat = 47.4877
        val centerLon = 40.0806
        val pointsPerSide = 32

        for (i in 0 until pointsPerSide) {
            for (j in 0 until pointsPerSide) {
                // Small offsets to stay within the same tile
                val lat = centerLat + (i.toDouble() - pointsPerSide / 2.0) * 0.00001
                val lon = centerLon + (j.toDouble() - pointsPerSide / 2.0) * 0.00001
                model.elevation(lat, lon, zoom = tileZ)
            }
        }

        // Assert: decoder should be called exactly ONCE (cache hit for all 1024 points)
        val actualCalls = decoderCalls.get()
        assertEquals(
            "K5 FAIL: decoder should be called 1 time (LruCache hit), but was called $actualCalls times. " +
            "This proves data class TileKey enables cache hits on real Android LruCache.",
            1,
            actualCalls
        )

        // Cleanup
        tempDir.deleteRecursively()
    }

    @Test
    fun tileKey_equality_sameCoordinates_areEqual() {
        // Verify that data class TileKey has proper equals/hashCode
        val key1 = ElevModel.TileKey(13, 5008, 2864)
        val key2 = ElevModel.TileKey(13, 5008, 2864)
        val key3 = ElevModel.TileKey(12, 2504, 1432)

        assertEquals("TileKey(13,5008,2864) must equal itself", key1, key2)
        assertEquals("hashCode must match", key1.hashCode(), key2.hashCode())
        assertTrue("Different TileKeys must not be equal", key1 != key3)
    }
}