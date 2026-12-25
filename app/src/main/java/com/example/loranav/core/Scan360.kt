package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Скан «тело-экран» со СВОБОДНЫМ оборотом (opportunistic binning) и
 * пеленгом из полной косинусоиды, подогнанной ВЗВЕШЕННЫМ МНК 3×3.
 *
 * Модель: m(θ) = a + A·cosθ + B·sinθ  (максимум в φ = atan2(B, A) — маяк).
 * Пик «размазан» и не используется: фазу ограничивают бока и тыл, поэтому
 * φ устойчив даже при плоской вершине (полевой провал «мерить почти лицом»).
 *
 * Механика (P3 — ведомый равномерный оборот):
 *  - Замкнутый контур MOVE → ALIGN → HOLD по бинам: стрелка ползёт к центру
 *    бина ([Config.arrowSlewDegPerSec]), ждёт совмещения курса пользователя
 *    (≤ [Config.alignTolDeg]), стоит пока копятся замеры (стоянка ≥
 *    (K+1)×[Config.pingPeriodMs]), идёт дальше. Обход — только недобранные
 *    бины, от ближайшего к текущему курсу.
 *  - Промпт ([Prompt]) несёт целевой центр бина, счётчик HOLD, ETA и режим
 *    (движение/доворот/замри). Bootstrap-добор свободным оборотом удалён.
 *  - Авто-финиш в [tick] при обходе всех бинов прогона либо по hard-cap
 *    [Config.runTimeoutMs]. Ручной стоп — [finish] по накопленному.
 *
 * Робастность (из разбора полевого провала):
 *  - [Config.saturateDb]: сэмпл выше порога насыщения НЕ кладётся в бин
 *    («прокол»), но и не.abort-ит прогон: непрерывное насыщение
 *    ≥ [Config.satAbortN] замеров подряд → abort «отойдите 50–100 м».
 *  - Робастный отсев: сэмпл, отклоняющийся от медианы бина более чем на
 *    [Config.outlierDb], игнорируется (fading/burst-мусор).
 *  - Дедуп по packetId: burst «position+routing-ack+nodeinfo» в одну
 *    секунду даёт один сэмпл в бин, а не три.
 *  - Таймаут БЕЗ пакетов (lastPacketMs старше [Config.stalePacketMs]) —
 *    abort «пакеты маяка пропали», а не молоть пустые бины.
 *
 * Gate из фита: peak−антипод = 2·depth, peak−бока = depth (depth = hypot(A,B)).
 * HIGH: 2·depth ≥ [Config.gateAntipodeDb] И покрыты бока+тыл И depth ≥
 * [Config.minDepthDb] (sanity: малый depth = шум, σ огромна — ложной
 * уверенности не даём).
 */
class Scan360(var cfg: Config = Config()) {

    /**
     * T2.2: замер в бине с качеством. [level] — сырой S (дБм); [snrDb],
     * [accuracyM], [omegaDps] — метрики качества для нормированного веса
     * `w_norm = (σ_r/σ_i)²` (идеальный сэмпл → ровно 1.0). Значения по
     * умолчанию: старые вызовы дают w_norm = 1 — поведение прежнее
     * (Σ w_norm = n, cap по сумме сохраняется).
     */
    data class Sample(
        val level: Double,
        val snrDb: Double? = null,
        val accuracyM: Float = 0f,
        val omegaDps: Double = 0.0,
        val tsMs: Long = 0L,
        /** Пакетный ID — для removeSampleByPacketId (burst replacement). */
        val packetId: Int? = null,
        /** Широта якоря пассивного окна в момент замера — для sliding re-anchor. */
        val anchorLat: Double = Double.NaN,
        /** Долгота якоря пассивного окна в момент замера. */
        val anchorLon: Double = Double.NaN,
    )

    data class Config(
        val sectorDeg: Double = 45.0,
        val minSamplesPerBin: Int = 2,
        /** Сэмпл старше этой давности = «пакеты маяка пропали» → abort. */
        val stalePacketMs: Long = 40_000,
        /**
         * Окно дедупа packetId, мс. Дедуп нужен против BURST-повторов одного
         * пакета (position+routing-ack в одну секунду), а НЕ против следующего
         * планового пинга: маяк отвечает тем же payload → тот же MeshPacket.id.
         * Вечный дедуп по id отбрасывал каждый следующий плановый пинг и
         * удваивал набор бина (1 бин ≈ 24 с вместо 12): при 40-секундном
         * stale-гейте прогон успевал оборваться, не накобив покрытие.
         */
        val dedupWindowMs: Long = 3_000,
        /** Hard-cap прогона: после — finish по накопленному (не abort). */
        val runTimeoutMs: Long = 240_000,
        /** Насыщение приёмника: выше порога сэмпл «прокалывается» (не в бин). */
        val saturateDb: Double = Double.NaN,
        /** Непрерывных прокаленных замеров подряд → abort (цель в насыщении). */
        val satAbortN: Int = 6,
        /** Отклонение от медианы бина, дБ — за это считаем выбросом. */
        val outlierDb: Double = 8.0,
        val gateAntipodeDb: Double = 8.0,
        /** Sanity depth для HIGH: ниже — шум, не «уверенный пеленг». */
        val minDepthDb: Double = 2.0,
        /** Потолок веса бина в МНК: защита от доминирования одного бина. */
        val weightCap: Int = 8,
        /** Пороги bootstrap-устойчивости (переключение на добор-подсказки). */
        val bootstrapMinBins: Int = 5,
        val bootstrapMinCoverageDeg: Double = 180.0,
        val bootstrapMinDepthDb: Double = 2.0,
        /** Возраст пассивного окна: старше — авто-сброс (модель свежая). */
        val collectMaxAgeMs: Long = 600_000,
        // ── P3: ведомый равномерный оборот (MOVE → ALIGN → HOLD) ──────────────
        /** Скорость ползания стрелки к центру бина, °/с. */
        val arrowSlewDegPerSec: Double = 18.0,
        /** Порог совмещения курса с центром бина, ° (≤ sectorDeg/2). */
        val alignTolDeg: Double = 20.0,
        /** Максимум стоянки в одном бине, мс (защита от вечно молчащего маяка). */
        val holdTimeoutMs: Long = 60_000,
        /** Направление обхода: +1 по часовой, −1 против. */
        val direction: Int = +1,
        /** Плановый период пинга маяка, мс — база арифметики стоянки (K+1)×12 с. */
        val pingPeriodMs: Long = 12_000,
        /**
         * T1.4: компенсация задержки rx, мс. RssiPkt — усреднение по пакету:
         * эффективный момент ≈ конец приёма − T_air/2 (LONG_FAST T_air ≈ 0.58 с
         * → ≈0.29 с) + BLE-доставка 0.1–0.2 с ≈ 0.4–0.5 с. Курс для атрибуции
         * бина берётся в момент `rxMs − rxLatencyOffsetMs`. Дефолт 0 — старые
         * тесты не меняют семантику; боевой конфиг движка передаёт 550 мс.
         */
        val rxLatencyOffsetMs: Long = 0L,
        /**
         * T1.4: ω-гейт пассивного сбора, °/с. При быстром вращении корпуса
         * уровень в пакете — среднее по разным направлениям: такой сэмпл не
         * кладётся в бин (счётчик [rejectedFastRotation]). В paced-HOLD гейт
         * НЕ применяется: там пользователь замирает по команде стрелки.
         */
        val omegaGateDps: Double = 15.0,
        /**
         * T2.2: эталонный разброс σ_r (дБ) для нормированных весов
         * w_norm = (σ_r/σ_i)². 0 — веса выключены (старый путь: w = n);
         * боевой конфиг движка передаёт calibration.sigmaR.
         */
        val sigmaR: Double = 0.0,
    ) {
        /** NaN-порог saturateDb трактуем как «гейт насыщения выключен». */
        val saturationEnabled: Boolean get() = !saturateDb.isNaN()
    }

    enum class Phase { IDLE, RUNNING, DONE }
    enum class Gate { HIGH, MEDIUM, LOW }

    /**
     * Промпт для UI (ведомый равномерный оборот, P3).
     * [targetDeg] — центр текущего бина (стрелка ползёт к нему); во время
     * ALIGN — курс пользователя не совпал, стрелка ждёт. Счётчики сектора
     * [sectorSamples]/[sectorTarget] сохранены для совместимости с UI.
     * [moving] — стрелка ещё ползёт; [alignErrDeg] — несовмещение при ALIGN;
     * [etaMs] — расчётное время до финиша.
     */
    data class Prompt(
        val targetDeg: Double?,
        val sectorSamples: Int,
        val sectorTarget: Int,
        val filled: Int,
        val total: Int,
        val note: String,
        val moving: Boolean = false,
        val alignErrDeg: Double? = null,
        val etaMs: Long = 0,
    )

    data class Result(
        val bearingDeg: Double, val gate: Gate, val confidence: Double, val sigmaDeg: Double,
        val depthDb: Double, val residualDb: Double,
        val coveredSectors: Int, val totalSectors: Int,
        /** true — результат пассивного окна (живая модель круга вне скана). */
        val passive: Boolean = false,
        /**
         * PHYS-фикс (scan360-postfilter): подозрение на «ось тела»/переворот.
         * Картина бина уравновешена между φ и φ+180° (imbalance <
         * [SHADOW_IMBALANCE_TOL]) — фит мог залочиться на ось тела/экрана,
         * а не на пеленг:confidence понижена до LOW-эквивалента.
         */
        val shadowSuspect: Boolean = false,
        /**
         * PHYS-фикс (Commit 0/1): доля второй гармоники в остатках МНК-фита
         * первой гармоники — `hypot(C2, S2) / Σ|r_i|` ∈ [0, 1] (0 — остаток
         * не содержит 2× осцилляции, 1 — чистая вторая гармоника = ось тела).
         *
         * Это ДИАГНОСТИЧЕСКОЕ поле: в lite-ветке на гейт не влияет
         * (решение принимает [shadowSuspect]), но обязано быть видимым в
         * публичном контракте — иначе контракт-тест K7 («идеальный фит →
         * rho2 = 0») нечем ассертить. В full-ветке это поле становится
         * входом гейта ([SHADOW_RHO_TOL]).
         */
        val rho2: Double = 0.0,
        /**
         * PHYS-фикс (Commit 1): АМПЛИТУДА 2-й гарmonики по остаткам фита, дБ —
         * фактический вход гейта тени ([SHADOW_AMP2_MIN_DB] + [SHADOW_RATIO_TOL]).
         * Публикуется в публичном контракте: по нему гейт проверяется в тестах
         * (`amp2 separates axis from noise where rho2 cannot`) и читается
         * в полевой приёмке (JSONL).
         */
        val amp2Db: Double = 0.0,
    )

    /** Частичный фит: результат solve3 + метрики качества для bootstrap/gate. */
    private data class Fit(
        val phiDeg: Double, val depthDb: Double, val residualDb: Double,
        val coveredBins: Int, val coverageDeg: Double, val antipodeCovered: Boolean,
        /**
         * Константа модели a (средний уровень за круг). Нужна для
         * outlier-гейта в [modelPrediction]: «ожидаемый уровень в этом
         * направлении» = a + depth·cos(θ − φ).
         */
        val aDb: Double = 0.0,

        /**
         * PHYS-фикс (Commit 1): доля второй гармоники в остатках фита —
         * ДИАГНОСТИКА, в гейте НЕ участвует. См. [amp2Db] и замеры в
         * [quickFit]: на сетке 8 бинов доля насыщается на 1/√2 и не
         * различает ось тела от шума.
         */
        val rho2: Double = 0.0,
        /**
         * PHYS-фикс (Commit 1): АМПЛИТУДА второй гармоники по остаткам
         * первой-гармоничного фита, дБ — ЕДИНСТВЕННЫЙ вход гейта тени
         * ([SHADOW_AMP2_MIN_DB] + [SHADOW_RATIO_TOL] в finish()/tickCollecting()).
         */
        val amp2Db: Double = 0.0,
    )

    val binCount = (360.0 / cfg.sectorDeg).roundToInt()

    var phase = Phase.IDLE; private set
    var result: Result? = null; private set

    /** Причина abort (насыщение/пропали пакеты/недостаточно покрытия) — advice UI. */
    var abortReason: String? = null; private set

    /** Сколько сэмплов отсеяно как насыщение (за весь прогон) — диагностика. */
    var saturatedCount = 0; private set

    /** Сколько сэмплов отсеяно как выбросы/дубли — диагностика в UI. */
    var rejectedCount = 0; private set

    /**
     * Бины, накопленные в ПРОШЛОМ прерванном прогоне: abort больше не стирает
     * работу пользователя. При старте нового прогона они подхватываются
     * (keepCarryover) — пользователь добирает покрытие вместо «с нуля».
     */
    private val carryover = Array(binCount) { mutableListOf<Sample>() }

    /** Есть ли накопленное с прошлого прерванного прогона (для подсказки UI). */
    val hasCarryover: Boolean get() = carryover.any { it.isNotEmpty() }

    /**
     * Пассивный сбор («живая модель круга»): бины копятся с каждого пакета
     * маяка БЕЗ запуска скана (включается движком в режиме «ПОИСК БЕЗ
     * КООРДИНАТ»). Фаза при этом остаётся IDLE — механика RUNNING/DONE
     * не затрагивается. Устойчивый фит окна пересчитывается в [tick] и
     * публикуется в `result` с [Result.passive]=true.
     */
    var collecting = false; private set

    /** Время начала текущего пассивного окна (для сброса по возрасту). */
    private var collectStartMs = 0L

    /**
     * Координаты OWN-фикса в момент начала пассивного окна. Позиционное
     * старение: сместился на > [collectMaxDriftM] — окна больше нет
     * (модель круга привязана к точке замера). NaN — координата неизвестна,
     * проверка отключена.
     */
    private var collectLat = Double.NaN
    private var collectLon = Double.NaN

    /** Якорь пассивного окна — диагностика/тесты (NaN — не выставлен). */
    val collectAnchorLat: Double get() = collectLat
    val collectAnchorLon: Double get() = collectLon

    /* ── Commit 2: ЗАМОРОЖЕННЫЙ якорь РУЧНОГО скана ────────────────────────
       Почему НЕ [collectLat]/[collectLon]: это якорь ППАССИВНОГО окна, его
       тянет за позицией [noteWindowPosition] (перепривязка при дрейфе >
       ANCHOR_SNAP_M=50 м) — поэтому windowStale() во время collecting
       структурно ≈always false и для MANUAL-результата непригоден.
       Ручной якорь обязан быть ЗАМОРОЖЕН в момент finish(): результат
       «пик 360° с точки X» описывает КАРТИНУ ВОКРУГ X; ушли — φ устарел. */

    /** Широта own в момент finish() ручного скана (NaN — не выставлен). */
    var scanAnchorLat: Double = Double.NaN
        private set

    /** Долгота own в момент finish() ручного скана (NaN — не выставлен). */
    var scanAnchorLon: Double = Double.NaN
        private set

    /** Момент finish() ручного скана, мс (0 — не выставлен). */
    var scanAnchorMs: Long = 0L
        private set

    /** Точность GNSS того фикса, с которым выставлен якорь (м; 0 — неизвестна). */
    var scanAnchorAccuracyM: Float = 0f
        private set

    /**
     * Commit 2: точка привязки для СЛЕДУЮЩЕГО finish() — движок сообщает
     * текущий own-фикс (вызывается на каждом хорошим GNSS-фиксе).
     *
     * Зачем не параметры finish(): [tick] вызывает finish() сам (в двух
     * местах — полный обход и «всё готово вокруг φ»), пробрасывать через tick
     * own-координаты значило бы менять его подпись и ломать путь юнит-тестов.
     * Хранить latest own здесь — тот же контракт, что у [noteWindowPosition],
     * но для MANUAL-якоря значение ФИКСИРУЕТСЯ в finish() и больше не меняется.
     */
    fun noteOwnForScanFinish(lat: Double?, lon: Double?, accuracyM: Float = 0f) {
        if (lat == null || lon == null) return
        finishOwnLat = lat
        finishOwnLon = lon
        if (accuracyM > 0f) finishOwnAccuracyM = accuracyM
    }

    private var finishOwnLat: Double = Double.NaN
    private var finishOwnLon: Double = Double.NaN
    private var finishOwnAccuracyM: Float = 0f

    /**
     * Смещение own от якоря ручного скана, м (null — якорь не выставлен или
     * позиция неизвестна). Читается движком для лога/арбитража.
     */
    fun scanAnchorDisplacementM(lat: Double?, lon: Double?): Double? {
        if (scanAnchorLat.isNaN() || scanAnchorLon.isNaN()) return null
        if (lat == null || lon == null) return null
        return Geo.distance(scanAnchorLat, scanAnchorLon, lat, lon)
    }

    /**
     * Commit 2: устарел ли РУЧНОЙ (passive=false) результат по перемещению
     * или возрасту.
     *
     * Порог — адаптивный, по той же логике что [driftThresholdM] у пассивного
     * окна:
     *   max(SCAN_STALE_MIN_M, SCAN_STALE_PARALLAX_FACTOR·estM, acc·SCAN_STALE_ACC_FACTOR)
     *
     * Параллаксный член (0.15·estM): ушёл на 60 м при цели в 1.4 км — картина
     * круга та же (0.15·1400 = 210 > 60), результат ещё ведёт; ушёл на 300 м —
     * устарел. Адаптивный член по точности работает при acc > 50/1.5 ≈ 33 м
     * (подлесок): при acc = 30 м порог остаётся жёстким 50 м, при acc = 60 м — 90 м.
     *
     * Пассивный путь ([windowStale]) НЕ затрагивается — у него своя механика.
     */
    fun manualResultStale(
        ownLat: Double?,
        ownLon: Double?,
        ownAccuracyM: Float = 0f,
        estM: Double? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (scanAnchorLat.isNaN() || scanAnchorLon.isNaN()) return false
        // Возраст: MANUAL-результат старше SCAN_RESULT_MAX_AGE_MS — не ведём.
        if (scanAnchorMs > 0L && nowMs - scanAnchorMs > SCAN_RESULT_MAX_AGE_MS) return true
        if (ownLat == null || ownLon == null) return false
        val d = Geo.distance(scanAnchorLat, scanAnchorLon, ownLat, ownLon)
        val floorM = maxOf(
            SCAN_STALE_MIN_M,
            SCAN_STALE_PARALLAX_FACTOR * (estM ?: 400.0),
        )
        val accFloor = if (ownAccuracyM > 0f) ownAccuracyM.toDouble() * SCAN_STALE_ACC_FACTOR else 0.0
        return d > maxOf(floorM, accFloor)
    }

    /**
     * Точность GNSS-фикса, с которым якорь окна последний раз выставлялся.
     * T1.3: порог старения динамический — [driftThresholdM]; 0 — точность
     * неизвестна (работает жёсткий минимум [PASSIVE_DRIFT_M]).
     */
    var windowAccuracyM: Float = 0f
        private set

    /**
     * Порог позиционного старения пассивного окна, м (T1.3):
     * `max(PASSIVE_DRIFT_M, windowAccuracyM · ACC_DRIFT_FACTOR)`.
     * В подлеске точность GNSS 20–30 м: жёсткие 20 м сбрасывали окно на
     * шуме стояния, хотя реальной привязки к месту не было. Механика
     * сброса (движок, честный note) не меняется — только величина порога.
     */
    val driftThresholdM: Double
        get() = maxOf(PASSIVE_DRIFT_M, windowAccuracyM.toDouble() * ACC_DRIFT_FACTOR)

    /**
     * Жёсткий минимум порога старения — [PASSIVE_DRIFT_M]; см. [driftThresholdM].
     */
    val collectMaxDriftM: Double get() = PASSIVE_DRIFT_M

    /**
     * Включить пассивный сбор. По умолчанию окно чистое; [keepResult]=true —
     * «продолжение после ручного скана»: результат DONE и накопленные бины
     * СОХРАНЯЮТСЯ (стрелка не гаснет после финиша скана), новые пакеты
     * уточняют медианы существующих бинов. [lat]/[lon] — точка привязки
     * окна (позиционное старение, см. [collectLat]).
     */
    fun startCollecting(
        nowMs: Long = System.currentTimeMillis(),
        keepResult: Boolean = false,
        lat: Double = Double.NaN,
        lon: Double = Double.NaN,
        accuracyM: Float = 0f,
    ) {
        collecting = true
        if (!keepResult) {
            result = null
            abortReason = null
            saturatedCount = 0; rejectedCount = 0
            windowAccuracyM = 0f
            samples.forEach { it.clear() }
        }
        collectStartMs = nowMs
        collectLat = lat; collectLon = lon
        if (accuracyM > 0f) windowAccuracyM = accuracyM
    }

    /** Выключить пассивный сбор и очистить окно. */
    fun stopCollecting(nowMs: Long = System.currentTimeMillis()) {
        collecting = false
        result = null
        saturatedCount = 0; rejectedCount = 0
        windowAccuracyM = 0f
        samples.forEach { it.clear() }
        collectStartMs = nowMs
        collectLat = Double.NaN; collectLon = Double.NaN
    }

    /**
     * Позиционное старение пассивного окна: пользователь ушёл от точки
     * привязки окна дальше [collectMaxDriftM] — φ устарел, не отдаём.
     * Без координат окна (NaN) или точки привязки — false (не стареем).
     */
    fun windowStale(lat: Double?, lon: Double?): Boolean {
        // Якорь не выставлен (NaN): при collecting якорь ЕДЕТ за фиксами
        // (noteWindowPosition в onOwnFix, T1.3) — окно по дрейфу не стареет;
        // при !collecting позиционная проверка к passive-результату неприменима.
        if (collectLat.isNaN() || collectLon.isNaN()) return false
        if (lat == null || lon == null) return false
        val d = Geo.distance(collectLat, collectLon, lat, lon)
        return d > driftThresholdM
    }

    /**
     * Тянуть точку привязки пассивного окна за текущей позицией.
     *
     * Смысл: модель круга описывает КАРТИНУ ВОКРУГ ТЕКУЩЕЙ ПОЗИЦИИ, а не
     * точку старта. Без этого вызова окно умирало по дрейфу, хотя пользователь
     * просто шёл прямо и бины продолжали копиться — стрелка гасла без причины.
     * Вызывается движком на каждом пакете пассивного сбора.
     */
    /**
     * Перепривязка якоря пассивного окна (T1.3): движок вызывает на каждом
     * ХОРОШЕМ GNSS-фиксе во время collecting — якорь следует за позицией,
     * а точность фикса задаёт динамический порог [driftThresholdM].
     */
    fun noteWindowPosition(lat: Double?, lon: Double?, accuracyM: Float = 0f) {
        if (!collecting) return
        if (lat == null || lon == null) return
        if (accuracyM > 0f) windowAccuracyM = accuracyM
        // Перетягиваем якорь ТОЛЬКО когда ушли дальше ANCHOR_SNAP_M: в пределах
        // snap-порога бины — та же локация, а дрейф от СТАРОГО якоря остаётся
        // измеримым (иначе якорь, едущий за каждым фиксом, обнулил бы сброс).
        val anchorSet = !collectLat.isNaN() && !collectLon.isNaN()
        val near = anchorSet && Geo.distance(collectLat, collectLon, lat, lon) <= ANCHOR_SNAP_M
        if (!anchorSet || !near) {
            collectLat = lat
            collectLon = lon
        }
    }

    private val samples = Array(binCount) { mutableListOf<Sample>() }
    private var startMs = 0L
    private var lastHeadingMs = 0L; private var lastPacketMs = 0L
    /** Непрерывные прокаленные (насыщение) замеры подряд — для satAbortN. */
    private var consecutiveSat = 0
    private val ring = ArrayDeque<Pair<Long, Double>>()
    /** packetId последнего принятого пакета — дедуп burst-повторов. */
    private var lastPacketId: Int? = null
    /** Время приёма пакета с [lastPacketId] — граница окна дедупа. */
    private var lastPacketIdMs = 0L
    /** Сколько пакетов отсеяно именно дедупом (диагностика «почему бины не растут»). */
    var dupCount = 0; private set
    /** Сколько пакетов отсеяно отсутствием азимута (компас молчит). */
    var noHeadingCount = 0; private set

    /** T1.4: сколько сэмплов пассивного окна отсеяно ω-гейтом (быстрое вращение). */
    var rejectedFastRotation = 0; private set

    // ── P3: состояние ведомого равномерного оборота (MOVE → ALIGN → HOLD) ────

    /** Порядок обхода бинов: старт от ближайшего к курсу, далее шагом [Config.direction]. */
    private var sweepOrder: List<Int> = emptyList()
    /** Индекс текущего бина в [sweepOrder]. */
    private var sweepIdx = 0
    /** Текущий угол стрелки (ведомая), градусы — ползёт к центру бина. */
    private var arrowDeg = 0.0
    /** Начало стоянки (HOLD) в текущем бине, мс; 0 — стрелка ещё не встала. */
    private var holdStartMs = 0L
    /** Время последнего тика, мс (dt для slew стрелки). */
    private var lastTickMs = 0L
    /** Бины, где по hold-таймауту так и не набрались замеры (диагностика/ETA). */
    private var sectorNoData = 0

    /** Ведомый цикл MOVE→ALIGN→HOLD (P3). false — свободный оборот (тесты/legacy). */
    private var scanPaced = true

    /**
     * Запустить прогон. [keepBins]=true — накопленные бины сохраняются
     * (prefill из пассивного окна); false — бины чистятся (carryover
     * прерванного прогона всё равно подхватывается). Пассивный сбор
     * внутри прогона выключается сам (collecting=false): onPacket во время
     * RUNNING идёт в ручной пайплайн с дедупом.
     *
     * [paced]=true — ведомый цикл MOVE→ALIGN→HOLD (P3, боевой путь);
     * false — свободный оборот (opportunistic binning + авто-финиш по
     * покрытию): режим сохранён для юнит-тестов фита.
     */
    fun start(nowMs: Long, keepBins: Boolean = false, paced: Boolean = true) {
        scanPaced = paced
        phase = Phase.RUNNING; result = null
        abortReason = null; saturatedCount = 0; rejectedCount = 0
        dupCount = 0; noHeadingCount = 0
        if (!keepBins) {
            // Прерванный прогон НЕ пропал: его бины — отправная точка нового.
            for (i in samples.indices) {
                samples[i].clear()
                samples[i].addAll(carryover[i])
                carryover[i].clear()
            }
        }
        startMs = nowMs; lastHeadingMs = nowMs; lastPacketMs = nowMs
        consecutiveSat = 0
        ring.clear(); lastPacketId = null
        // P3: ведомый цикл. Стрелка стартует с текущего курса; обход —
        // только недобранные бины, от ближайшего к курсу далее по direction.
        arrowDeg = headingAt(nowMs) ?: 0.0
        sweepOrder = buildSweepOrder(arrowDeg)
        sweepIdx = 0
        holdStartMs = 0L
        lastTickMs = nowMs
        sectorNoData = 0
        // Ручной прогон имеет приоритет: окно пассивного сбора выключено,
        // но бины НЕ трогаем (prefill-сценарий P3.4).
        collecting = false
        collectStartMs = nowMs
        collectLat = Double.NaN; collectLon = Double.NaN
    }

    /**
     * Порядок обхода: бины с samples.size < minSamplesPerBin, ближайший к
     * курсу первым, далее в направлении [Config.direction] через sectorDeg.
     */
    private fun buildSweepOrder(curDeg: Double): List<Int> {
        val need = (0 until binCount).filter { samples[it].size < cfg.minSamplesPerBin }
        if (need.isEmpty()) return emptyList()
        val centers = DoubleArray(binCount) { it * cfg.sectorDeg + cfg.sectorDeg / 2 }
        val first = need.minByOrNull { angDist(centers[it], curDeg) } ?: need.first()
        val order = ArrayList<Int>(need.size)
        var cur = first
        repeat(need.size) {
            order.add(cur)
            cur = ((cur + cfg.direction).mod(binCount) + binCount).mod(binCount)
            // Пропускаем бины, уже добраные (могли накопиться в HOLD прошлых шагов).
            var guard = 0
            while (samples[cur].size >= cfg.minSamplesPerBin && guard++ < binCount) {
                cur = ((cur + cfg.direction).mod(binCount) + binCount).mod(binCount)
            }
        }
        return order
    }

    fun cancel() {
        phase = Phase.IDLE; result = null; abortReason = null
        // Пассивное окно тоже чистое: cancel — полный сброс сканера.
        saturatedCount = 0; rejectedCount = 0
        dupCount = 0; noHeadingCount = 0
        samples.forEach { it.clear() }
        carryover.forEach { it.clear() }
        collectLat = Double.NaN; collectLon = Double.NaN
    }

    fun filledBins(): Int = samples.count { it.isNotEmpty() }

    /**
     * Удалить сэмпл с заданным packetId из любого бина.
     * Возвращает true, если сэмпл найден и удалён.
     */
    fun removeSampleByPacketId(packetId: Int): Boolean {
        for (bin in samples.indices) {
            val idx = samples[bin].indexOfFirst { it.packetId == packetId }
            if (idx >= 0) {
                samples[bin].removeAt(idx)
                return true
            }
        }
        return false
    }

    /**
     * Sliding re-anchor: keep bins whose samples were recorded within
     * [maxDistM] of the new anchor and younger than [maxAgeMs].
     * Clears remaining samples. Returns number of kept samples.
     */
    fun reAnchorWindow(
        nowMs: Long,
        newLat: Double,
        newLon: Double,
        maxDistM: Double = 80.0,
        maxAgeMs: Long = 120_000L,
    ): Int {
        var kept = 0
        for (bin in samples.indices) {
            val surviving = samples[bin].filter { s ->
                s.tsMs > 0L && nowMs - s.tsMs <= maxAgeMs &&
                    !s.anchorLat.isNaN() && !s.anchorLon.isNaN() &&
                    Geo.distance(newLat, newLon, s.anchorLat, s.anchorLon) <= maxDistM
            }
            kept += surviving.size
            samples[bin].clear()
            samples[bin].addAll(surviving)
        }
        result = null
        collectLat = newLat
        collectLon = newLon
        return kept
    }

    /**
     * Сколько замеров накоплено в бин [bin] — диагностика добора бина до
     * [Config.minSamplesPerBin] (видимо в тесте и в отладочной сводке).
     */
    fun sampleCountOf(bin: Int): Int = if (bin in samples.indices) samples[bin].size else 0

    /**
     * Медиана сырых уровней S (дБм) бина [bin] — для сводки DONE в SessionLog
     * («бины: центр → медиана S → число замеров»). Пустой бин → null.
     */
    fun binMedianS(bin: Int): Double? {
        if (bin !in samples.indices || samples[bin].isEmpty()) return null
        return median(samples[bin].map { it.level })
    }

    /** Насыщение продолжается непрерывно ≥ satAbortN — abort-гейт для движка. */
    val inSaturationZone: Boolean
        get() = cfg.saturationEnabled && consecutiveSat >= cfg.satAbortN

    /**
     * Завершить скан abort-ом. Накопленные бины НЕ стираются: уходят в
     * [carryover] и подхватываются следующим [start] — иначе один провал
     * пакетов обнулял минуты вращения и пользователь начинал с нуля.
     */
    fun abort(reason: String) {
        if (phase != Phase.RUNNING) return
        for (i in samples.indices) {
            carryover[i].clear()
            carryover[i].addAll(samples[i])
        }
        phase = Phase.IDLE; result = null; abortReason = reason
    }


    fun onHeading(tsMs: Long, deg: Double) {
        lastHeadingMs = tsMs
        ring.addLast(tsMs to deg); while (ring.size > 400) ring.removeFirst()
    }

    /**
     * @param packetId id меш-пакета (дедуп burst-повторов: один пакет = один
     *        сэмпл); null — дедуп отключён (тесты/legacy).
     * @param snrDb T2.2: SNR пакета (дБ) — для нормированного веса (null =
     *        идеал: w_norm = 1, поведение прежнее).
     * @param accuracyM T2.2: точность GNSS-фикса, м (0 = идеал).
     * @param omegaDps T2.2: |ω| курса, °/с (0 = идеал).
     * @param tsMs момент замера, мс (0 = не задан).
     */
    fun onPacket(
        rxTimeMs: Long,
        sDb: Double,
        packetId: Int? = null,
        snrDb: Double? = null,
        accuracyM: Float = 0f,
        omegaDps: Double = 0.0,
        tsMs: Long = 0L,
    ) {
        if (phase != Phase.RUNNING) {
            // Пассивный сбор: тот же пайплайн, но без abort-таймеров и prompt-тики.
            // Окно чистится по возрасту в [tick]; старт/стоп — движок (blind-режим).
            if (!collecting || phase == Phase.DONE) return
            collectPacket(rxTimeMs, sDb, snrDb, accuracyM, omegaDps, tsMs, packetId)
            return
        }
        // Дедуп: BURST-повтор того же пакета (SDK/routing-ack в ту же секунду).
        // Граница — [cfg.dedupWindowMs], а не «всегда»: плановый пинг раз в 12 с
        // несёт тот же MeshPacket.id, и вечный дедуп отбрасывал бы его целиком
        // (1 бин вместо 2 замеров за 24 с → прогон не успевал набрать покрытие).
        if (packetId != null && packetId == lastPacketId &&
            rxTimeMs - lastPacketIdMs <= cfg.dedupWindowMs
        ) {
            dupCount++; rejectedCount++; return
        }
        lastPacketId = packetId
        lastPacketIdMs = rxTimeMs
        lastPacketMs = rxTimeMs
        // Насыщение: замер недостоверен (плоская диаграмма, прыжки ±10 дБ).
        // Прокалываем (не в бин); непрерывно ≥ satAbortN → движок делает abort.
        if (cfg.saturationEnabled && sDb >= cfg.saturateDb) {
            saturatedCount++; consecutiveSat++
            return
        }
        consecutiveSat = 0
        /* T1.4: курс — в момент РАДИОПРИЁМА, а не доставки по BLE: эффективный
           момент пакета ≈ rxTimeMs − rxLatencyOffsetMs. headingAt при
           недостоточной истории фолбечится на самый ранний сэмпл кольца. */
        val h = headingAt(rxTimeMs - cfg.rxLatencyOffsetMs)
        if (h == null) {
            // Пакет принят, но азимута нет — замер неатрибуируем. Считаем:
            // иначе «компас молчит» выглядит как «маяк молчит».
            noHeadingCount++
            return
        }
        val bin = binOf(h)
        // Робастный отсев: внутри сектора истинный уровень ~постоянен,
        // поэтому отклонение от медианы > outlierDb — fading/мусор.
        val cur = samples[bin]
        if (cur.isNotEmpty()) {
            val med = median(cur.map { it.level })
            if (abs(sDb - med) > cfg.outlierDb) { rejectedCount++; return }
        }
        cur.add(Sample(sDb, snrDb, accuracyM, omegaDps, tsMs, packetId = packetId))
    }

    /**
     * Сэмпл пассивного окна: дедуп, насыщение-прокол, outlier-отсев, бин по
     * курсу. Без lastPacketId-дедупа между окнами (панель дедупа общая) —
     * packetId в пассиве не дедупим: окно живёт долго и id могут повторяться.
     *
     * Outlier-гейт — по ГЛОБАЛЬНОЙ медиане окна, а не по медиане своего бина:
     * внутри бина всего [Config.minSamplesPerBin] замера, медиана двух = их
     * среднее, и отклонение от неё почти никогда не превышало outlierDb — гейт
     * был мёртвым и multipath-мусор попадал в бин. Глобальная медиана — это
     * «типичный уровень за весь круг» и отклонение от неё действительно
     * означает всплеск.
     */
    private fun collectPacket(
        rxTimeMs: Long,
        sDb: Double,
        snrDb: Double? = null,
        accuracyM: Float = 0f,
        omegaDps: Double = 0.0,
        tsMs: Long = 0L,
        packetId: Int? = null,
    ) {
        if (cfg.saturationEnabled && sDb >= cfg.saturateDb) {
            saturatedCount++
            return
        }
        // T1.4: курс в момент радиоприёма (компенсация T_air/2 + BLE).
        val rxMs = rxTimeMs - cfg.rxLatencyOffsetMs
        /* T1.4: ω-гейт — при быстром вращении уровень пакета усреднён по
           разным направлениям, бин такому замеру не доверяем. Считаем ω по
           кольцу азимута на интервале 300–600 мс вокруг rxMs. */
        val omega = omegaAt(rxMs)
        if (omega != null && abs(omega) > cfg.omegaGateDps) {
            rejectedFastRotation++
            return
        }
        val h = headingAt(rxMs)
        if (h == null) { noHeadingCount++; return }
        val bin = binOf(h)
        /* Outlier-гейт — по ПРЕДСКАЗАНИЮ МОДЕЛИ для этого угла, а не по
           медиане своего бина и не по глобальной медиане:
            - медиана своего бина мертва: внутри бина minSamplesPerBin замера,
              у двух это среднее, и отклонение от него редко превышает outlierDb;
            - глобальная медиана ВРЕДИТ: косинусоида на всём круге даёт разброс
              до depth дБ, и боковые бины (±90° от маяка) отбрасывались бы как
              «выброс» — ровно в самых информативных точках (полевой тест это
              поймал: 8 бинов вместо 6).
           Правильный эталон: «ожидаемый уровень в этом направлении» из
           текущего фита. Пока фита нет — гейт молчит (сравнивать не с чем). */
        val pred = modelPrediction(bin)
        if (pred != null && abs(sDb - pred) > cfg.outlierDb) {
            rejectedCount++
            return
        }
        samples[bin].add(
            Sample(sDb, snrDb, accuracyM, omegaDps, tsMs,
                packetId = packetId,
                anchorLat = collectLat,
                anchorLon = collectLon,
            ),
        )
    }

    /**
     * Ожидаемый уровень в центре бина [bin] по текущему фиту модели круга
     * (a + A·cosθ + B·sinθ). null — фита ещё нет (бинов < 3, система вырождена).
     */
    private fun modelPrediction(bin: Int): Double? {
        val fit = quickFit(cfg.sigmaR) ?: return null
        val th = Math.toRadians(bin * cfg.sectorDeg + cfg.sectorDeg / 2)
        return fit.aDb + fit.depthDb * cos(th - Math.toRadians(fit.phiDeg))
    }

    /**
     * Тик 1 Гц из движка: RUNNING — ведомый цикл MOVE→ALIGN→HOLD (P3),
     * IDLE+collecting — пассивный сброс/публикация.
     * @return [Prompt] для UI или null (abort/финиш/не-Running).
     */
    fun tick(nowMs: Long): Prompt? {
        if (phase != Phase.RUNNING) {
            // Пассивный режим: сброс по возрасту + публикация живого фита.
            if (collecting) tickCollecting(nowMs)
            return null
        }
        // Таймаут БЕЗ пакетов: маяк молчит дольше stalePacketMs — скан без
        // пакетов бессмыслен, abort с честной причиной.
        if (lastPacketMs != 0L && nowMs - lastPacketMs > cfg.stalePacketMs) {
            abort("нет пакетов маяка ${nowMs - lastPacketMs} мс — проверьте выбор узла/пинг")
            return null
        }
        if (nowMs - startMs >= cfg.runTimeoutMs) {
            // Финиш по капу: result считается по накопленному (gate может быть
            // LOW/MEDIUM при недоборе) — это честная норма, не abort.
            finish()
            return null
        }
        if (!scanPaced) {
            // Свободный оборот (opportunistic binning): авто-финиш по покрытию
            // информативных секторов вокруг BEST φ, промпт добора — путь
            // юнит-тестов фита (paced=false) и legacy-вызовов.
            val fit = quickFit(cfg.sigmaR)
            if (fit != null && isReadyAround(fit.phiDeg)) { finish(); return null }
            val note = when {
                nowMs - lastHeadingMs > 2_000 -> "КОМПАС МОЛЧИТ — проверьте датчик/экран"
                nowMs - lastPacketMs > 24_000 -> "НЕТ ПАКЕТОВ МАЯКА — проверьте выбор/пинг"
                else -> ""
            }
            return buildPrompt(fit, note)
        }
        val dt = if (lastTickMs == 0L) 0.0 else (nowMs - lastTickMs) / 1000.0
        lastTickMs = nowMs
        while (true) {
            if (sweepIdx >= sweepOrder.size) { finish(); return null }
            val bin = sweepOrder[sweepIdx]
            val center = binCenter(bin)
            // 1) MOVE: стрелка ползёт к центру бина — пользователь идёт за ней.
            if (angDist(arrowDeg, center) > 0.5) {
                arrowDeg = stepToward(arrowDeg, center, cfg.arrowSlewDegPerSec * dt, cfg.direction)
                return sweepPrompt(bin, center, moving = true, alignErr = null, nowMs)
            }
            // 2) ALIGN: стрелка встала на центр — ждёт совмещения курса пользователя.
            val h = headingAt(nowMs)
            val err = h?.let { angDist(it, center) } ?: 180.0
            if (h == null || err > cfg.alignTolDeg)
                return sweepPrompt(bin, center, moving = false, alignErr = err, nowMs)
            // 3) HOLD: замираем, пока копятся замеры; hold-таймаут — идём дальше.
            if (holdStartMs == 0L) holdStartMs = nowMs
            val n = samples[bin].size
            if (n >= cfg.minSamplesPerBin || nowMs - holdStartMs > cfg.holdTimeoutMs) {
                if (n < cfg.minSamplesPerBin) sectorNoData++
                sweepIdx++; holdStartMs = 0L; continue
            }
            return sweepPrompt(bin, center, moving = false, alignErr = 0.0, nowMs)
        }
    }

    /** Промпт текущего бина ведомого цикла + диагностика «почему бины не растут». */
    private fun sweepPrompt(bin: Int, center: Double, moving: Boolean, alignErr: Double?, nowMs: Long): Prompt {
        val n = samples[bin].size
        val note = when {
            nowMs - lastHeadingMs > 2_000 -> "КОМПАС МОЛЧИТ — проверьте датчик/экран"
            moving -> "ПЛАВНО ПОВЕРНИТЕСЬ ЗА СТРЕЛКОЙ"
            alignErr != null && alignErr > 0.5 -> "ДОВЕРНИТЕ: стрелка ждёт вас (${alignErr.toInt()}°)"
            else -> "ЗАМРИТЕ — копим $n/${cfg.minSamplesPerBin}"
        }
        val diag = buildString {
            append(" бины ${filledBins()}/$binCount")
            if (dupCount > 0) append(", дублей $dupCount")
            if (noHeadingCount > 0) append(", без азимута $noHeadingCount")
            if (rejectedCount > dupCount) append(", выбросов ${rejectedCount - dupCount}")
            if (saturatedCount > 0) append(", насыщение $saturatedCount")
        }
        return Prompt(
            targetDeg = center,
            sectorSamples = n,
            sectorTarget = cfg.minSamplesPerBin,
            filled = filledBins(),
            total = binCount,
            note = note + diag,
            moving = moving,
            alignErrDeg = alignErr,
            etaMs = estimateEtaMs(),
        )
    }

    /**
     * Расчётное время до финиша: оставшиеся бины × (стоянка (minSamplesPerBin+1)
     * пинг-периодов + поворот сектора на скорости стрелки).
     */
    private fun estimateEtaMs(): Long {
        val remaining = (sweepOrder.size - sweepIdx).coerceAtLeast(0)
        val holdMs = (cfg.minSamplesPerBin + 1) * cfg.pingPeriodMs
        val turnMs = (cfg.sectorDeg / cfg.arrowSlewDegPerSec * 1000).toLong()
        return remaining * (holdMs + turnMs)
    }

    /** Центр бина, градусы. */
    private fun binCenter(bin: Int): Double = bin * cfg.sectorDeg + cfg.sectorDeg / 2

    /** Движение [cur] к [target] не более чем на [maxStepDeg] в направлении [dir]. */
    private fun stepToward(cur: Double, target: Double, maxStepDeg: Double, dir: Int): Double {
        if (angDist(cur, target) <= maxStepDeg) return target
        return if (dir >= 0) (cur + maxStepDeg) % 360.0
        else (cur - maxStepDeg + 360.0) % 360.0
    }

    /**
     * Завершить скан: МНК-фит по медианам бинов. Пустые/вырожденные бины →
     * result=null + abortReason (phase=IDLE), φ из пустой модели не считаем.
     *
     * Commit 2: [nowMs]/[ownLat]/[ownLon]/[ownAccuracyM] — параметры ЗАМОРОЖЕННОГО
     * якоря MANUAL-результата (см. [manualResultStale]). Все со значениями по
     * умолчанию — существующие вызовы и тесты (`scan.finish()`) не меняются;
     * движок передаёт свой текущий own-фикс, Scan360 о `own` не знает.
     *
     * Якорь ставится ТОЛЬКО здесь и только при успешном фите: прерванный
     * (abort) или вырожденный скан результата не имеет, и старить нечего.
     */
    @JvmOverloads
    fun finish(
        nowMs: Long = System.currentTimeMillis(),
        ownLat: Double = Double.NaN,
        ownLon: Double = Double.NaN,
        ownAccuracyM: Float = 0f,
    ): Result? {
        if (phase != Phase.RUNNING) return result
        val fit = quickFit(cfg.sigmaR)
        if (fit == null) {
            // Все бины пусты (сатурация) ИЛИ система вырождена (мало покрытия).
            phase = Phase.IDLE
            abortReason = if (filledBins() == 0)
                "насыщение — все замеры прокалывались: отойдите 50–100 м от цели"
            else
                "недостаточно покрытия для фита: доберите бока/тыл или повторите с другой точки"
            return null
        }
        val gate = gateOf(fit)
        /* PHYS-фикс (scan360-postfilter): подозрение на ось тела — confidence
           понижается до LOW-эквивалента (0.25): гейт качества фита (gateOf)
           меряет ТОЛЬКО качество фита, а не физическую правильность — фит на
           оси тела получает честный HIGH (большой depth, низкий residual), но
           φ на такой дистанции — монета 50/50 с φ+180° (переворот на 180° —
           полевой симптом «СКАН 360 показал направление в другую сторону»). */
        /* Commit 1: гейт тени — АМПЛИТУДА 2-й гармонiki против depth первой
           (двухкритериальный). См. [SHADOW_AMP2_MIN_DB]/[SHADOW_RATIO_TOL]
           и вывод в [quickFit]: предыдущая попытка на доле (rho2) опровергнута
           замером — на сетке 8 бинов доля насыщается на 1/√2 ≈ 0.707 при любой
           амплитуде, а шум достигал 0.761 (ВЫШЕ сигнала оси) — порога, который
           различал бы их, не существует.

           Текущий гейт:
             amp2 ≥ 2.5 дБ  И  amp2 ≥ 0.8·depth   → тень тела,
           либо вырожденный тренд (depth ≈ 0) с amp2 ≥ 2.5 — тоже тень.
           Второй критерий (ratio) НЕ отскает честный пеленг на короткой
           дистанции: маяк depth 10 + ось 3 дБ → 3 < 0.8·5 = 4 → без флага.
           gateOf() не тронут: гейт качества фита остаётся честным, отсечение
           стрелки идёт по confidence/shadowSuspect. */
        val shadow = shadowSuspectOf(fit.amp2Db, fit.depthDb)
        val conf = if (shadow) 0.25 else when (gate) { Gate.HIGH -> 0.85; Gate.MEDIUM -> 0.55; Gate.LOW -> 0.25 }
        /* Commit 2: ЗАМОРОЖЕННЫЙ якорь MANUAL-результата. Только успешный фит —
           abort/вырожденный путь выше уже вышел с result=null, старить нечего.
           Якорь НЕ связан с collectLat/Lon: тот тянет noteWindowPosition за
           позицией (перепривязка при дрейфе > ANCHOR_SNAP_M) и для MANUAL
           непригоден. */
        /* Commit 2: якорь — из ЯВНЫХ параметров (тесты) либо из собственного
           own, сообщённого [noteOwnForScanFinish] (боевой путь: finish()
           вызывается изнутри tick(), который own не знает). */
        val anchorLat = if (!ownLat.isNaN() && !ownLon.isNaN()) ownLat else finishOwnLat
        val anchorLon = if (!ownLat.isNaN() && !ownLon.isNaN()) ownLon else finishOwnLon
        val anchorAcc = if (ownAccuracyM > 0f) ownAccuracyM else finishOwnAccuracyM
        if (!anchorLat.isNaN() && !anchorLon.isNaN()) {
            scanAnchorLat = anchorLat
            scanAnchorLon = anchorLon
            scanAnchorMs = nowMs
            scanAnchorAccuracyM = anchorAcc
        }
        result = Result(
            bearingDeg = fit.phiDeg, gate = gate, confidence = conf,
            sigmaDeg = fit.sigmaDeg(), depthDb = fit.depthDb, residualDb = fit.residualDb,
            coveredSectors = fit.coveredBins, totalSectors = binCount,
            shadowSuspect = shadow,
            rho2 = fit.rho2,
            amp2Db = fit.amp2Db,
        )
        /* rho2/imbalance публикуются в Result — журнал пишет движок
           (Scan360 намеренно без android.util.Log: чистый Kotlin, вся
           математика тестируется без устройства). */
        phase = Phase.DONE
        return result
    }

    // ── Пассивное окно («живая модель круга») ────────────────────────────────

    /**
     * Тик пассивного сбора: авто-сброс окна по возрасту
     * ([Config.collectMaxAgeMs]) и публикация фита в `result`
     * (passive=true), когда покрытие устойчиво (fitStable). Фаза
     * остаётся IDLE; окно НЕ очищается — модель живая, каждый новый
     * пакет уточняет φ.
     */
    private fun tickCollecting(nowMs: Long) {
        if (nowMs - collectStartMs >= cfg.collectMaxAgeMs) {
            saturatedCount = 0; rejectedCount = 0
            samples.forEach { it.clear() }
            result = null
            collectStartMs = nowMs
            return
        }
        val f = quickFit(cfg.sigmaR) ?: return
        // Публикация живого фита. Раньше тонкое покрытие (бинов <5 или
        // покрытие <180°) «молчало» — result не публиковался вовсе и стрелка
        // после ручного скана гасла. Теперь публикация есть ВСЕГДА, когда фит
        // разрешим: gate сам честен (gateOf даёт LOW при тонком покрытии), а
        // движок при LOW стрелку не ведёт — но подсказка/диагностика видят
        // φ и просят добрать бока/тыл. Повторная публикация только при
        // заметном изменении φ/depth (стрелка не дёргается от шума).
        val cur = result
        if (cur != null &&
            angDist(cur.bearingDeg, f.phiDeg) <= 0.5 &&
            abs(cur.depthDb - f.depthDb) <= 0.05
        ) return
        val gate = gateOf(f)
        /* Commit 1: ТОТ ЖЕ гейт по amp2/depth, что и в finish() — оба писателя
           обязаны согласованно понижать confidence, иначе пассивный результат
           обходил бы отсечение оси тела. */
        val shadow = shadowSuspectOf(f.amp2Db, f.depthDb)
        val conf = if (shadow) 0.25 else when (gate) { Gate.HIGH -> 0.85; Gate.MEDIUM -> 0.55; Gate.LOW -> 0.25 }
        result = Result(
            bearingDeg = f.phiDeg, gate = gate, confidence = conf,
            sigmaDeg = f.sigmaDeg(), depthDb = f.depthDb, residualDb = f.residualDb,
            coveredSectors = f.coveredBins, totalSectors = binCount,
            passive = true,
            shadowSuspect = shadow,
            rho2 = f.rho2,
            amp2Db = f.amp2Db,
        )
    }

    // ── Внутреннее: фит, gate, промпт ────────────────────────────────────────

    /**
     * Взвешенный МНК 3 параметра по медианам заполненных бинов:
     * m(θ) = a + A·cosθ + B·sinθ, w_i = min(Σ w_norm, weightCap).
     *
     * T2.2: [sigmaR] — эталонный разброс σ_r (дБ); вес замера
     * w_norm = (σ_r/σ_i)², где
     * σ_i = σ_r·(1 + max(0, −snr)/10)·sqrt(1 + (acc/10)²)·sqrt(1 + (ω/15)²).
     * Идеальный сэмпл (snr=null, acc=0, ω=0) → w_norm = 1.0, и Σ w_norm = n —
     * при дефолтных параметрах onPacket фит побитово совпадает со старым
     * min(n, cap): старые тесты weightCap/gate не меняются.
     * @return [Fit] либо null — система вырождена (det≈0) или бинов < 3.
     */
    private fun quickFit(sigmaR: Double = 0.0): Fit? {
        val bins = (0 until binCount).filter { samples[it].isNotEmpty() }
        if (bins.size < 3) return null
        var sw = 0.0; var sx = 0.0; var sy = 0.0
        var sxx = 0.0; var sxy = 0.0; var syy = 0.0
        var sm = 0.0; var sxm = 0.0; var sym = 0.0
        for (i in bins) {
            val m = median(samples[i].map { it.level })
            val w = minOf(binWeight(i, sigmaR), cfg.weightCap.toDouble())
            val th = Math.toRadians(i * cfg.sectorDeg + cfg.sectorDeg / 2)
            val c = cos(th); val s = sin(th)
            sw += w; sx += w * c; sy += w * s
            sxx += w * c * c; sxy += w * c * s; syy += w * s * s
            sm += w * m; sxm += w * c * m; sym += w * s * m
        }
        val M = doubleArrayOf(sw, sx, sy, sx, sxx, sxy, sy, sxy, syy)
        val rhs = doubleArrayOf(sm, sxm, sym)
        val sol = solve3(M, rhs) ?: return null
        val (a, A, B) = sol
        val depth = hypot(A, B)
        val phi = (Math.toDegrees(atan2(B, A)) + 360.0) % 360.0
        // Residual и угловое покрытие.
        var rss = 0.0
        var coverage = 0.0
        for (i in bins) {
            val m = median(samples[i].map { it.level })
            val th = Math.toRadians(i * cfg.sectorDeg + cfg.sectorDeg / 2)
            val pred = a + A * cos(th) + B * sin(th)
            val w = minOf(binWeight(i, sigmaR), cfg.weightCap.toDouble())
            rss += w * (m - pred) * (m - pred)
            coverage += cfg.sectorDeg
        }
        val resid = sqrt(rss / sw)
        /* PHYS-фикс (Commit 1): АМПЛИТУДА второй гармоники по остаткам первой —
           ЕДИНСТВЕННЫЙ дискриминатор оси тела (гейт в finish()/tickCollecting()).

           Остаток r_i = S_i − m_fit(θ_i) считается заново по тем же бинам:
             A2 = (Σ w_i·r_i·cos2θ_i) / Σw_i      [дБ]
             B2 = (Σ w_i·r_i·sin2θ_i) / Σw_i      [дБ]
             amp2 = hypot(A2, B2)                 [дБ]
           Нормировка на Σw (а не на N) — чтобы при взвешенном фите
           (sigmaR > 0, T2.2) амплитуда осталась В ДБ, а не в «дБ × средний вес».

           ## Почему ИМЕННО амплитуда, а не доля (rho2)

           Замер на сетке 8 бинов (шаг 45°) ОПРОВЕРГ долевую метрику:
             - аргумент 2θ принимает только {0, ±90°, 180°} → cos(2θ) ∈ {0,±1},
               косинусная компонента УНИЧТОЖАЕТСЯ сэмплированием;
             - чистая 2-я гармоника даёт rho2 = 1/√2 ≈ 0.707 при ЛЮБОЙ
               амплитуде (насыщения нет), ψ=22.5°/67.5° — 1.0;
             - шум при малом depth достигал rho2 = 0.761 — ВЫШЕ сигнала оси.
           То есть доля не различает «ось» и «шум» на 8-биновом журнале ВООБЩЕ:
           она инвариантна к масштабу остатка, а слабый шум держит то же
           отношение, что мощная осевая модуляция.

           Абсолютная амплитуда разделляет чисто (замер, синтетика K-тестов):
             чистый маяк depth 8        → amp2 = 0.000
             ось тела amp 6 (ψ=0…90°)   → amp2 = 6.000  (при ВСЕХ ψ — hypot
                                                        инвариантен к повороту)
             маяк depth10 + ось amp3    → amp2 = 3.000  (пеленг ещё годен)
             шум ±1 дБ, 8 сидов        → amp2 = 0.067…0.646
           Запас 4×: худший шум 0.646 ≪ порог [SHADOW_AMP2_MIN_DB]=2.5 ≤
           слабейшая истинная ось 3.0. Поэтому калибровка по тестам НЕ
           потребовалась (тесты не правились).

           rho2 ОСТАВЛЕН только как диагностика (Fit/Result/лог) — в гейте
           не участвует; epsilon-защита от 0/0 сохранена (K7). */
        var c2 = 0.0; var s2 = 0.0; var sumAbsR = 0.0
        for (i in bins) {
            val m = median(samples[i].map { it.level })
            val th = Math.toRadians(i * cfg.sectorDeg + cfg.sectorDeg / 2)
            val pred = a + A * cos(th) + B * sin(th)
            val r = m - pred
            val w = minOf(binWeight(i, sigmaR), cfg.weightCap.toDouble())
            c2 += w * r * cos(2.0 * th)
            s2 += w * r * sin(2.0 * th)
            sumAbsR += w * abs(r)
        }
        val rho2 = if (sumAbsR <= 1e-6) 0.0 else (hypot(c2, s2) / sumAbsR).coerceIn(0.0, 1.0)
        /* Амплитуда 2-й гармоники в дБ — формула промпта (2/N)·hypot(Σ r·cos2θ,
           Σ r·sin2θ) с N = ЧИСЛО БИНОВ и БЕЗ весов.

           Почему БЕЗ весов и почему НЕ на Σw: при sigmaR ≤ 0 (дефолт — путь
           юнит-тестов) binWeight() возвращает число замеров в бине, и Σw =
           N_замеров = 2·N_бинов. Нормировка на Σw занижала бы амплитуду вдвое —
           замер: ось 6 дБ читалась как 3.0 дБ и не проходила порог 2.5 (тест
           `amp2 separates axis from noise where rho2 cannot` поймал это).
           Нормировка на N_бинов даёт истинную амплитуду при любом ψ
           (hypot инвариантен к повороту) и при любом числе замеров в бине,
           потому что медиана бина уже агрегирует его замеры.

           Проверено замером: ось amp 6 дБ → amp2 = 6.00 при ψ = 0/22.5/45/67.5/90°;
           шум ±1 дБ → 0.07…0.65; маяк depth 10 + ось 3 дБ → amp2 = 3.00. */
        val nBins = bins.size.toDouble()
        // Несвешенные суммы проекций (веса в амплитуде НЕ участвуют — см. выше).
        var p2c = 0.0; var p2s = 0.0
        for (i in bins) {
            val m = median(samples[i].map { it.level })
            val th = Math.toRadians(i * cfg.sectorDeg + cfg.sectorDeg / 2)
            val pred = a + A * cos(th) + B * sin(th)
            val r = m - pred
            p2c += r * cos(2.0 * th)
            p2s += r * sin(2.0 * th)
        }
        val amp2 = if (nBins <= 1e-9) 0.0 else (2.0 / nBins) * hypot(p2c, p2s)
        // Антипод BEST φ покрыт? (тыл — главный ограничитель фазы)
        val anti = (phi + 180.0) % 360.0
        val antiCovered = bins.any {
            angDist(it * cfg.sectorDeg + cfg.sectorDeg / 2, anti) <= cfg.sectorDeg / 2 + 1.0
        }
        return Fit(
            phi, depth, resid, bins.size, coverage, antiCovered,
            aDb = a, rho2 = rho2, amp2Db = amp2,
        )
    }

    /* phaseImbalance() и osc2Correlation() УДАЛЕНЫ в Commit 1 (full-ветка).
       Причина (замер на HEAD, контракт-тесты K1–K8): их произведение
       imbalance = osc2·(1−balance) ЛОЖНО МОЛЧАЛО на оси тела под поворотом —
       ψ=45° давал shadowSuspect=false при rho2=0.707, ψ=22.5° — false при
       0.834. Корень: osc2Correlation коррелирует с cos(2θ) в абсолютной
       системе координат бинов и НЕ инвариантна к повороту оси тела, а тело
       стоит под произвольным ψ относительно севера. Единственную правду
       теперь несёт rho2 (обе компоненты cos2θ/sin2θ) — см. [quickFit]. */

    /* osc2Correlation() УДАЛена в Commit 1 (full-ветка) — см. примечание выше.
       Она меряла 2× осцилляцию по cos(2θ) в абсолютной системе бинов и была
       неинвариантна к повороту ψ оси тела: именно это давало ложное молчание
       на ψ=45°/22.5°. Её функцию теперь выполняет rho2 в [quickFit] — обе
       компоненты (cos2θ И sin2θ) с нормировкой на Σ w|r|. */


    /**
     * PHYS-фикс (Commit 1): единая функция гейта тени — ЕДИНСТВЕННЫЙ источник
     * правды для [finish] И [tickCollecting] (общая функция устраняет риск
     * расхождения двух писателей, из-за которого пассивный результат мог обходить
     * отсечение оси тела).
     *
     * Двухкритериальный:
     *  1. [SHADOW_AMP2_MIN_DB] — абсолютная амплитуда 2-й гармоники достаточна;
     *  2. [SHADOW_RATIO_TOL]·depth — она доминирует над полезным трендом.
     *
     * Вырожденный тренд (depth ≈ 0: ось тела почти без пеленга) — отдельная
     * ветка: там ratio-условие вырождено (0 ≥ 0 всегда истинно, но depth
     * бессмыслен), поэтому требуем только абсолютный порог.
     *
     * @param amp2Db амплитуда 2-й гарmonики по остаткам, дБ (см. [quickFit]).
     * @param depthDb амплитуда полезной 1-й гармоники (пеленг), дБ.
     */
    private fun shadowSuspectOf(amp2Db: Double, depthDb: Double): Boolean {
        if (amp2Db < SHADOW_AMP2_MIN_DB) return false
        return depthDb < 1e-6 || amp2Db >= SHADOW_RATIO_TOL * depthDb
    }

    private fun Fit.sigmaDeg(): Double {
        if (depthDb < 1e-6) return cfg.sectorDeg
        val s = Math.toDegrees(residualDb / (depthDb * sqrt(coveredBins.toDouble())))
        return minOf(s, cfg.sectorDeg)
    }

    /**
     * T2.2: вес бина — сумма нормированных весов его замеров (cap накладывает
     * quickFit). sigmaR ≤ 0 (не задан) — старый путь: w = n (Σ w_norm = n при
     * идеальных сэмплах, поведение побитово прежнее).
     *
     * σ_i = σ_r·(1 + max(0, −snr)/10)·sqrt(1 + (acc/10)²)·sqrt(1 + (ω/15)²);
     * w_norm = (σ_r/σ_i)² — идеальный сэмпл (snr=null, acc=0, ω=0) → 1.0.
     */
    private fun binWeight(bin: Int, sigmaR: Double): Double {
        val list = samples[bin]
        if (sigmaR <= 0.0) return list.size.toDouble()
        var sum = 0.0
        for (s in list) {
            val snrPenalty = 1.0 + maxOf(0.0, -(s.snrDb ?: 0.0)) / 10.0
            val accPenalty = sqrt(1.0 + (s.accuracyM.toDouble() / 10.0).pow(2))
            val omegaPenalty = sqrt(1.0 + (s.omegaDps / 15.0).pow(2))
            val sigmaI = sigmaR * snrPenalty * accPenalty * omegaPenalty
            sum += (sigmaR / sigmaI).pow(2)
        }
        return sum
    }

    private fun gateOf(f: Fit): Gate {
        val antipodeDb = 2.0 * f.depthDb   // peak−антипод
        val sideDb = f.depthDb             // peak−бока (±90°)
        val okDepth = f.depthDb >= cfg.minDepthDb
        val okAnti = antipodeDb >= cfg.gateAntipodeDb && f.antipodeCovered
        val okSides = sideDb >= cfg.gateAntipodeDb / 2.0 && f.coveredBins >= cfg.bootstrapMinBins
        return when {
            okDepth && okAnti && okSides -> Gate.HIGH
            okDepth && (okAnti || okSides) -> Gate.MEDIUM
            else -> Gate.LOW
        }
    }

    // P3: из БОЕВОГО (paced) RUNNING-пути buildPrompt/topupTarget удалены —
    // ведомый цикл MOVE→ALIGN→HOLD больше не выдаёт bootstrap-подсказки добора.
    // Ниже — свободный оборот (paced=false): путь юнит-тестов фита.

    /** Устойчив ли частичный фит для перехода bootstrap→добор (явный порог). */
    /**
     * @visible-for-testing живёт ради paced=false (путь юнит-тестов фита и legacy-вызовов);
     * в боевом ведомом обходе (paced=true) не вызывается.
     */
    private fun fitStable(f: Fit?): Boolean =
        f != null && f.coveredBins >= cfg.bootstrapMinBins &&
            f.coverageDeg >= cfg.bootstrapMinCoverageDeg &&
            f.depthDb >= cfg.bootstrapMinDepthDb

    /** Покрыты ли информативные сектора вокруг φ: фронт ±45°, бока ±90°±22°, тыл ±45°. */
    /**
     * @visible-for-testing: только paced=false путь; в боевом обходе не используется.
     */
    private fun isReadyAround(phiDeg: Double): Boolean {
        val groups = listOf(
            Pair(phiDeg, 45.0),                       // фронт
            Pair((phiDeg + 90.0) % 360.0, 22.0),      // бока
            Pair((phiDeg + 270.0) % 360.0, 22.0),
            Pair((phiDeg + 180.0) % 360.0, 45.0),     // тыл
        )
        return groups.all { group ->
            val center = group.first; val half = group.second
            val covered = (0 until binCount).any { bin ->
                val c = bin * cfg.sectorDeg + cfg.sectorDeg / 2
                angDist(c, center) <= half && samples[bin].size >= cfg.minSamplesPerBin
            }
            covered
        }
    }

    /** Промпт свободного оборота: bootstrap либо добор ближайшего информативного сектора. */
    /**
     * @visible-for-testing: только paced=false путь (свободный оборот + добор-подсказки).
     */
    private fun buildPrompt(fit: Fit?, note: String): Prompt {
        val filled = filledBins()
        val target = if (fitStable(fit)) topupTarget(fit!!.phiDeg) else null
        val secSamples = target?.let { t -> samples[binOf(t)].size } ?: 0
        val secTarget = target?.let {
            minOf(samples[binOf(it)].size + 1, cfg.minSamplesPerBin)
        } ?: cfg.minSamplesPerBin
        val promptNote = when {
            note.isNotEmpty() -> note
            target == null -> "СВОБОДНО СДЕЛАЙТЕ 1–2 ОБОРОТА — бины копятся по пакетам"
            secSamples < cfg.minSamplesPerBin ->
                "ЗАМИРАЙТЕ — копим $secSamples/$secTarget в секторе ${"%.0f".format(target)}°"
            else -> "СЕКТОР ДОБРАН — продолжайте оборот или доберите бока/тыл"
        }
        val diag = buildString {
            append(" бины $filled/$binCount")
            if (dupCount > 0) append(", дублей $dupCount")
            if (noHeadingCount > 0) append(", без азимута $noHeadingCount")
            if (rejectedCount > dupCount) append(", выбросов ${rejectedCount - dupCount}")
            if (saturatedCount > 0) append(", насыщение $saturatedCount")
        }
        return Prompt(target, secSamples, secTarget, filled, binCount, promptNote + diag)
    }

    /** Ближайший недобранный информативный сектор вокруг φ (стрелка свободного оборота). */
    /**
     * @visible-for-testing: только paced=false путь.
     */
    private fun topupTarget(phiDeg: Double): Double? {
        val informative = (0 until binCount).filter { bin ->
            val c = bin * cfg.sectorDeg + cfg.sectorDeg / 2
            val front = angDist(c, phiDeg) <= 45.0
            val sideA = angDist(c, (phiDeg + 90.0) % 360.0) <= 22.0
            val sideB = angDist(c, (phiDeg + 270.0) % 360.0) <= 22.0
            val back = angDist(c, (phiDeg + 180.0) % 360.0) <= 45.0
            (front || sideA || sideB || back) && samples[bin].size < cfg.minSamplesPerBin
        }
        if (informative.isEmpty()) return null
        // Ближайший к курсу пользователя (если компас молчит — первый).
        val h = headingAt(System.currentTimeMillis())
        val ref = h ?: 0.0
        return informative.minByOrNull { angDist(it * cfg.sectorDeg + cfg.sectorDeg / 2, ref) }
            ?.let { it * cfg.sectorDeg + cfg.sectorDeg / 2 }
    }

    // ── Вспомогательное ──────────────────────────────────────────────────────

    private fun binOf(h: Double): Int = (h / cfg.sectorDeg).toInt().mod(binCount)

    private fun median(v: List<Double>): Double {
        val s = v.sorted(); val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }

    /**
     * Угловая скорость курса (°/с) в момент [ts] по кольцу азимута: пара
     * сэмплов на интервале 300–600 мс вокруг ts. null — истории не хватает
     * (гейт молчит: лучше принять сэмпл, чем глохнуть без данных).
     */
    private fun omegaAt(ts: Long): Double? {
        if (ring.size < 2) return null
        val spanLo = 300L
        val spanHi = 600L
        var a: Pair<Long, Double>? = null
        var b: Pair<Long, Double>? = null
        for (s in ring) {
            if (s.first <= ts && ts - s.first in spanLo..spanHi) {
                a = s; break
            }
        }
        if (a == null) {
            // Точного попадения нет — берём пару вокруг ts с минимальным |Δt| в допуске.
            var best = spanHi
            for (i in 1 until ring.size) {
                val p = ring[i - 1]; val q = ring[i]
                val mid = (p.first + q.first) / 2
                val d = abs(ts - mid)
                if (d <= best && q.first - p.first in 50..1_500) { best = d; a = p; b = q }
            }
        } else {
            b = ring.firstOrNull { it.first > a!!.first }
        }
        val (t1, d1) = a ?: return null
        val (t2, d2) = b ?: return null
        val dtS = (t2 - t1).toDouble() / 1000.0
        if (dtS <= 0.0) return null
        var dd = d2 - d1
        if (dd > 180) dd -= 360; if (dd < -180) dd += 360
        return dd / dtS
    }

    /**
     * ω курса (°/с) СЕЙЧАС по кольцу азимута (T1.6: поле для SessionLog).
     * null — кольца не хватает (менее двух сэмплов).
     */
    fun omegaNow(): Double? = omegaAt(System.currentTimeMillis())

    /**
     * T2.2: ω курса (°/с) в момент [ts] по кольцу азимута — для качества
     * сэмпла в весах (движок передаёт |ω| в onPacket). null — кольца не хватает.
     */
    fun logOmegaAt(ts: Long): Double? = omegaAt(ts)

    private fun headingAt(ts: Long): Double? {
        if (ring.isEmpty()) return null
        val a = ring.lastOrNull { it.first <= ts } ?: ring.first()
        val b = ring.firstOrNull { it.first >= ts } ?: ring.last()
        if (a.first == b.first) return a.second
        val t = (ts - a.first).toDouble() / (b.first - a.first)
        var d = b.second - a.second
        if (d > 180) d -= 360; if (d < -180) d += 360
        return (a.second + d * t + 360) % 360
    }

    private fun angDist(a: Double, b: Double): Double {
        val d = abs(a - b) % 360; return if (d > 180) 360 - d else d
    }

    companion object {
        /**
         * Порог позиционного старения пассивного окна, м.
         *
         * 20 м — жёсткий критерий ПОЗИЦИОННОЙ ЦЕЛОСТНОСТИ: картина круга
         * (фазы бинов) снимается вокруг точки привязки; если пользователь
         * ушёл дальше, φ уже относится к другому месту — пассивный bearing
         * нельзя ни вести стрелку, ни усреднять с новыми бинами. Движок
         * сбрасывает окно при уходе и просит добрать оборот. Мягкий порог
         * (150 м) раньше маскировал этот сдвиг: бины «старой» локации
         * смешивались с «новой» — систематическая ошибка пеленга.
         */
        const val PASSIVE_DRIFT_M = 20.0

        /** T1.3: множитель порога старения от точности GNSS: max(20, acc·1.5). */
        const val ACC_DRIFT_FACTOR = 1.5

        /**
         * T1.3: если якорь пассивного окна притянут к текущему фиксу ближе
         * [ANCHOR_SNAP_M], бины СЧИТАЮТСЯ ПРИНАДЛЕЖАЩИМИ ТЕКУЩЕЙ ЛОКАЦИИ —
         * сброс не нужен. Порог заведомо выше шума стояния (accuracy·1.5 при
         * GNSS ≤ 30 м даёт ≤ 45 м), но на порядок меньше реального обхода:
         * «уход на 100+ м» по-прежнему сбрасывает окно с честным note.
         */
        const val ANCHOR_SNAP_M = 50.0

        /* ── Commit 2: старение РУЧНОГО результата скана ───────────────────
           MANUAL-результат (passive=false) держит стрелку после DONE, но
           описывает картину круга вокруг ТОЧКИ ЗАМЕРА. Ушли — φ относится к
           другому месту; полевой провал: ошибочный пик + уход на 300 м
           держал стрелку на фантомном пике вместо живого градиента. */

        /** Жёсткий минимум перемещения для устаревания MANUAL-результата, м.
         *  Ниже этого порога результаты не стареем на шуме GNSS стояния. */
        const val SCAN_STALE_MIN_M = 50.0

        /**
         * Параллаксный множитель: MANUAL-результат устаревает при уходе farther,
         * чем `factor · estM`. Физика: параллаксный сдвиг углового положения
         * цели между точкой замера и текущей ≈ displacement/estM радиан;
         * 0.15 ⇒ сдвиг ≲ 8.6° — картина круга (ширина бина 45°) не изменилась.
         * При цели 1.4 км порог 210 м: уход 60 м ведёт, 300 м — устарел.
         */
        const val SCAN_STALE_PARALLAX_FACTOR = 0.15

        /**
         * Максимальный возраст MANUAL-результата, мс (10 мин). Стоит на месте
         * дольше — бины «остывают» относительно модели хвата/калибровки, и
         * результат перестаёт считаться свежим даже без перемещения.
         */
        const val SCAN_RESULT_MAX_AGE_MS = 600_000L

        /**
         * Множитель порога старения от точности GNSS MANUAL-якоря (аналог
         * [ACC_DRIFT_FACTOR] у пассивного окна). Адаптивный член превышает
         * жёсткий [SCAN_STALE_MIN_M] только при acc > 50/1.5 ≈ 33 м (подлесок);
         * при точной GNSS работает жёсткий пол.
         */
        const val SCAN_STALE_ACC_FACTOR = 1.5

        /**
         * LEGACY (Commit 1): порог несбалансированности фаз φ vs φ+180° —
         * НЕ используется в гейте. его метрика (произведение osc2·(1−balance))
         * удалена вместе с phaseImbalance()/osc2Correlation(): она была
         * неинвариантна к повороту ψ оси тела и ложно молчала на ψ=45°/22.5°.
         *
         * Решение о тени принимает [SHADOW_RHO_TOL] по метрике rho2.
         * Константа оставлена, чтобы внешний код/логи, ссылающиеся на старое
         * имя порога, не ломались; в новых гейтах не применять.
         */
        const val SHADOW_IMBALANCE_TOL = 0.25

        /**
         * PHYS-фикс (Commit 1): АБСОЛЮТНЫЙ порог амплитуды 2-й гармоники
         * в остатках фита, дБ — первое условие гейта тени.
         *
         * ## Калибровка (замер синтетики K-тестов, тесты НЕ правились)
         *
         *   чистый маяк depth 8            amp2 = 0.000
         *   ось тела amp 6 дБ, ψ=0…90°    amp2 = 6.000
         *   маяк depth10 + ось amp3       amp2 = 3.000  (второй критерий
         *                                                    отклоняет — верно)
         *   шум ±1 дБ, 8 сидов           amp2 = 0.067…0.646
         *
         * 2.5 лежит в 4× запасе: худший шум 0.646 ≪ 2.5 ≤ 3.0 (слабейшая
         * истинная ось). Существующий тест
         * `body shadow oscillation flags shadowSuspect` (синтетика: depth 2 +
         * 6·cos2h → amp2 = 6.000, depth = 1.000) зажжён с запасом 2.4× —
         * СНИЖАТЬ константу не потребовалось.
         */
        const val SHADOW_AMP2_MIN_DB = 2.5

        /**
         * PHYS-фикс (Commit 1): второе условие гейта тени — вторая гармоника
         * должна быть БОЛЬШЕ 0.8·depth первой. Смысл: если маяк силён
         * (depth 10 дБ) и осевая модуляция на нём мала (amp2 3 дБ) — пеленг
         * ещё годен, confidence не понижаем. Двухкритериальность защищает от
         * отсечения честного пеленга на короткой дистанции.
         */
        const val SHADOW_RATIO_TOL = 0.8

        /**
         * PHYS-фикс (Commit 1, full-ветка по вердикту контракт-тестов):
         * порог ДОЛИ ВТОРОЙ ГАРМОНИКИ в остатках МНК фита первой гармоники —
         * `rho2 = hypot(C2, S2) / Σ w_i|r_i|` ∈ [0, 1].
         *
         * Физика: тело/экран модулируют уровень 2× вокруг круга (максимум у φ
         * И у φ+180°, минимум на боках) — это чистая вторая гармоника, и она не
         * имеет отношения к пеленгу. Честный distant-beacon даёт гладкий тренд
         * (первая гармоника), остаток 2× осцилляции в котором мал.
         *
         * ## Почему 0.8, а не 0.6 (калибровка по замеру, Commit 0)
         *
         * Промпт Qwen предлагал 0.6 — замер на 8 реализациях шума (depth 2 дБ +
         * ±1 дБ, 8 бинов) его ОПРОВЕРГ: rho2 ∈ [0.13, 0.76], медиана ≈0.49,
         * худший seed — 0.761 > 0.6. Ложное срабатывание на честном маяке.
         *
         * Причина: rho2 — ОТНОШЕНИЕ, инвариантное к масштабу остатка. Слабый
         * шум при малом depth держит высокое отношение, хотя абсолютная энергия
         * мала. Значит дискриминатор — не амплитуда, а СОГЛАСОВАННОСТЬ фазы по
         * бинам: у настоящей оси тела 2-я гармоника ДОМИНИРУЕТ профиль
         * (чистая 2-я → метрика насыщается выше 0.95), у шума фаза случайна
         * и знаковая сумма гасится.
         *
         * 0.8 — посередине между худшим замеренным шумом (0.761) и насыщением
         * оси (0.95+). Контракт «ось доминирует над шумом при ψ ∈ {0, 22.5,
         * 45, 67.5, 90}°» зафиксирован в тесте
         * `axis dominates noise in second-harmonic share`.
         *
         * > [!NOTE] Остаточный риск: на 8 бинах с малым depth граница 0.8 не
         * > имеет большого запаса (0.761 против 0.8). Полевой приёмке подлежит
         * > отдельно — см. приёмочный критерий «восьмёрка тела → shadowSuspect».
         */
        const val SHADOW_RHO_TOL = 0.8

        /**
         * Решить 3×3 систему M·x = rhs методом Гаусса с partial pivoting.
         * det≈0 (вырожденная — фронт-only покрытие и т.п.) → null: φ не
         * считаем, вызывающий код обязан выдать abort/bootstrap, а не
         * псевдорешение.
         */
        fun solve3(m: DoubleArray, rhs: DoubleArray): DoubleArray? {
            // Рабочая копия [M|rhs]
            val a = Array(3) { i -> DoubleArray(4) { j -> if (j < 3) m[i * 3 + j] else rhs[i] } }
            for (col in 0 until 3) {
                // Partial pivoting: максимальный по модулю Pivot в столбце col.
                var piv = col
                for (r in col + 1 until 3) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
                if (abs(a[piv][col]) < 1e-9) return null   // вырождена
                val tmp = a[col]; a[col] = a[piv]; a[piv] = tmp
                for (r in 0 until 3) {
                    if (r == col) continue
                    val f = a[r][col] / a[col][col]
                    for (j in col until 4) a[r][j] -= f * a[col][j]
                }
            }
            return DoubleArray(3) { a[it][3] / a[it][it] }
        }
    }
}