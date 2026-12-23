package com.example.lora_navigator

import com.example.loranav.maps.DemRaster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Юнит-тесты ЧИСТОЙ растровой математики DEM ([DemRaster]).
 *
 * Жёсткое правило проекта: НИКАКОГО android.graphics.Bitmap/Canvas в JVM-тестах
 * (падают на Stub!). Здесь только IntArray/FloatArray/Double.
 */
class DemRasterTest {

    // ── Terrarium: декод ───────────────────────────────────────────────────

    /** Пиксель (14,254) эталонного тайла 12/2504/1432: RGB(128,31,128) → 31.50 м. */
    @Test
    fun `декод эталонного пикселя даёт 31_50 м`() {
        val argb = intArrayOf((0xFF shl 24) or (128 shl 16) or (31 shl 8) or 128)
        val h = DemRaster.decodeTerrariumPixels(argb, size = 1)
        assertEquals(31.50f, h[0], 1e-4f)
    }

    /** Round-trip: encode → decode ≤ 1/256 м на всём диапазоне высот. */
    @Test
    fun `round-trip encode-decode в пределах 1-256 м`() {
        val samples = doubleArrayOf(
            -430.0, -100.0, -0.5, 0.0, 0.001, 0.00390625, // 1/256 м
            31.0, 31.5, 100.0, 8848.0, -400.0, 5000.0,
        )
        for (h in samples) {
            val (r, g, b) = DemRaster.encodeTerrarium(h)
            val packed = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            val decoded = DemRaster.decodeTerrariumPixels(intArrayOf(packed), size = 1)[0]
            assertTrue(
                "round-trip $h → RGB($r,$g,$b) → $decoded вышел за 1/256 м",
                abs(decoded.toDouble() - h) <= 1.0 / 256.0 + 1e-9,
            )
        }
    }

    /** void / NaN → RGB(0,0,0), и декод возвращает NaN по порогу −32000. */
    @Test
    fun `void и NaN кодируются в нулевой RGB и декодируются в NaN`() {
        for (h in listOf(Double.NaN, -32768.0, -40000.0)) {
            val (r, g, b) = DemRaster.encodeTerrarium(h)
            assertEquals("RGB должен быть (0,0,0) для $h", 0, r)
            assertEquals(0, g)
            assertEquals(0, b)
        }
        // Декод RGB(0,0,0) = 0*256+0+0-32768 = -32768 ≤ -32000 → NaN.
        val decoded = DemRaster.decodeTerrariumPixels(
            intArrayOf((0xFF shl 24)), size = 1,
        )
        assertTrue("RGB(0,0,0) должен декодироваться в NaN", decoded[0].isNaN())
    }

    /** Порог −32000: h ≤ −32000 → NaN, h > −32000 → валидно. */
    @Test
    fun `порог sentinel -32000 траксуется как no-data`() {
        // h = -32001 ≤ -32000 → NaN. Кодируем как Terrarium и декодируем обратно.
        val atThreshold = DemRaster.encodeTerrariumRgb(-32001.0)
        assertTrue(
            "h=-32001 должен декодироваться в NaN",
            DemRaster.decodeTerrariumPixels(intArrayOf(atThreshold), 1)[0].isNaN(),
        )
        // h = -31999 > -32000 → валидное значение.
        val above = DemRaster.encodeTerrariumRgb(-31999.0)
        assertTrue(
            "h=-31999 должен остаться валидным",
            !DemRaster.decodeTerrariumPixels(intArrayOf(above), 1)[0].isNaN(),
        )
    }

    /**
     * Carry: B переполняется в G, G — в R.
     *
     * B = floor(frac*256 + 0.5)Reach 256 при frac > 255.5/256, то есть когда
     * дробная часть v Close к 1.0. Шаг перебора — 1/1024 м, чтобы гарантированно
     * попасть в узкое окно (1/512 даёт только чётные frac и пропускает ветку).
     */
    @Test
    fun `carry переносит переполнение B в G и G в R`() {
        var carrySeen = false
        // Перебираем v Close к целому сверху: h = k - d, где d ∈ (0, 1/512).
        for (k in 1..50) {
            for (step in 1..20) {
                val d = step / 2048.0            // 1/2048 м шаг → frac попадает в окно
                val h = k - d
                val v = h + DemRaster.TERRARIUM_OFFSET
                val frac = (v - Math.floor(v)) * 256.0
                if (frac <= 255.5) continue

                val (r, g, b) = DemRaster.encodeTerrarium(h)
                assertTrue("B должен быть в 0..255 после carry (h=$h)", b in 0..255)
                assertTrue("G должен быть в 0..255 после carry (h=$h)", g in 0..255)
                // Round-trip после carry остаётся точным в пределах 1/256 м.
                val packed = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                val back = DemRaster.decodeTerrariumPixels(intArrayOf(packed), 1)[0]
                assertTrue(
                    "carry h=$h → RGB($r,$g,$b) → $back не точен",
                    abs(back.toDouble() - h) <= 1.0 / 256.0 + 1e-9,
                )
                carrySeen = true
            }
            if (carrySeen) break
        }
        assertTrue("не удалось попасть в ветку carry B", carrySeen)
    }

    /**
     * Carry G → R: h, при котором G=255 и B переполняется, даёт G=0 и R+1.
     * Проверяем, что инкремент действительно происходит, а не теряется.
     */
    @Test
    fun `carry G инкрементирует R и не теряет значение`() {
        // R=254, G=255, B→256 ⇒ после carry R=255, G=0, B=0.
        val h = 254.0 * 256 + 255 + 255.9 / 256.0 - DemRaster.TERRARIUM_OFFSET
        val (r, g, b) = DemRaster.encodeTerrarium(h)
        assertEquals("R должен вырасти до 255 после carry G", 255, r)
        assertEquals("G должен обнулиться после carry", 0, g)
        assertEquals(0, b)
        // Декод восстановит h с точностью 1/256 м.
        val packed = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        val back = DemRaster.decodeTerrariumPixels(intArrayOf(packed), 1)[0]
        assertTrue(
            "carry G: $h → $back не точен",
            abs(back.toDouble() - h) <= 1.0 / 256.0 + 1e-9,
        )
    }

    /** Carry G → R: h чуть ниже границ, где G=256. */
    @Test
    fun `carry G переносится в R и значение остаётся в 0-255`() {
        // R=255, G=255, B=255 → максимальное значение; h = 255*256+255+255/256-32768
        val maxH = 255.0 * 256 + 255 + 255 / 256.0 - DemRaster.TERRARIUM_OFFSET
        val (r, g, b) = DemRaster.encodeTerrarium(maxH)
        assertEquals(255, r)
        assertEquals(255, g)
        assertEquals(255, b)
        // Переполнение не должно выбрасывать значения за 0..255 (clamp).
        val big = DemRaster.encodeTerrarium(1.0e9)
        assertTrue(big.first in 0..255 && big.second in 0..255 && big.third in 0..255)
    }

    // ── Нарезка квадрантов ─────────────────────────────────────────────────

    /** Квадрант-маппинг: (z,x,y) → родитель (z−1, x/2, y/2) и (dx,dy)=(x%2,y%2). */
    @Test
    fun `квадрант-маппинг выходного тайла в родителя`() {
        // z13 тайлы должны порождаться родителями z12.
        val outputs = listOf(
            Triple(13, 5008, 2864), // dx=0, dy=0 → (12, 2504, 1432)
            Triple(13, 5009, 2864), // dx=1, dy=0 → (12, 2504, 1432)
            Triple(13, 5008, 2865), // dx=0, dy=1 → (12, 2504, 1432)
            Triple(13, 5009, 2865), // dx=1, dy=1 → (12, 2504, 1432)
        )
        val plan = DemRaster.planParents(outputs)

        // Дедуп сети: все 4 выходных тайла приходят от ОДНОГО родителя.
        assertEquals("родителей должен быть 1", 1, plan.parents.size)
        assertEquals(Triple(12, 2504, 1432), plan.parents[0])

        // N1: выходных тайлов записывается столько, сколько подано (без дыр).
        assertEquals("выходных тайлов должно быть 4", 4, plan.outputs.size)
        assertEquals(4, plan.outputParents.size)

        // Квадранты различаются и покрывают все 4 комбинации.
        val quadrants = plan.outputParents.map { it.second }.toSet()
        assertEquals(
            "должны быть все 4 квадранта",
            setOf(0 to 0, 1 to 0, 0 to 1, 1 to 1),
            quadrants,
        )
    }

    /** Пиксель квадранта (qx,qy) = source[(dy*256+qy)*512 + (dx*256+qx)] — без ресемплинга. */
    @Test
    fun `срез квадранта копирует пиксели без ресемплинга`() {
        val size = DemRaster.MAPTERHORN_PX
        val src = IntArray(size * size)
        // Каждый пиксель помечен своим индексом, чтобы проверить отображение.
        for (i in src.indices) src[i] = i

        for (dx in 0..1) for (dy in 0..1) {
            val q = DemRaster.sliceQuadrant(src, size, dx, dy)
            assertEquals(DemRaster.QUADRANT_PX * DemRaster.QUADRANT_PX, q.size)
            for (qy in 0 until 4) for (qx in 0 until 4) {
                val expected = src[(dy * 256 + qy) * size + (dx * 256 + qx)]
                val actual = q[qy * DemRaster.QUADRANT_PX + qx]
                assertEquals(
                    "квадрант($dx,$dy) пиксель($qx,$qy) скопирован неверно",
                    expected, actual,
                )
            }
        }
    }

    /** parentOf на z=0 → null (защита). */
    @Test
    fun `parentOf на z=0 возвращает null`() {
        assertNull(DemRaster.parentOf(0, 0, 0))
        assertNotNull(DemRaster.parentOf(1, 2, 3))
    }

    // ── Формула сетки: регрессии N2 (метры) и U1 (радианы) ─────────────────

    /**
     * N2: размах сетки должен быть РОВНО sizeKm, а не 9 метров.
     * Ловит деление км на м/град без перевода (1000× ошибка).
     */
    @Test
    fun `размах сетки равен sizeKm, а не 1000 раз меньше`() {
        val lat0 = 47.4877
        val lon0 = 40.0806
        val sizeKm = 9.0
        val g = DemRaster.gridGeometry(lat0, lon0, sizeKm)

        // Размах по широте: (gridN−1)*dLat, в метрах.
        val spanLatMeters = (g.gridN - 1) * g.dLat * DemRaster.M_PER_DEG_LAT
        assertEquals("размах по широте ≠ sizeKm", sizeKm * 1000.0, spanLatMeters, 1.0)

        // Размах по долготе: (gridN−1)*dLon*cos(lat0), в метрах.
        val cosLat = Math.cos(Math.toRadians(lat0))
        val spanLonMeters =
            (g.gridN - 1) * g.dLon * DemRaster.M_PER_DEG_LON_EQUATOR * cosLat
        assertEquals("размах по долготе ≠ sizeKm", sizeKm * 1000.0, spanLonMeters, 1.0)

        // Прямая проверка «не метры»: размах обязан быть больше километра.
        assertTrue("размах вышел за 1000× (метры вместо км)", spanLatMeters > 1000.0)
    }

    /** Симметрия: северная и южная кромки равноудалены от lat0. */
    @Test
    fun `сетка симметрична относительно lat0`() {
        val lat0 = 47.4877
        val g = DemRaster.gridGeometry(lat0, 40.0806, 9.0)
        val latSouth = DemRaster.gridLat(g, g.gridN - 1)
        val northOffset = g.latNorth - lat0
        val southOffset = lat0 - latSouth
        assertEquals(
            "север и юг должны быть равноудалены от lat0",
            northOffset, southOffset, 1e-12,
        )
    }

    /**
     * U1: cos в РАДИАНАХ. dLon > 0 и lonWest < lon0 < lonEast.
     * Ловит cos(47.4877 as rad) = −0.93455 (инвертирует долготу).
     */
    @Test
    fun `U1 сетка использует радианы и не инвертирует долготу`() {
        val lat0 = 47.4877
        val lon0 = 40.0806
        val g = DemRaster.gridGeometry(lat0, lon0, 9.0)

        assertTrue("dLat должен быть > 0", g.dLat > 0)
        assertTrue("dLon должен быть > 0 (U1: cos в радианах)", g.dLon > 0)

        val lonEast = DemRaster.gridLon(g, g.gridN - 1)
        assertTrue("lonEast должен быть восточнее lon0", lonEast > lon0)
        assertTrue("lonWest должен быть западнее lon0", g.lonWest < lon0)
        assertTrue("lonNorth(латNorth) должен быть севернее lat0", g.latNorth > lat0)

        // Контроль из уточнения U1: cos(toRadians(47.4877)) = +0.67575.
        val cosCorrect = Math.cos(Math.toRadians(47.4877))
        assertEquals(0.67575, cosCorrect, 1e-4)
        // И он ДOLЖЕН быть положительным — иначе знак dLon инвертируется.
        assertTrue("cos должен быть положительным на 47.4877", cosCorrect > 0)
    }

    /** gridN: clamp(round(sizeKm*1000/30), 111, 320). */
    @Test
    fun `gridN считается по формуле и клампится`() {
        assertEquals("9 км → 300", 300, DemRaster.gridGeometry(0.0, 0.0, 9.0).gridN)
        assertEquals("15 км → 500 → clamp 320", 320, DemRaster.gridGeometry(0.0, 0.0, 15.0).gridN)
        assertEquals("1 км → 33 → clamp 111", 111, DemRaster.gridGeometry(0.0, 0.0, 1.0).gridN)
        assertEquals("3 км → 100 → clamp 111", 111, DemRaster.gridGeometry(0.0, 0.0, 3.0).gridN)
        assertEquals("32 км → 1067 → clamp 320", 320, DemRaster.gridGeometry(0.0, 0.0, 32.0).gridN)
    }

    /**
     * Регрессия N4: tilesForBbox для 9 км на z10..13 = 30 тайлов, 15 км = 56.
     * Ловит завышенный подсчёт (мои «550») и ложный конфликт с MAX_TILES=250.
     */
    @Test
    fun `tilesForBbox считает 30 и 56 тайлов для 9 и 15 км`() {
        val z10to13 = 10..13
        val nine = com.example.loranav.maps.MapDownloader.tilesForBbox(
            47.4877, 40.0806, 9.0, z10to13,
        )
        val fifteen = com.example.loranav.maps.MapDownloader.tilesForBbox(
            47.4877, 40.0806, 15.0, z10to13,
        )
        assertEquals("9 км z10..13 = 30 тайлов", 30, nine.size)
        assertEquals("15 км z10..13 = 56 тайлов", 56, fifteen.size)

        // Предохранитель MAX_TILES=250 не срабатывает (ложная N4 снята).
        assertTrue("9 км не должен упираться в MAX_TILES", nine.size <= 250)
        assertTrue("15 км не должен упираться в MAX_TILES", fifteen.size <= 250)

        // Контроль из TileStore: z10..14 = 66 (9 км) — сверяем формулу.
        val sixtysix = com.example.loranav.maps.MapDownloader.tilesForBbox(
            47.4877, 40.0806, 9.0, 10..14,
        )
        assertEquals("9 км z10..14 = 66 тайлов (комментарий TileStore)", 66, sixtysix.size)
    }

    /** Родителей для 9 км z10..13: не больше, чем выходных, и все ≤ z12. */
    @Test
    fun `все родители Mapterhorn не выше z12`() {
        val outputs = com.example.loranav.maps.MapDownloader.tilesForBbox(
            47.4877, 40.0806, 9.0, 10..13,
        )
        val plan = DemRaster.planParents(outputs)
        for ((z, _, _) in plan.parents) {
            assertTrue(
                "родитель z=$z выше ${DemRaster.MAPTERHORN_MAX_ZOOM} — Mapterhorn вернёт 404",
                z <= DemRaster.MAPTERHORN_MAX_ZOOM,
            )
        }
        // N1: дедуп только сети — выходных тайлов ровно столько, сколько в outputs.
        assertEquals(plan.outputs.size, plan.outputParents.size)
    }
}