package com.example.lora_navigator

import com.example.loranav.maps.DemRaster
import com.example.loranav.maps.ElevEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * ФАЗА 2: байтовый PARITY формата `dem_grid.bin` v2 — писатель Kotlin ↔
 * читатель, повторяющий логику `bridge.js`.
 *
 * ## Зачем именно байтовый тест
 * Parity «формулы индексов» (Kotlin-функция ↔ JS-функция на одних и тех же
 * числах) НЕ ловит двух вещей:
 *
 * 1. **Endianness.** JS `DataView` по умолчанию BIG-endian. Если в каком-то
 *    одном чтении забыть `littleEndian=true`, остальные поля сойдутся «случайно»
 *    и общий ассерт «заголовок распарсился» это пропустит. Поэтому фикстур
 *    содержит SENTINEL-значения, которые при чтении как BE дают мусор на
 *    несколько порядков:
 *
 *    | Поле          | Значение (LE) | Прочитано как BE      |
 *    |---------------|---------------|-----------------------|
 *    | latNorth      | 47.4877       | ≈ 2.6e-91             |
 *    | dLat          | 2.6947e-4     | ≈ 1.6e-299            |
 *    | heights[0]    | 31.5          | 9.05e-41              |
 *    | heights[last] | −5.0          | −1.1e38               |
 *
 *    Каждое такое значение ассертится ОТДЕЛЬНЫМ assertEquals — падает сразу
 *    на первом расхождении, а не «где-то в середине сетки».
 *
 * 2. **Ориентация row0.** Асимметричная сетка (север высокий / юг низкий)
 *    делает зеркало визуально и численно другим: `heights[0]` (север, 31.5)
 *    и `heights[last]` (юг, −5.0) нельзя перепутать.
 *
 * ## Структура
 * - [buildV2File] — собирает фикстур в памяти; тест
 *   «сохранить фикстур для- ручного node- тестирования» кладёт его на диск
 *   (`build/`), чтобы можно было скормить Node.js:
 *   `node tools/verify_dem_v2.js app/build/dem_v2_fixture.bin`
 * - [pureKotlinReader] — ЧИТАТЕЛЬ, зеркалящий `bridge.js` байт-в-байт
 *   (те же офсеты, тот же LITTLE_ENDIAN, та же обработка rowOrder). Мы не
 *   вызываем [ElevEncoder.decode], потому что нужно проверить именно
 *   «набор офсетов/порядка полей», а не «писатель прочитал то, что сам написал»
 *   (это тавтология).
 * - Тесты v1-legacy: старый регион (без magic) должен читаться как
 *   SOUTH_FIRST и НЕ зеркалиться.
 *
 * Жёсткое правило проекта: НИКАКОГО android.graphics.Bitmap/Canvas — только
 * FloatArray/ByteArray/ByteBuffer.
 */
class DemV2ParityTest {

    // ── SENTINEL-константы фикстура ────────────────────────────────────────
    //
    // Регион 9×9 км вокруг (47.4877, 40.0806) — тот же, что в критерии
    // приёмки SPEC (golden vector 31.5±2 м). gridN для 9 км =
    // clamp(round(9000/30),111,320) = 300 → но для фикстура берём 111×111,
    // чтобы файл был компактным (111*111*4 + 68 ≈ 49 КБ).

    private companion object {
        /** Северная широта фикстура. НЕ круглое число → ловит BE-чтение. */
        const val SENT_LAT_NORTH = 47.4877

        /** Западная долгота фикстура. */
        const val SENT_LON_WEST = 40.0806

        /** Шаг по широте (град на юг), > 0. */
        const val SENT_DLAT = 2.6947e-4

        /** Шаг по долготе (град на восток), > 0. */
        const val SENT_DLON = 4.0431e-4

        /** Высота СЕВЕРНОГО угла (row0, col0) = 31.5 м (эталон SPEC). */
        const val SENT_H_NORTH = 31.5f

        /**
         * Высота ЮГ-ЗАПАДА (последняя строка, нулевой столбец) = −5.0 м.
         * Знакопеременная — чтобы север/юг нельзя было перепутать.
         */
        const val SENT_H_SOUTH = -5.0f

        /** Источник в заголовке (≤16 байт ASCII, zero-padded). */
        const val SENT_SOURCE = "mapterhorn"

        const val ROWS = 111
        const val COLS = 111

        /**
         * Индекс ЮГ-ЗАПАДА: последняя строка, нулевой столбец.
         * Здесь лежит ровно SENT_H_SOUTH.
         *
         * ВАЖНО: последний элемент массива (ROWS*COLS-1) — это ЮГ-ВОСТОК, и он
         * выше ровно на 0.01*(COLS-1) = 1.1 м из-за градиента по столбцам.
         * Ассертить SENT_H_SOUTH на нём нельзя — это была ошибка первой версии
         * теста (ловился прогоном: expected −5.0, got −3.9).
         */
        const val SENT_SOUTH_INDEX = (ROWS - 1) * COLS

        /** Индекс последнего элемента файла = ЮГ-ВОСТОК. */
        const val SENT_LAST_INDEX = ROWS * COLS - 1

        /** Прибавка градиента по столбцам на восточном крае: 0.01*(COLS-1). */
        const val EAST_GRADIENT_M = 0.01f * (COLS - 1)
    }

    // ── Генерация фикстура ─────────────────────────────────────────────────

    /**
     * Асимметричная сетка row0=СЕВЕР: высота линейно ПАДАЕТ с севера на юг.
     * Столбец не важен для ориентации, но задаём лёгкий градиент на восток,
     * чтобы перепутать строки и столбцы тоже нельзя было.
     */
    private fun buildAsymmetricHeights(rows: Int = ROWS, cols: Int = COLS): FloatArray {
        val h = FloatArray(rows * cols)
        for (r in 0 until rows) {
            val t = r.toDouble() / (rows - 1) // 0 = север, 1 = юг
            val base = SENT_H_NORTH + t * (SENT_H_SOUTH - SENT_H_NORTH) // 31.5 → −5.0
            for (c in 0 until cols) {
                h[r * cols + c] = (base + c * 0.01).toFloat() // +0.01 м на столбец восточнее
            }
        }
        return h
    }

    /** Заголовок v2: ровно 68 байт, little-endian, порядок полей из SPEC. */
    private fun buildV2Header(
        rows: Int,
        cols: Int,
        latNorth: Double,
        lonWest: Double,
        dLat: Double,
        dLon: Double,
        rowOrder: Int,
        source: String,
    ): ByteArray {
        val buf = ByteBuffer.allocate(ElevEncoder.HEADER_V2_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("LNDM".toByteArray(StandardCharsets.US_ASCII)) // 0..3
        buf.putInt(2) // 4..7
        buf.putInt(rows) // 8..11
        buf.putInt(cols) // 12..15
        buf.putDouble(latNorth) // 16..23
        buf.putDouble(lonWest) // 24..31
        buf.putDouble(dLat) // 32..39
        buf.putDouble(dLon) // 40..47
        buf.putInt(rowOrder) // 48..51
        val src = ByteArray(ElevEncoder.SOURCE_FIELD_BYTES) // 52..67
        System.arraycopy(source.toByteArray(StandardCharsets.US_ASCII), 0, src, 0, source.length)
        buf.put(src)
        assertEquals("Заголовок v2 должен быть ровно 68 байт", ElevEncoder.HEADER_V2_BYTES, buf.position())
        return buf.array()
    }

    /** Полный файл v2: 68-байтный заголовок + heights Float32. */
    private fun buildV2File(): ByteArray {
        val heights = buildAsymmetricHeights()
        val header = buildV2Header(
            rows = ROWS,
            cols = COLS,
            latNorth = SENT_LAT_NORTH,
            lonWest = SENT_LON_WEST,
            dLat = SENT_DLAT,
            dLon = SENT_DLON,
            rowOrder = ElevEncoder.ROW_ORDER_NORTH_FIRST,
            source = SENT_SOURCE,
        )
        val body = ByteBuffer.allocate(heights.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (h in heights) body.putFloat(h)
        return header + body.array()
    }

    // ── ЧИТАТЕЛЬ, зеркалящий bridge.js ─────────────────────────────────────

    /**
     * Чистая функция чтения `dem_grid.bin` — повторяет `bridge.js` байт-в-байт:
     * те же офсеты, тот же LITTLE_ENDIAN, та же ветка v1.
     *
     * Намеренно НЕ использует [ElevEncoder.decode]: тест проверяет набор
     * офсетов/порядка полей, а не самосогласованность писателя.
     */
    private class PureReadResult(
        val isV2: Boolean,
        val rows: Int,
        val cols: Int,
        val latNorth: Double,
        val lonWest: Double,
        val dLat: Double,
        val dLon: Double,
        val rowOrderNorth: Boolean,
        val source: String,
        val rawZ: FloatArray,
    )

    private fun pureKotlinReader(bytes: ByteArray): PureReadResult {
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // bridge.js: magic "LNDM" — 0x4C 0x4E 0x44 0x4D
        val isV2 = bytes.size >= ElevEncoder.HEADER_V2_BYTES &&
            view.get(0) == 0x4C.toByte() &&
            view.get(1) == 0x4E.toByte() &&
            view.get(2) == 0x44.toByte() &&
            view.get(3) == 0x4D.toByte()

        if (isV2) {
            val version = view.getInt(4)
            val rows = view.getInt(8)
            val cols = view.getInt(12)
            val latNorth = view.getDouble(16)
            val lonWest = view.getDouble(24)
            val dLat = view.getDouble(32)
            val dLon = view.getDouble(40)
            val rowOrderNorth = view.getInt(48) == 1

            check(version == 2) { "dem_grid v2 повреждён: version=$version" }
            check(rows > 0 && cols > 0) { "dem_grid v2 повреждён: $rows×$cols" }
            check(bytes.size >= ElevEncoder.HEADER_V2_BYTES + rows * cols * 4) {
                "Файл мал: ${bytes.size} байт для $rows×$cols"
            }

            val rawZ = FloatArray(rows * cols)
            for (i in 0 until rows * cols) {
                rawZ[i] = view.getFloat(ElevEncoder.HEADER_V2_BYTES + i * 4)
            }

            val sb = StringBuilder()
            for (i in 0 until ElevEncoder.SOURCE_FIELD_BYTES) {
                val ch = view.get(ElevEncoder.HEADER_V2_BYTES - ElevEncoder.SOURCE_FIELD_BYTES + i)
                if (ch == 0.toByte()) break
                sb.append(ch.toInt().toChar())
            }

            return PureReadResult(
                isV2 = true, rows = rows, cols = cols,
                latNorth = latNorth, lonWest = lonWest, dLat = dLat, dLon = dLon,
                rowOrderNorth = rowOrderNorth, source = sb.toString(), rawZ = rawZ,
            )
        }

        // v1: rows/cols в начале, heights с 8, ориентация — ЮГ (row0 = юг).
        val rows = view.getInt(0)
        val cols = view.getInt(4)
        check(rows > 0 && cols > 0) { "dem_grid v1 повреждён" }
        check(bytes.size >= 8 + rows * cols * 4) { "Файл мал: ${bytes.size} байт для $rows×$cols" }
        val rawZ = FloatArray(rows * cols)
        for (i in 0 until rows * cols) rawZ[i] = view.getFloat(8 + i * 4)
        return PureReadResult(
            isV2 = false, rows = rows, cols = cols,
            latNorth = 0.0, lonWest = 0.0, dLat = 0.0, dLon = 0.0,
            rowOrderNorth = false, source = ElevEncoder.SOURCE_V1, rawZ = rawZ,
        )
    }

    // ── ТЕСТ 1: заголовок v2 читается байт-в-байт ──────────────────────────

    @Test
    fun `v2 заголовок читается через чистый ридер с теми же офсетами`() {
        val r = pureKotlinReader(buildV2File())

        assertTrue("Должно распознаться как v2", r.isV2)
        assertEquals(2, 2) // version валидирован внутри ридера
        assertEquals(ROWS, r.rows)
        assertEquals(COLS, r.cols)
        assertEquals("mapterhorn", r.source)
        assertTrue("row0 = СЕВЕР для v2", r.rowOrderNorth)
    }

    /**
     * SENTINEL-ассерты. Каждый — отдельно, чтобы BE-чтение упало на первом же
     * поле, а не «проявлялось» мусором где-то в середине сетки.
     */
    @Test
    fun `sentinel latNorth-lonWest-dLat-dLon не ловятся как big-endian`() {
        val r = pureKotlinReader(buildV2File())

        // Прочитано как BE dLat дал бы ≈1.6e-299 — допуск 1e-9 это ловит.
        assertEquals(SENT_LAT_NORTH, r.latNorth, 1e-9)
        assertEquals(SENT_LON_WEST, r.lonWest, 1e-9)
        assertEquals(SENT_DLAT, r.dLat, 1e-12)
        assertEquals(SENT_DLON, r.dLon, 1e-12)

        // Явная защита от «прочитали как BIG»: значения должны быть того же
        // порядка, а не на 90+ порядков меньше.
        assertTrue("latNorth сошёл с порядком — вероятно прочитан как BE", r.latNorth > 1.0)
        assertTrue("dLat сошёл с порядком — вероятно прочитан как BE", r.dLat in 1e-6..1e-2)
    }

    @Test
    fun `sentinel heights углов не ловятся как big-endian`() {
        val r = pureKotlinReader(buildV2File())

        // СЕВЕР-ЗАПАД: 31.5 (BE дал бы 9.05e-41).
        assertEquals(SENT_H_NORTH, r.rawZ[0], 1e-4f)
        // ЮГ-ЗАПАД: ровно −5.0 (BE дал бы −1.1e38).
        assertEquals(SENT_H_SOUTH, r.rawZ[SENT_SOUTH_INDEX], 1e-4f)
        // ЮГ-ВОСТОК: −5.0 + восточный градиент 1.1 м = −3.9.
        // Отдельный ассерт: ловит случайную перестановку строк И стобцов.
        assertEquals(
            SENT_H_SOUTH + EAST_GRADIENT_M,
            r.rawZ[SENT_LAST_INDEX],
            1e-4f,
        )

        assertTrue("heights[0] сошёл с порядком — вероятно прочитан как BE", r.rawZ[0] > 1.0f)
        assertTrue(
            "heights[south] сошёл с порядком — вероятно прочитан как BE",
            r.rawZ[SENT_SOUTH_INDEX] < 0.0f,
        )
    }

    // ── ТЕСТ 2: ориентация — сетка НЕ зеркалена ────────────────────────────

    @Test
    fun `асимметрия сохраняется- сетка не зеркалится`() {
        val r = pureKotlinReader(buildV2File())

        // row0 (север) — ВЫСОКИЙ, последняя строка (юг) — НИЗКИЙ.
        val northRowMax = FloatArray(COLS) { c -> r.rawZ[c] }.max()
        val southRowMin = FloatArray(COLS) { c -> r.rawZ[(r.rows - 1) * COLS + c] }.min()
        assertTrue(
            "Сетка зеркалена: север ($northRowMax) должен быть выше юга ($southRowMin)",
            northRowMax > southRowMin,
        )

        // Монотонность по строкам: высота падает с севера на юг.
        for (row in 1 until r.rows) {
            val prev = r.rawZ[(row - 1) * COLS]
            val cur = r.rawZ[row * COLS]
            assertTrue("Высота не падает с севера на юг на строке $row: $prev → $cur", cur < prev)
        }
    }

    /**
     * Индексная формула из SPEC: `lat(r)=latNorth−r·dLat`, `lon(c)=lonWest+c·dLon`.
     * Проверяем, что ридер + формула дают ожидаемый географический размах (== sizeKm),
     * а не 9 метров (регрессия N2: км/м без *1000).
     */
    @Test
    fun `размах сетки через формулу индексов равен sizeKm- а не метрам`() {
        val r = pureKotlinReader(buildV2File())

        val southLat = r.latNorth - (r.rows - 1) * r.dLat
        val eastLon = r.lonWest + (r.cols - 1) * r.dLon

        val spanLatM = (r.latNorth - southLat) * DemRaster.M_PER_DEG_LAT
        val spanLonM = (eastLon - r.lonWest) *
            (DemRaster.M_PER_DEG_LON_EQUATOR * Math.cos(Math.toRadians(SENT_LAT_NORTH)))

        // Фикстур задан произвольной геометрией (не ровно 9 км) — главное, что порядок
        // километров, а не метров: регрессия «без *1000» даёт ~10 м.
        assertTrue("Широтный размах должен быть в КИЛОМЕТРАХ: $spanLatM м", spanLatM in 1_000.0..30_000.0)
        assertTrue("Долготный размах должен быть в КИЛОМЕТРАХ: $spanLonM м", spanLonM in 1_000.0..30_000.0)
        assertTrue("Юг должен быть южнее севера", southLat < SENT_LAT_NORTH)
        assertTrue("Восток должен быть восточнее запада", eastLon > SENT_LON_WEST)
    }

    // ── ТЕСТ 3: writer ↔ reader round-trip (полный файл на диск) ───────────

    @Test
    fun `ElevEncoder-писатель порождает файл- который читает чистый ридер`() {
        val tmp = File(System.getProperty("java.io.tmpdir"), "dem_v2_roundtrip_${System.nanoTime()}.bin")
        try {
            val geometry = DemRaster.GridGeometry(
                gridN = ROWS,
                latNorth = SENT_LAT_NORTH,
                lonWest = SENT_LON_WEST,
                dLat = SENT_DLAT,
                dLon = SENT_DLON,
            )
            ElevEncoder.encodeV2(
                heights = buildAsymmetricHeights(),
                rows = ROWS,
                cols = COLS,
                geometry = geometry,
                sourceId = SENT_SOURCE,
                outFile = tmp,
            )

            val bytes = tmp.readBytes()
            assertEquals(
                "Размер файла = заголовок + heights",
                ElevEncoder.HEADER_V2_BYTES + ROWS * COLS * 4,
                bytes.size,
            )

            val r = pureKotlinReader(bytes)
            assertTrue(r.isV2)
            assertEquals(ROWS, r.rows)
            assertEquals(COLS, r.cols)
            assertEquals(SENT_SOURCE, r.source)
            assertTrue(r.rowOrderNorth)
            assertEquals(SENT_LAT_NORTH, r.latNorth, 1e-9)
            assertEquals(SENT_LON_WEST, r.lonWest, 1e-9)
            assertEquals(SENT_DLAT, r.dLat, 1e-12)
            assertEquals(SENT_DLON, r.dLon, 1e-12)
            assertEquals(SENT_H_NORTH, r.rawZ[0], 1e-4f)
            assertEquals(SENT_H_SOUTH, r.rawZ[SENT_SOUTH_INDEX], 1e-4f)

            // И штатный Kotlin-ридер должен дать то же самое (parity двух ридеров).
            val meta = ElevEncoder.decode(tmp)
            assertNotNull("ElevEncoder.decode вернул null", meta)
            assertEquals(2, meta!!.version)
            assertEquals(ROWS, meta.rows)
            assertEquals(COLS, meta.cols)
            assertEquals(SENT_SOURCE, meta.source)
            assertEquals(ElevEncoder.RowOrder.NORTH_FIRST, meta.rowOrder)
            assertNotNull(meta.geometry)
            assertEquals(SENT_LAT_NORTH, meta.geometry!!.latNorth, 1e-9)
        } finally {
            tmp.delete()
        }
    }

    /**
     * Продублировать фикстур на диск для ручной проверки через
     * `tools/verify_dem_v2.js` (Node.js, НЕ в CI).
     */
    @Test
    fun `сохранить фикстур для- ручного node- тестирования`() {
        val outDir = File("build")
        outDir.mkdirs()
        val out = File(outDir, "dem_v2_fixture.bin")
        out.writeBytes(buildV2File())
        assertTrue("Фикстур не записан", out.isFile && out.length() > ElevEncoder.HEADER_V2_BYTES)
    }

    // ── ТЕСТ 4: v1-legacy — НЕ зеркалится ──────────────────────────────────

    /**
     * Старый v1: без magic, rows Int32 + cols Int32, heights Float32 с 8,
     * row0 = ЮГ. Ридер обязан определить отсутствие "LNDM" и вернуть
     * SOUTH_FIRST, НЕ переворачивая сетку.
     */
    private fun buildV1Legacy(rows: Int, cols: Int, heightsSouthFirst: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + rows * cols * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(rows)
        buf.putInt(cols)
        for (h in heightsSouthFirst) buf.putFloat(h)
        return buf.array()
    }

    @Test
    fun `v1 legacy- файл без magic- читается как SOUTH_FIRST и не зеркалится`() {
        // v1-сетка: row0 = ЮГ. Делаем юг ВЫСОКИМ, север НИЗКИМ — то есть в
        // массиве первые элементы большие, последние маленькие.
        val rows = 5
        val cols = 5
        val heightsSouthFirst = FloatArray(rows * cols)
        for (r in 0 until rows) {
            val t = r.toDouble() / (rows - 1) // 0 = юг (в v1!), 1 = север
            val v = 500.0 - t * 400.0 // 500 (юг) → 100 (север)
            for (c in 0 until cols) heightsSouthFirst[r * cols + c] = v.toFloat()
        }

        val bytes = buildV1Legacy(rows, cols, heightsSouthFirst)
        val r = pureKotlinReader(bytes)

        assertTrue("v1 не должен распознаваться как v2", !r.isV2)
        assertEquals(rows, r.rows)
        assertEquals(cols, r.cols)
        assertTrue("v1: rowOrder = ЮГ", !r.rowOrderNorth)
        assertEquals(ElevEncoder.SOURCE_V1, r.source)
        // Геометрия в v1 отсутствует — ридер её не выдумывает.
        assertEquals(0.0, r.latNorth, 0.0)
        assertEquals(0.0, r.lonWest, 0.0)

        // КЛЮЧЕВОЙ ассерт: сетка НЕ зеркалена относительно writer'а.
        assertEquals("Перый элемент = юг (высокий)", 500.0f, r.rawZ[0], 1e-3f)
        assertEquals("Последний элемент = север (низкий)", 100.0f, r.rawZ[rows * cols - 1], 1e-3f)
    }

    /** v1 через штатный Kotlin-ридер: та же ориентация, без переворота. */
    @Test
    fun `ElevEncoder-decode читает v1 как SOUTH_FIRST- геометрия null`() {
        val tmp = File(System.getProperty("java.io.tmpdir"), "dem_v1_legacy_${System.nanoTime()}.bin")
        try {
            val rows = 7
            val cols = 9
            val heights = FloatArray(rows * cols) { i -> (500 - i * 10).toFloat() }
            tmp.writeBytes(buildV1Legacy(rows, cols, heights))

            val meta = ElevEncoder.decode(tmp)
            assertNotNull(meta)
            assertEquals(1, meta!!.version)
            assertEquals(rows, meta.rows)
            assertEquals(cols, meta.cols)
            assertEquals(ElevEncoder.RowOrder.SOUTH_FIRST, meta.rowOrder)
            org.junit.Assert.assertNull(meta.geometry)
            assertEquals(ElevEncoder.SOURCE_V1, meta.source)
            // Heights не перевёрнуты.
            assertEquals(500.0f, meta.heights[0], 1e-3f)
            assertEquals(heights[heights.size - 1], meta.heights[meta.heights.size - 1], 1e-3f)
        } finally {
            tmp.delete()
        }
    }

}