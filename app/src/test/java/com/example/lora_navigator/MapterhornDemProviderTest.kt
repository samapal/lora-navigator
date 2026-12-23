package com.example.lora_navigator

import com.example.loranav.maps.MapterhornDemProvider
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BUG-4 FIX (FIX-4): sampleZoomFor — явный зум без молчаливой деградации.
 *
 * Запрошенный 13 остаётся 13. Если запрошенный зум выше нативного z13,
 * обрезаем сверху. Если ниже минимального DEM-зума (10), поднимаем снизу.
 */
class MapterhornDemProviderTest {

    /** BUG-4: sampleZoomFor(13) = 13 (запрошенный 13 остаётся 13). */
    @Test
    fun `sampleZoomFor 13 returns 13`() {
        assertEquals(13, MapterhornDemProvider.sampleZoomFor(13))
    }

    /** BUG-4: sampleZoomFor(14) = 13 (обрезаем сверху до нативного z13). */
    @Test
    fun `sampleZoomFor 14 clamps to 13`() {
        assertEquals(13, MapterhornDemProvider.sampleZoomFor(14))
    }

    /** BUG-4: sampleZoomFor(9) = 10 (поднимаем снизу до минимального DEM-зума). */
    @Test
    fun `sampleZoomFor 9 clamps to 10`() {
        assertEquals(10, MapterhornDemProvider.sampleZoomFor(9))
    }

    /** BUG-4: регрессия «не 12 при запрошенном 13» — sampleZoomFor(13) НЕ должен быть 12. */
    @Test
    fun `sampleZoomFor 13 does NOT degrade to 12`() {
        val zoom = MapterhornDemProvider.sampleZoomFor(13)
        assertEquals("sampleZoomFor(13) должен быть 13, а не 12", 13, zoom)
    }

    /** sampleZoomFor(10) = 10 (минимальный DEM-зум). */
    @Test
    fun `sampleZoomFor 10 returns 10`() {
        assertEquals(10, MapterhornDemProvider.sampleZoomFor(10))
    }

    /** sampleZoomFor(11) = 11 (в диапазоне). */
    @Test
    fun `sampleZoomFor 11 returns 11`() {
        assertEquals(11, MapterhornDemProvider.sampleZoomFor(11))
    }

    /** sampleZoomFor(12) = 12 (в диапазоне). */
    @Test
    fun `sampleZoomFor 12 returns 12`() {
        assertEquals(12, MapterhornDemProvider.sampleZoomFor(12))
    }
}