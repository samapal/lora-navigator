package com.example.lora_navigator

import com.example.loranav.core.ArrowInputs
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Regime
import com.example.loranav.core.RegimeArbiter
import com.example.loranav.core.Scan360
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * v5 ЭТАП P2 (§5, пункты 4–5): гейт ПАССИВНОЙ «живой модели круга» и
 * режимная область HotCold-авторитета.
 *
 * Контракт, который здесь фиксируется:
 *
 *  1. **Пассив ведёт стрелку только при coveredSectors ≥ [NavigatorEngine.PASSIVE_MIN_BINS] (5)**
 *     и gate ≥ MEDIUM. Тонкое окно (3 бина) [Scan360] публикует ЧЕСТНО — фит
 *     разрешим, результат помечен passive=true, гейт MEDIUM — и движок обязан
 *     его НЕ вести: три замера по фронту/боку/тылу не дают фазы, за которую
 *     можно отвечать стрелкой. Тесты изолируют именно этот гейт: ассертят, что
 *     результат ОПУБЛИКОВАН и гейт НЕ LOW, и только потом что
 *     [ArrowInputs.passiveBearingDeg] == null.
 *
 *  2. **HotCold-авторитет только BOOTSTRAP/NEAR_ZONE** (§5 item 5). В
 *     ZONE_GUIDE стрелку ведёт пространственная оценка, а HOT_COLD остаётся
 *     плашкой «ТЕПЛЕЕ/ХОЛОДНЕЕ»: сетка 10 м там грубее зоны и перебивать её
 *     нельзя. Пассив в ZONE_GUIDE и BOOTSTRAP likewise не ведёт — у него нет
 *     ни базы, ни покрытия, которые оправдали бы ответ стрелкой.
 *
 *  3. **Тень тела (shadowSuspect) гасит пассив** даже при полном покрытии и
 *     честном HIGH-гейте: фит, залочившийся на оси корпуса, даёт φ с монетой
 *     50/50 против φ+180°.
 *
 * ## Почему тесты делятся на два слоя
 *
 * Гейт качества живёт в ДВИЖКЕ ([NavigatorEngine.passiveBearingForArrow] —
 * coveredSectors/gate/shadowSuspect/позиционное старение), а ПРИОРИТЕТ источника
 * внутри режима — в чистом [RegimeArbiter.decideArrow]. Разводить их здесь
 * намеренно: попытка проверить приоритет через движок потребовала бы
 * реконструировать целую ZONE_GUIDE-сцену (spatialFix с σ ≤ 300 м и dist ≥ 2σ)
 * и доказывать HotCold-авторитет через FSM-доказательства APPROACH/RECEDE —
 * два хрупких сценария, которые падали бы не по контракту, а по соседней
 * механике. Слои проверяются по месту: гейт — на живом движке, приоритет — на
 * чистых входах.
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs.
 */
class PassiveScanGateTest {

    private val node = 0x1234ABCDL

    /**
     * «Сейчас» — фиксированное и СТРОГО в прошлом относительно wall-clock.
     *
     * Почему не 1_800_000_000_000L (как в ZonedArbitrationTest): пассивное окно
     * заводится через [NavigatorEngine.setBlindMode], а [Scan360.startCollecting]
     * без явного nowMs пишет в collectStartMs System.currentTimeMillis().
     * [Scan360.tickCollecting] гасит окно при
     * `nowMs - collectStartMs >= collectMaxAgeMs (600_000)`. При nowMs из
     * БУДУЩЕго эта разница положительна и огромна — окно умирало бы на первом же
     * тике, и тест падал бы не по гейту, а по возрасту. nowMs в прошлом даёт
     * отрицательную разницу → сброс по возрасту структурно недостижим.
     */
    private val t0 = 2_000_000L

    /** Шаг между замерами: 5 с — держит own-фикс свежым (OWN_FIX_MAX_AGE_MS = 45 с). */
    private val stepMs = 5_000L

    /**
     * Боевая компенсация задержки rx в конфиге движка (T_air(LONG_FAST)/2 ≈ 290 мс
     * + BLE-доставка). Момент атрибуции бина — `nowMs − offset`; кольцо азимута
     * обязано содержать сэмпл РОВНО в этот момент, иначе [Scan360.headingAt]
     * интерполирует между станциями и бин можно атрибутировать неверно.
     */
    private val rxOffsetMs = 550L

    private val baseLat = 45.0
    private val baseLon = 35.0

    /**
     * Истинный пеленг синтетики — центр бина 0 (22.5°). Выбран так, чтобы
     * бины 0/2/4 давали фронт/бок/тыл вокруг φ: тыл (бин 4, 202.5°) — это
     * антипод φ, и без него okAnti не срабатывает вовсе.
     */
    private val trueBrg = 22.5

    private val baseDb = -60.0

    /**
     * Параметр «глубины» синтетики. Амплитуда ПЕРВОЙ гармонiki фита равна
     * depthDb/2, а не depthDb:
     *   base − d·(1 − cos Δ)/2 = (base − d/2) + (d/2)·cos Δ
     * поэтому при depthDb = 12 фит даёт depth = 6.0 дБ. Это ровно то, что нужно
     * для изоляции гейта: okAnti (2·6 = 12 ≥ gateAntipodeDb = 8) и okDepth
     * (6 ≥ minDepthDb = 2) выполняются, а okSides требует ещё и
     * coveredBins ≥ bootstrapMinBins (5) — то есть на 3 бинах гейт падает в
     * MEDIUM, а не в LOW, и тест проверяет coveredSectors, а не глубину.
     */
    private val depthDb = 12.0

    /** Косинусоида с максимумом в [trueBrg]; квантование до целых дБм. */
    private fun rssiAt(h: Double): Int =
        (baseDb - depthDb * (1 - cos(Math.toRadians(h - trueBrg))) / 2).roundToIntDb()

    /**
     * Та же первая гармоника + ВТОРАЯ (ось корпуса), амплитуда 6 дБ.
     *
     * Баланс гейта тени ([Scan360.SHADOW_AMP2_MIN_DB] = 2.5 и
     * [Scan360.SHADOW_RATIO_TOL] = 0.8): на 8 бинах 2θ_k = 45° + 90°k, и
     * Σ r·cos2θ даёт amp2 = 6.0 дБ при depth ≈ 6.0 → 6.0 ≥ 0.8·6.0 = 4.8 →
     * shadowSuspect = true. При этом gateOf остаётся HIGH (depth 6 ≥ 2,
     * антипод покрыт, бока ≥ 5 бинов) — поэтому тест изолирует именно
     * shadowSuspect, а не LOW-гейт.
     *
     * Запас по outlier-гейту (8 дБ): остаток второй гармонiki на центрах бинов
     * равен ±6·cos(45°) ≈ ±4.24 дБ < 8 — сэмплы не отсеиваются как выбросы.
     */
    private fun shadowRssiAt(h: Double): Int =
        (baseDb - depthDb * (1 - cos(Math.toRadians(h - trueBrg))) / 2 +
            6.0 * cos(Math.toRadians(2 * h))).roundToIntDb()

    private fun Double.roundToIntDb(): Int = kotlin.math.round(this).toInt()

    private fun fix(tsMs: Long, lat: Double = baseLat, lon: Double = baseLon, accM: Float = 5f) =
        OwnFix(lat = lat, lon = lon, accuracyM = accM, speedMps = 0f, tsMs = tsMs)

    /**
     * Прямой пакет маяка без координат: portNum = 3 (POSITION_APP) — 5
     * (ROUTING_ACK) движок отфильтровывает без прямого RSSI, 0 без position
     * считается «зашифрованным каналом».
     */
    private fun packet(rssiDb: Int, packetId: Int) = MeshSample(
        nodeNum = node,
        rssiDb = rssiDb,
        snr = 10.0,
        hops = 0,
        viaMqtt = false,
        portNum = 3,
        position = null,
        rxTimeSec = 1_700_000_000L,
        packetId = packetId,
    )

    /**
     * Один замер пассивного окна: курс в момент радиоприёма + пакет.
     *
     * Курс подаётся ДВАЖДЫ — в `t − rxOffsetMs` и в `t`. Первый даёт точную
     * атрибуцию бина (headingAt находит сэмпл ровно в момент rx и не
     * интерполирует), второй удерживает ω = 0, чтобы ω-гейт пассива
     * ([Scan360.Config.omegaGateDps] = 15 °/с) молчал. setDebugNowMs обязателен:
     * [NavigatorEngine.ownFresh] читает debugNowMs, и без него own-фикс
     * считается устаревшим и ownForNav = null — пассивная ветка onSample
     * просто не выполнится.
     */
    private fun NavigatorEngine.feedBin(t: Long, headingDeg: Double, rssiDb: Int, packetId: Int) {
        setDebugNowMs(t)
        scanOnHeading(t - rxOffsetMs, headingDeg)
        scanOnHeading(t, headingDeg)
        onSample(packet(rssiDb, packetId), nowMs = t)
    }

    /**
     * Собрать пассивное окно из бинов [bins] (индексы 0…7, центр бина i =
     * 45·i + 22.5°) и вернуть «сейчас» сразу после последнего пакета.
     *
     * Порядок вызовов важен: onOwnFix ПЕРЕД setBlindMode — иначе
     * [Scan360.startCollecting] получит NaN-якорь и позиционное старение окна
     * ([Scan360.windowStale]) станет структурно всегда false.
     */
    private fun buildWindow(bins: List<Int>, shadow: Boolean = false): Pair<NavigatorEngine, Long> {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.onOwnFix(fix(t0))
        e.setBlindMode(true)
        var t = t0
        bins.forEachIndexed { k, i ->
            val h = i * 45.0 + 22.5
            e.feedBin(t, h, if (shadow) shadowRssiAt(h) else rssiAt(h), packetId = k + 1)
            t += stepMs
        }
        return e to t
    }

    /** Первые [n] бинов подряд: 0, 1, …, n−1. */
    private fun firstBins(n: Int): List<Int> = (0 until n).toList()

    /** Угловая разница в градусах (0…180). */
    private fun ang(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180.0) 360.0 - d else d
    }

    // ── Пункт 1: coveredSectors ≥ PASSIVE_MIN_BINS ───────────────────────────

    /**
     * Тонкое окно публикуется честно — и всё равно НЕ ведёт стрелку.
     *
     * ## Почему бины {0, 1, 2, 4}, а не «первые 3»
     *
     * Первый вариант (3 бина подряд) НЕ изолирует [PASSIVE_MIN_BINS]: при
     * покрытии 3 бина [Scan360.gateOf] даёт LOW, и стрелку гасит гейт
     * качества, а не порог покрытия — тест доказывал бы не то, что заявлено.
     * LOW при 3 бинах структурен: okAnti требует покрытого антипода (его нет),
     * okSides требует coveredBins ≥ bootstrapMinBins (5) (их 3).
     *
     * Набор {0, 1, 2, 4} снимает противоречие: бин 4 имеет центр 202.5° — это
     * ТОЧНО антипод φ = 22.5°, поэтому okAnti срабатывает и гейт становится
     * MEDIUM (depth фита = 6 дБ → 2·6 = 12 ≥ gateAntipodeDb = 8, и
     * 6 ≥ minDepthDb = 2). Покрытие при этом 4 < [PASSIVE_MIN_BINS] (5) —
     * единственная оставшаяся причина отказа.
     */
    @Test
    fun `thin passive window is published but does not lead`() {
        val (e, tEnd) = buildWindow(bins = listOf(0, 1, 2, 4))
        val now = tEnd + 1_000L
        e.debugTick(now)

        val r = e.debugSnapshot(now).scanResult
        assertNotNull("тонкое окно публикует фит", r)
        assertTrue("результат помечен пассивным", r!!.passive)
        assertEquals("покрытие — 4 бина", 4, r.coveredSectors)
        assertEquals(
            "антипод покрыт бином 4 → MEDIUM, а не LOW",
            Scan360.Gate.MEDIUM,
            r.gate,
        )
        assertNull(
            "4 бина < PASSIVE_MIN_BINS(5) — пассив не ведёт стрелку",
            e.debugSnapshot(now).passiveBearingDeg,
        )
    }

    /** Пять бинов — ровно порог §5: гейт движка пропускает пассив. */
    @Test
    fun `five bin passive window leads`() {
        val (e, tEnd) = buildWindow(bins = firstBins(5))
        val now = tEnd + 1_000L
        e.debugTick(now)

        val r = e.debugSnapshot(now).scanResult
        assertNotNull("окно из 5 бинов публикует фит", r)
        assertEquals("покрытие — 5 бинов", 5, r!!.coveredSectors)
        assertTrue("гейт не LOW", r.gate != Scan360.Gate.LOW)

        val passive = e.debugSnapshot(now).passiveBearingDeg
        assertNotNull("5 бинов ≥ PASSIVE_MIN_BINS — пассив ведёт", passive)
        assertTrue(
            "φ ≈ истинному пеленгу 22.5°, получили $passive",
            ang(passive!!, trueBrg) < 3.0,
        )
    }

    /** Полный круг (8 бинов) — HIGH-гейт и тот же φ. */
    @Test
    fun `eight bin passive window reaches high gate`() {
        val (e, tEnd) = buildWindow(bins = firstBins(8))
        val now = tEnd + 1_000L
        e.debugTick(now)

        val r = e.debugSnapshot(now).scanResult
        assertNotNull("полный круг публикует фит", r)
        assertEquals("покрытие — 8 бинов", 8, r!!.coveredSectors)
        assertEquals(
            "depth 6 дБ + покрытый антипод + 8 бинов боков → HIGH",
            Scan360.Gate.HIGH,
            r.gate,
        )
        assertTrue("тень не заподозрена на чистой первой гармонике", !r.shadowSuspect)

        val passive = e.debugSnapshot(now).passiveBearingDeg
        assertNotNull(passive)
        assertTrue("φ ≈ 22.5°, получили $passive", ang(passive!!, trueBrg) < 3.0)
    }

    /**
     * Окно переживает тики движка: [NavigatorEngine.updateBlind] имеет право
     * сбрасывать/переякоривать пассивное окно по позиционному старению, и
     * регресс здесь означал бы «стрелка гаснет сама без причины» — ровно тот
     * дефект, который §3 запрещает.
     */
    @Test
    fun `passive window survives engine ticks`() {
        val (e, tEnd) = buildWindow(bins = firstBins(8))
        var now = tEnd + 1_000L
        e.debugTick(now)
        val first = e.debugSnapshot(now).passiveBearingDeg
        assertNotNull("после первого тика пассив ведёт", first)

        // 10 тиков по 1 с: own-фикс ещё свеж (45 с), окно не должно умирать.
        repeat(10) {
            now += 1_000L
            e.debugTick(now)
        }
        val after = e.debugSnapshot(now).passiveBearingDeg
        assertNotNull("окно пережило 10 тиков", after)
        assertTrue("φ не дрейфует", ang(after!!, first!!) < 1.0)
    }

    /** Выключение слепого режима гасит окно целиком (stopCollecting). */
    @Test
    fun `turning blind mode off clears the passive window`() {
        val (e, tEnd) = buildWindow(bins = firstBins(8))
        val now = tEnd + 1_000L
        e.debugTick(now)
        assertNotNull("до выключения пассив ведёт", e.debugSnapshot(now).passiveBearingDeg)

        e.setBlindMode(false)
        e.debugTick(now + 1_000L)
        val snap = e.debugSnapshot(now + 1_000L)
        assertNull("после stopCollecting результата нет", snap.scanResult)
        assertNull("и пассивного азимута тоже", snap.passiveBearingDeg)
    }

    // ── Пункт 3: тень тела гасит пассив при полном покрытии ──────────────────

    /**
     * Ось корпуса: та же первая гармоника + вторая амплитудой 6 дБ.
     *
     * ## Почему outlier-гейт выключен (outlierDb = 1000)
     *
     * [Scan360.collectPacket] отсеивает сэмпл, отклонившийся от
     * [Scan360.modelPrediction] более чем на [Scan360.Config.outlierDb] (8 дБ).
     * Предсказание активно, как только набрано ≥3 бинов. Вторая гармоника
     * искажает скользящий фит первой, и поздние сэмплы (бины 3…7) отклоняются
     * от испорченного предсказания > 8 дБ — outlier-гейт их отбрасывал, и окно
     * собиралось из 4 бинов вместо 8. При покрытии 4 < [PASSIVE_MIN_BINS]
     * стрелку гасил бы гейт покрытия, и ассерт «shadowSuspect == true» стал бы
     * ВАКУАЛЕН: тест прошёл бы и на нерабочем гейте тени.
     *
     * Этот тест изолирует ИМЕННО гейт тени (amp2/depth в
     * [Scan360.shadowSuspectOf]), а не outlier-гейт — поэтому outlier-гейт
     * здесь намеренно приглушён (outlierDb = 1000 дБ фактически выключен).
     * Синтетика при этом честна: на 8 бинах фит даёт depth = 6.0 дБ и
     * amp2 = 6.0 дБ → 6.0 ≥ 0.8·6.0 = 4.8 → shadowSuspect = true, а
     * [Scan360.gateOf] остаётся HIGH (depth ≥ 2, антипод покрыт, 8 бинов боков).
     *
     * Тень проверяется на слое [Scan360], где гейт и живёт; движок в этом
     * сценарии просто читает `shadowSuspect` из результата
     * ([NavigatorEngine.passiveBearingForArrow]), и это читание покрыто тестом
     * `five bin passive window leads` на противоположной ветке.
     */
    @Test
    fun `body axis shadow is flagged at high gate`() {
        val scan = Scan360(
            Scan360.Config(sectorDeg = 45.0, minSamplesPerBin = 2, outlierDb = 1000.0),
        )
        var t = t0
        scan.startCollecting(t, lat = baseLat, lon = baseLon, accuracyM = 5f)
        for (i in 0 until 8) {
            val h = i * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 1_000L
            scan.onPacket(t, shadowRssiAt(h).toDouble(), packetId = i + 1)
        }
        scan.tick(t + 1_000L)

        val r = scan.result
        assertNotNull("ось тела всё равно публикует фит", r)
        assertEquals("покрытие полное", 8, r!!.coveredSectors)
        assertEquals(
            "гейт качества честный — отказ идёт НЕ по нему",
            Scan360.Gate.HIGH,
            r.gate,
        )
        assertTrue(
            "вторая гармоника распознана как ось тела (amp2=${"%.2f".format(r.amp2Db)} дБ)",
            r.shadowSuspect,
        )
        assertTrue(
            "амплитуда второй гармоники выше порога ${Scan360.SHADOW_AMP2_MIN_DB} дБ",
            r.amp2Db >= Scan360.SHADOW_AMP2_MIN_DB,
        )
    }

    /**
     * Контроль к предыдущему: та же геометрия БЕЗ оси тела даёт
     * shadowSuspect == false. Без этой пары тест на тень мог бы проходить
     * на любом синтетике, где amp2 случайно велик.
     */
    @Test
    fun `clean first harmonic is not flagged as shadow`() {
        val scan = Scan360(Scan360.Config(sectorDeg = 45.0, minSamplesPerBin = 2))
        var t = t0
        scan.startCollecting(t, lat = baseLat, lon = baseLon, accuracyM = 5f)
        for (i in 0 until 8) {
            val h = i * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 1_000L
            scan.onPacket(t, rssiAt(h).toDouble(), packetId = i + 1)
        }
        scan.tick(t + 1_000L)

        val r = scan.result
        assertNotNull(r)
        assertEquals("покрытие полное", 8, r!!.coveredSectors)
        assertEquals(Scan360.Gate.HIGH, r.gate)
        assertTrue("чистая первая гармоника — не тень", !r.shadowSuspect)
    }

    // ── Пункт 2: режимная область авторитета ─────────────────────────────────

    /**
     * Пассив, который движок пропустил, ведёт стрелку ТОЛЬКО в NEAR_ZONE.
     *
     * §4.2: в ZONE_GUIDE приоритет beacon-GPS → лучи → центр зоны; в BOOTSTRAP
     * — ручной скан → HotCold → градиент. Пассив не входит ни в один из этих
     * списков: в зоне он грубее пространственной оценки, в BOOTSTRAP у него
     * ещё нет базы для ответа стрелкой.
     */
    @Test
    fun `passive authority is scoped to near zone`() {
        val inputs = own().copy(passiveBearingDeg = 270.0)

        assertEquals(
            "NEAR_ZONE: пассив — легитимный источник",
            "passive",
            RegimeArbiter.decideArrow(inputs, Regime.NEAR_ZONE, T0).source,
        )
        assertNotEquals(
            "ZONE_GUIDE: пассив зону не перебивает",
            "passive",
            RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0).source,
        )
        assertNotEquals(
            "BOOTSTRAP: пассива в списке источников нет",
            "passive",
            RegimeArbiter.decideArrow(inputs, Regime.BOOTSTRAP, T0).source,
        )
    }

    /**
     * Связка двух слоёв: азимут, который гейт движка ПРОПУСТИЛ (8 бинов, HIGH),
     * в BOOTSTRAP по-прежнему не ведёт, а в NEAR_ZONE ведёт. Это и есть
     * разделение ответственности §5 item 4–5: движок решает «достоверен ли
     * пассив», decider — «имеет ли он право вести в этом режиме».
     */
    @Test
    fun `engine admitted passive still needs near zone authority`() {
        val (e, tEnd) = buildWindow(bins = firstBins(8))
        val now = tEnd + 1_000L
        e.debugTick(now)

        val passive = e.debugSnapshot(now).passiveBearingDeg
        assertNotNull("гейт движка пропустил пассив", passive)

        val inputs = own().copy(passiveBearingDeg = passive)
        assertNull(
            "BOOTSTRAP: даже достоверный пассив не ведёт",
            RegimeArbiter.decideArrow(inputs, Regime.BOOTSTRAP, now).bearing,
        )
        assertEquals(
            "NEAR_ZONE: ведёт",
            "passive",
            RegimeArbiter.decideArrow(inputs, Regime.NEAR_ZONE, now).source,
        )
    }

    /**
     * HotCold-авторитет режимно ограничен (§5 item 5): в ZONE_GUIDE ни
     * HotCold, ни пассив, ни градиент не ведут — только зона. Проверяется на
     * чистых входах, потому что авторитет HotCold в движке
     * ([NavigatorEngine] hotColdAuthoritative) дублирует ровно это правило, а
     * реконструировать ZONE_GUIDE-сцену с FSM-доказательствами APPROACH
     * означало бы тестировать не контракт, а соседнюю механику.
     */
    @Test
    fun `zone guide keeps hotcold and passive off the arrow`() {
        val inputs = own().copy(
            spatialFix = zone(distM = 300.0, sigmaM = 50.0),
            hotColdState = com.example.loranav.core.HotColdTracker.State.APPROACH,
            hotColdDeltaDb = 4.0,
            ownSpeedMps = 1.5,
            ownCourseDeg = 200.0,
            passiveBearingDeg = 270.0,
            gradient = gradient(bearingDeg = 250.0),
        )
        val d = RegimeArbiter.decideArrow(inputs, Regime.ZONE_GUIDE, T0)
        assertEquals("ведёт зона", "zone", d.source)
        assertTrue("азимут на зону (≈0°), а не курс 200°", ang(d.bearing!!, 0.0) < 1.0)
    }

    // ── константы §7, за которые отвечает этот этап ──────────────────────────

    @Test
    fun `p2 constants match the spec`() {
        assertEquals("пассив ведёт от 5 бинов", 5, NavigatorEngine.PASSIVE_MIN_BINS)
        assertEquals("TIME-фолбэк HotCold", 20_000L, NavigatorEngine.HC_TIME_FALLBACK_MS)
        assertEquals("порог точности own для одометра", 35.0, NavigatorEngine.HC_MAX_ACC_M, 1e-9)
        assertEquals("TTL ручного скана", 180_000L, NavigatorEngine.MANUAL_OVERRIDE_TTL_MS)
    }

    // ── чистые входы для проверки приоритета ────────────────────────────────

    private val T0 = 1_800_000_000_000L

    /** Пустые входы: own свеж, источников нет. */
    private fun own(lat: Double = baseLat, lon: Double = baseLon) = ArrowInputs(
        nowMs = T0,
        mode = NavMode.COLD,
        fastS = null,
        smoothedS = null,
        rawS = null,
        ownFresh = true,
        ownLat = lat,
        ownLon = lon,
        ownSpeedMps = 0.0,
        ownCourseDeg = null,
        headingDeg = null,
        compassUntrusted = false,
        headingSilent = false,
        spatialFix = null,
        raySolution = null,
        rayCount = 0,
        scanResult = null,
        scanPhase = "IDLE",
        gradient = null,
        bestCell = null,
        hotColdState = null,
        hotColdDeltaDb = null,
        linkWarn = false,
        linkLost = false,
        bearing = null,
        bearingSource = null,
        estM = null,
    )

    /** Информативная зона на [distM] метрах к северу с σ = [sigmaM]. */
    private fun zone(distM: Double, sigmaM: Double) = com.example.loranav.core.SpatialLocator.Fix(
        lat = baseLat + distM / 111_320.0,
        lon = baseLon,
        sigmaM = sigmaM,
        sigmaPhysM = sigmaM,
        n = 2.5,
        shadowDb = 0.0,
        usedPoints = 24,
        baseSpreadM = 60.0,
        majorAxisM = sigmaM,
        minorAxisM = sigmaM,
        majorAxisBearingDeg = 0.0,
        cloudSize = 24,
        dBestM = distM,
        informative = true,
        bimodal = false,
    )

    private fun gradient(bearingDeg: Double, baseM: Double = 40.0) =
        com.example.loranav.core.GradientTracker.Gradient(
            bearingDeg = bearingDeg,
            gainDbPerM = 0.1,
            baseM = baseM,
            deltaDb = 4.0,
            reliable = true,
            shadowModel = false,
        )

    // ── v5.2 §3: autoPassiveCollect (спека v5.1 §3.5) ────────────────────────

    @Test
    fun `autoPassiveCollect defaults to false`() {
        val e = NavigatorEngine()
        assertFalse("дефолт false — advice-ассерты не меняются", e.autoPassiveCollect)
    }

    @Test
    fun `autoPassiveCollect arms passive window on accepted direct packet`() {
        // Спека v5.1 §3.5: узел выбран + флаг выставлен + прямой принятый
        // пакет → scan.collecting становится true БЕЗ нажатия кнопки
        // (blindMode не включался).
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setDebugNowMs(t0)
        e.onOwnFix(fix(t0))
        e.autoPassiveCollect = true
        assertFalse("до пакета окна нет", e.scanDebugCollecting)

        e.onSample(packet(rssiDb = -95, packetId = 1), nowMs = t0)
        assertTrue("прямой пакет взвёл авто-пассив", e.scanDebugCollecting)
    }

    @Test
    fun `autoPassiveCollect does not arm during RUNNING scan`() {
        // RUNNING фаза не трогается: бины ведёт сам прогон, авто-пассив
        // не должен заводить пассивное окно поверх RUNNING.
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setDebugNowMs(t0)
        e.onOwnFix(fix(t0))
        e.autoPassiveCollect = true
        e.startDebugScan(t0 + 500L)
        assertEquals("скан в RUNNING", Scan360.Phase.RUNNING.name, e.state().scanPhase)

        e.onSample(packet(rssiDb = -95, packetId = 1), nowMs = t0 + 1_000L)
        assertFalse("RUNNING блокирует авто-пассив", e.scanDebugCollecting)
    }

    @Test
    fun `autoPassiveCollect not armed without flag`() {
        // Флаг false (дефолт) — прямой пакет НЕ взводит окно:
        // existing поведение blindMode-пути не изменилось.
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setDebugNowMs(t0)
        e.onOwnFix(fix(t0))
        e.onSample(packet(rssiDb = -95, packetId = 1), nowMs = t0)
        assertFalse("без флага окно не заводится", e.scanDebugCollecting)
    }
}
