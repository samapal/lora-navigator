package com.example.loranav.core

import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlin.math.abs
import kotlin.math.max

/**
 * Машина состояний пеленга: COLD → GO_TO → GRADIENT → CLOSE → FOUND.
 *
 * Ключевые правила (из разбора Qwen/Gemini):
 *  - GPS и RSSI НЕ усредняются, а проверяются на непротиворечивость (Δ-тест);
 *  - градиент строится по метрам пройденного пути (одометрия), не по времени;
 *  - «теневой клин» от неудачного шага — бесплатная направтивная информация;
 *  - пеленг по градиенту показывается только внутри «конуса» GRADIENT_CONE_M;
 *  - при RSSI > SATURATION_dbm дистанция по сигналу не считается (насыщение SX1262).
 */
class NavigatorEngine {

    var calibration = RssiCalibration()

    val odometer = Odometer()

    /** Block C: Hot/Cold tracker для blind-режима. */
    val hotColdTracker = HotColdTracker()

    /** Explicit arrow mode selector. */
    enum class ArrowMode { HOT_COLD, SCAN_360, AUTO }
    var arrowMode: ArrowMode = ArrowMode.HOT_COLD
        private set

    /** True if GNSS is frozen and coordinates are not updating. */
    var ownFrozen: Boolean = false
        private set

    private var ownFixHistory = mutableListOf<OwnFix>()
    private var lastStreakSampleMs: Long = 0L

    /**
     * Скан «тело-экран»: СВОБОДНЫЙ оборот (opportunistic binning) + пеленг
     * из взвешенного МНК-фита косинусоиды по всему кругу (см. [Scan360]).
     * Прогоняется сервисом: engine.tick() вызывает scan.tick(); после DONE
     * стрелка ведёт на φ результата — REFINE больше нет (точность даёт
     * движение: градиент/RayFix).
     */
    private var scan = Scan360(
        Scan360.Config(
            sectorDeg = 45.0,
            minSamplesPerBin = 3,
            saturateDb = RssiCalibration.SATURATION_DBM + 2.0,
            // T1.4: боевая компенсация задержки rx: T_air(LONG_FAST)/2 ≈ 290 мс
            // + BLE-доставка 100–200 мс ≈ 550 мс. Дефолт Config = 0 (тесты).
            rxLatencyOffsetMs = RX_LATENCY_BLE_MS,
        ),
    )
    /** Transport-specific receive latency used by [Scan360] attribution. */
    var rxLatencyOffsetMs: Long
        get() = scan.cfg.rxLatencyOffsetMs
        set(value) { scan.cfg.rxLatencyOffsetMs = value }

    private val beacon = BeaconTracker()

    /** Выбранный узел-маяк (node num); остальные пакеты игнорируются. */
    var selectedNode: Long? = null

    var own: OwnFix? = null
        private set

    /**
     * Грубый фикс (cell/Wi-Fi без GNSS-фиксации, точность > MAX_OWN_ACCURACY_M):
     * в помещении телефон рисует «какие-то координаты» и прыгает на сотни метров.
     * Такой фикс показывается на карте, но НЕ идёт в одометрию, origin и градиент.
     */
    var ownCoarse: OwnFix? = null
        private set

    /** Позиция для UI: хороший фикс либо, если его нет, грубый (с пометкой в advice). */
    val ownDisplay: OwnFix? get() = own ?: ownCoarse

    /**
     * Момент последнего фикса ЛЮБОГО качества (включая грубый). Отличает
     * «фиксов не было вовсе» (подписка не работает / геолокация выключена)
     * от «фикс был и устарел». 0 — ни одного фикса за сеанс.
     */
    var lastOwnFixMs: Long = 0L
        private set

    /**
     * v5.3: Wall-clock reference used by [ownFresh] and the stale-fix advice.
     * Defaults to [System.currentTimeMillis]; unit tests override it to age a
     * fix without sleeping (see [setDebugNowMs]).
     */
    private var debugNowMs: Long? = null

    /**
     * v5.3: Override the wall clock for own-fix freshness (unit tests only).
     * Passing null restores [System.currentTimeMillis].
     */
    fun setDebugNowMs(ms: Long?) {
        debugNowMs = ms
    }

    /**
     * v5 P1: ЕДИНСТВЕННАЯ точка чтения «сейчас» для всех watchdog'ов.
     *
     * Дефект, который он чинит: [headingStale]/[headingSilent] читали
     * System.currentTimeMillis(), а кадры курса в тестах и в офлайн-реплее
     * подаются ЧАСАМИ ЛОГА (setHeading(wallClockMs = t), t ≈ 1000…100000).
     * Разница «реальный wall-clock минус 1970-е» заведомо больше
     * HEADING_SILENT_MS (3 с), поэтому headingSilent был ИСТИННЫМ ВСЕГДА —
     * и [RegimeArbiter.hotCold] (APPROACH требует !headingSilent) не вёл
     * стрелку по курсу НИКОГДА: 20 тестов (ContinuousArrowTest,
     * NavigatorEngineTest, GoToTest, HotColdGuidanceTest, BlindArbitrationTest,
     * LinkLostAndRegionTest) падали именно на этом.
     *
     * Прод-поведение байт-в-байт прежнее: debugNowMs == null →
     * System.currentTimeMillis(), ровно как было.
     */
    private fun nowMs(): Long = debugNowMs ?: System.currentTimeMillis()

    /**
     * v5.3: True if own fix is fresh (received within OWN_FIX_MAX_AGE_MS).
     * When false, own is treated as ABSENT for spatial/gradient/scan/odometer/acc-gate/bearing.
     * This prevents stale GPS from poisoning navigation when subscription dies silently.
     */
    val ownFresh: Boolean
        get() = own != null &&
            ((debugNowMs ?: System.currentTimeMillis()) - lastOwnFixMs <= OWN_FIX_MAX_AGE_MS)

    var headingDeg: Double? = null
        private set

    /**
     * true — азимут с GAME_ROTATION_VECTOR (нет магнитометра, не привязан к северу):
     * пеленг по такому компасу помечаем как недостоверный.
     */
    var headingFusionUnreliable: Boolean = false
        private set

    /**
     * Точность fusion-датчика от `SensorManager.onAccuracyChanged`
     * (SENSOR_STATUS_*: 0 = UNRELIABLE, 1 = LOW, 2 = MEDIUM, 3 = HIGH).
     * Отдельно от [headingFusionUnreliable] — это ДРУГАЯ причина недостоверности:
     * сенсор настоящий ROTATION_VECTOR, но магнитометр размагничен / не
     * откалиброван / рядом железо. Раньше onAccuracyChanged был заглушкой и
     * LOW-точность выглядела как достоверный курс — «повернул на запад,
     * стрелка на востоке». null — система точность не сообщала.
     *
     * A7: Android onAccuracyChanged — шкала 0..3 (не 10/20/30)!
     */
    var headingAccuracy: Int? = null
        private set

    /**
     * v5.2 test-only runtime override for the single arrow writer / regime
     * arbiter. When non-null, it replaces [ZONED_ARBITER] for this engine
     * instance; production code never sets it.
     */
    @VisibleForTesting
    var zonedArbiterOverride: Boolean? = null

    /** Effective regime/single-writer switch for this engine instance. */
    @VisibleForTesting
    val zonedArbiterEnabled: Boolean
        get() = zonedArbiterOverride ?: ZONED_ARBITER

    /**
     * B5/Т2: магнитометр деградировал ПО ДАННЫМ (норма поля вне ±40 % от
     * модели либо «шумит»std окна) — MagneticHealth в сервисе.
     * SENSOR_STATUS на Xiaomi/LineageOS застревает в 3 и не ловит это.
     */
    var magneticUnreliable: Boolean = false
        private set

    /**
     * B5/Т3: fusion-сенсор отдаёт закэшированный кадр (rotation-вектор
     * неподвижен, акселерометр живой) — RotationFreezeDetector в сервисе.
     */
    var matrixFrozen: Boolean = false
        private set

    /** true — axis projection too small for reliable azimuth (phone not horizontal). */
    var axisUntrusted: Boolean = false
        private set

    /**
     * G: момент последнего ИЗМЕНЕНИЯ [headingAccuracy], мс; 0 — система точность
     * не сообщала ни разу. Нужен, чтобы отличать «калибровка помогла, бейдж
     * погас» от «после калибровки точность залипла в LOW»: без этого
     * пользователь не может понять, сработала ли «восьмёрка».
     */
    var headingAccuracyChangedMs: Long = 0L
        private set

    /**
     * Момент последнего ИЗМЕНЕНИЯ азимута больше порога, мс; 0 — замеров не было
     * (оба watchdog'а молчат, чтобы не кричать «компас молчит» до первого кадра).
     */
    var headingLastChangeMs: Long = 0L
        private set

    /**
     * Момент последнего ПРИЁМА кадра азимута (wall-clock, мс); 0 — кадров не было.
     * A6: watchdog «молчит ли поток» считает ОТ ПРИЁМА, а не от изменения:
     * прежняя версия мерла оба состояния от headingLastChangeMs и кричала
     * «ПОТОК КОМПАСА ОСТАНОВИЛСЯ» при честном стоянии на месте (шум ±0.5°
     * не меняет значение > HEADING_CHANGE_DEG — и «молчание» включалось само).
     */
    var headingLastRxMs: Long = 0L
        private set

    /**
     * Азимут залип: поток идёт, но значение не меняется дольше [HEADING_STALE_MS].
     * Условия движения (speedMps) тут НЕТ намеренно: при «моргающем» GPS
     * скорость нулевая ровно тогда, когда подсказка нужнее всего, а поворот на
     * месте — основной сценарий пеленга и даёт speed = 0 всегда.
     * A6: stale НЕ показываем, когда поток и так молчит (silent приоритетнее):
     * два бейджа одновременно — шум.
     */
    val headingStale: Boolean
        get() = headingLastRxMs > 0 && !headingSilent &&
            nowMs() - headingLastChangeMs > HEADING_STALE_MS

    /**
     * Азимут вообще не поступал дольше [HEADING_SILENT_MS] мс — поток сенсора
     * остановился (listener отвязан, приложение свёрнуто). UI держит последнее
     * значение, и «курс липнет» выглядит как достоверный пеленг.
     * A6: считается от последнего ПРИЁМА кадра ([headingLastRxMs]).
     */
    val headingSilent: Boolean
        get() = headingLastRxMs > 0 &&
            nowMs() - headingLastRxMs > HEADING_SILENT_MS

    /** Курсу нельзя верить: нет магнитометра ИЛИ точность ниже порога
     *  ИЛИ деградация магнитометра по данным (B5) ИЛИ залипание fusion. */
    val compassUntrusted: Boolean
        get() = headingFusionUnreliable ||
            (headingAccuracy != null && headingAccuracy!! < SENSOR_ACCURACY_MIN) ||
            magneticUnreliable ||
            matrixFrozen ||
            axisUntrusted

    /** Трекер лучей сканов: оценка координат пересечением (RayFix). */
    val rayFix = RayFix.Tracker()

    /** Слепой поиск по уровню сигнала (без GPS маяка): азимут + фаза для UI. */
    private val blindLocator = BlindLocator()

    /**
     * Журнал пространственных замеров (T8): «когда, где, куда смотрел,
     * что слышал». Наполняется на каждом пакете маяка с GNSS-фиксом;
     * [SpatialLocator] строит по нему оценку координат цели из ходьбы.
     */
    private val spatialLog = SpatialLog()

    /**
     * H: число точек журнала ходьбы — для UI. Гейт [SpatialLocator]: ≥20 точек
     * при базе ≥50 м. По полевому тесту «стрелка прыгает» без этого счётчика
     * было не отличить от «фиксы не приходят»: и то и другое выглядит одинаково.
     */
    val spatialLogSize: Int get() = spatialLog.size

    /**
     * Оценка цели по журналу ходьбы (T8); null — гейт не пройден
     * (<20 точек или база <50 м). Кандидат слепого арбитража (T4).
     */
    private var spatialFix: SpatialLocator.Fix? = null

    /**
     * T3.3: накопитель однотап-калибровки «Я в 10 м от маяка, лицом к нему».
     * Активен только между [beginOneTapCalibration] и применением результата;
     * сырые S пакетов подаются в [offerOneTapSample] из onSample.
     */
    private val oneTap = RssiCalibrationWizard.OneTap()

    /** T3.3: идёт ли сейчас сбор пакетов для однотап-калибровки. */
    var oneTapCalibrating: Boolean = false
        private set

    /** T3.3: сколько пакетов уже принято в однотап-калибровке (UI «2/3»). */
    val oneTapCollected: Int get() = oneTap.usableSamples().size

    /**
     * true — принудительный слепой режим: азимут ведётся по сигналу/сканам,
     * GPS-координаты маяка игнорируются (кнопка «ПОИСК БЕЗ КООРДИНАТ»).
     */
    var blindMode: Boolean = false
        private set

    /** Фаза слепого поиска для UI/подсказок (null — слепой режим не активен). */
    var blindPhase: BlindLocator.Phase? = null
        private set

    /** Оценка дистанции слепым поиском, м (null — не оценивается). */
    var blindEstDistanceM: Double? = null
        private set

    /** Пояснение слепого поиска («сделайте скан», «идите змейкой» …). */
    var blindNote: String = ""
        private set

    /** Причина abort скана (насыщение/пропали пакеты) — для advice; чистится при старте. */
    var scanAbortReason: String? = null
        private set

    private val smoother = RssiSmoother()
    private val gradient = GradientTracker()

    /** Heading at last gradient sample addition; for U-turn detection. */
    private var lastGradientHeading: Double? = null

    /** Окно медианы перед EMA: одиночные всплески RSSI (насыщение, multipath) режутся. */
    private val rawWindow = ArrayDeque<Double>()

    /** Block B: быстрый уровень S (медиана последних 5 пакетов) для FSM-порогов. */
    private val rawSWindow = ArrayDeque<Double>()

    private var smoothedRssi: Double? = null

    /** Block B: медиана последних 5 пакетов (null — окна нет). */
    private fun fastSignalDb(): Double? =
        if (rawSWindow.isEmpty()) null else rawSWindow.sorted()[rawSWindow.size / 2]

    /**
     * Момент приёма позиции маяка (принятой beacon.accept), мс; 0 — не принималась.
     * G0/G7: watchdog опроса позиции в сервисе.
     */
    var lastPositionRxMs: Long = 0L
        private set

    /**
     * Пакеты маяка, пришедшие БЕЗ расшифрованной позиции (portNum == UNKNOWN):
     * маяк на другом канале/PSK. Для advice «координаты не расшифровать» (G8).
     */
    private var encryptedFromTarget = 0

    /**
     * Пакеты НЕ выбранного узла (диагностика). поле экземпляра (T1.5):
     * раньше лежало в companion object — счётчик делился между всеми
     * экземплярами движка (тесты/сервис создавали по одному, но это была
     * мина с глобальным состоянием).
     */
    private var offNodePackets = 0

    /**
     * true — стрелка в текущем тике ведётся от ГРУБОГО собственного фикса
     * (cell/Wi-Fi): для UI-пометки в advice и для NavState (G6).
     */
    private var bearingOwnCoarseUsed = false

    /**
     * Явная причина блокировки GO_TO для UI (null — GO_TO разрешён).
     * Конкретная логика — в G4 (Δ-тест) и G2 (гейты);
     * пока только Δ-серия — единственная действующая блокировка.
     */
    private fun goToBlockedReason(): String? {
        // T3.3: без изменений (Δ-серия + age>60 с). H1-фикс отклонения при
        // ЛЮБОМ age выполняется в recompute() → beacon.rejectCurrent() —
        // advice уходит в ветку «COLD: расхождение с сигналом…».
        if (deltaFailStreak < DELTA_FAIL_MAX) return null
        if ((beacon.currentFix()?.ageS ?: 0.0) <= 60.0) return null
        return "Δ-тест: координаты расходятся с сигналом $deltaFailStreak раз(а) подряд" +
            " и позиция протухла ${"%.0f".format(beacon.currentFix()?.ageS ?: 0.0)} с"
    }

    /**
     * Последний СЫРОЙ S (дБм), дошедший до градиента — БЕЗ медианы и EMA.
     * Градиент обязан строиться по немедианному, не-EMA уровню: сглаженное
     * живёт минуты (EMA по времени) и систематически сдвигает оценку
     * направления при движении (полевой провал: пространственный сдвиг
     * градиента 40–85 м). [smoothedRssi] остаётся только для UI / режимов /
     * Δ-теста / blind-CLOSE.
     */
    private var lastRawS: Double? = null

    /**
     * Сырой уровень S (дБм) последнего пакета — БЕЗ медианы и EMA.
     * Для относительной индикации и для UI рядом со сглаженным значением:
     * сглаженное живёт минуты, а пользователю нужно «данные в моменте».
     */
    var rawS: Double? = null
        private set

    /** Момент приёма [rawS], мс. */
    var rawSAtMs: Long = 0L
        private set

    // ── Задача A: потеря связи с маяком ─────────────────────────────────────

    /** Задача A: маяк молчит дольше [LINK_WARN_MS] — «маяк молчит» (жёлтый бейдж). */
    var linkWarn: Boolean = false
        private set

    /**
     * Задача A: маяк молчит дольше [LINK_LOST_MS] — связь потеряна.
     * RF-состояние очищено (smoothedRssi/rawWindow/тренд/lastSnr), живые
     * RF-источники стрелки запрещены; остаются координатные оценки
     * (GPS маяка / RayFix / SpatialLocator). Стрелка ВСЕГДА только на маяк —
     * НИКОГДА на точку последнего контакта/трек.
     */
    var linkLost: Boolean = false
        private set

    /**
     * Давность последнего ПРЯМОГО пакета маяка, мс; null — прямого пакета
     * ещё не было (watchdog молчит, чтобы не кричать «связи нет» до первого кадра).
     */
    val rssiAgeMs: Long?
        get() = if (rawSAtMs > 0) System.currentTimeMillis() - rawSAtMs else null

    /**
     * Относительное положение цели от курса: φ_модели − курс, градусы
     * (0 = спереди, 90 = справа, 180 = сзади, 270 = слева).
     *
     * Это ответ на полевой вопрос «я повернулся на 90°, а маяк показывает
     * по-прежнему сзади»: абсолютный φ из бина не меняется при повороте на
     * месте (данных новых нет), а вот ОТНОСИТЕЛЬНОЕ положение обязано
     * считаться мгновенно — оно арифметика φ − курс, без ожидания пакета.
     */
    var relativeBearingDeg: Double? = null
        private set

    /**
     * Человекочитаемый сектор: «СПЕРЕДИ»/«СПРАВА»/«СЗАДИ»/«СЛЕВА».
     * null — модели нет (бинов меньше [MIN_BINS_FOR_SECTOR]) или курса нет.
     */
    var relativeSector: String? = null
        private set

    /**
     * Причина недостоверности курса для UI; null — компас достоверен.
     * Дублирует compassNote в advice, но коротко и без инструкции.
     */
    private fun compassNoteForUi(): String? = when {
        headingFusionUnreliable -> "КОМПАС БЕЗ МАГНИТОМЕТРА"
        matrixFrozen -> "КУРС ЗАЛИП (сенсор отдаёт кэш) — помахайте телефоном"
        magneticUnreliable -> "МАГНИТОМЕТР НЕДОСТОВЕРЕН — отойдите от металла/авто, " +
            "восьмёрка 30 с"
        axisUntrusted -> "ТЕЛЕФОН НЕ ГОРИЗОНТАЛЬНО — держите экран вверх, верхним торцом вперёд"
        compassUntrusted -> "КОМПАС НЕОТКАЛИБРОВАН (точность ${headingAccuracy ?: "—"}) — " +
            "восьмёрка 30 с, отойдите от металла/авто/радио"
        headingSilent -> "ПОТОК КОМПАСА ОСТАНОВИЛСЯ"
        headingStale -> "КУРС ЗАЛИП"
        else -> null
    }

    /**
     * Пересчитать относительный сектор. Вызывается и на пакете, и на тике
     * 1 Гц — при повороте на месте пакетов нет, а φ − курс меняется.
     */
    private fun updateRelative(nowMs: Long) {
        val h = headingDeg
        val phi = scan.result?.bearingDeg
        if (h == null || phi == null || scan.result!!.coveredSectors < MIN_BINS_FOR_SECTOR) {
            relativeBearingDeg = null
            relativeSector = null
            return
        }
        val rel = ((phi - h) % 360.0 + 360.0) % 360.0
        relativeBearingDeg = rel
        relativeSector = when {
            rel < SECTOR_HALF_DEG -> "СПЕРЕДИ"
            rel < 180.0 - SECTOR_HALF_DEG -> "СПРАВА"
            rel < 180.0 + SECTOR_HALF_DEG -> "СЗАДИ"
            else -> "СЛЕВА"
        }
    }
    private var lastSnr: Double? = null
    private var lastHopCount = 0

    private var mode = NavMode.COLD
    private var bearing: Double? = null
    private var adviceText = ""
    private var deltaDb: Double? = null
    private var deltaFailStreak = 0
    private var wedgeBearing: Double? = null
    private var wedgeBearingAtMs: Long = 0L

    /** Block B: серия «CLOSE покинут» (пакеты < closeExit) — dwell против выброса. */
    private var closeExitStreak = 0

    /** Block B: серия пакетов ≥ FOUND_RSSI_DBM подряд — «blind FOUND» без GPS. */
    private var foundRssiStreak = 0

    /**
     * Section 1 (Mode Hysteresis): серия DIRECT (hops==0) пакетов ниже порога
     * CLOSE/FOUND для подтверждения понижения режима. Ретранслированные
     * (hops > 0) и burst_fade пакеты игнорируются.
     */
    private var downgradeStreak = 0

    /**
     * Section 1: момент входа в FOUND или CLOSE (мс) — для dwell-гейта.
     * Понижение разрешено только после [MODE_DOWNGRADE_DWELL_MS] в режиме.
     */
    private var foundCloseEnteredMs = 0L

    /** Block B: момент смены режима (wall-clock мс) — для лога «mode: …». */
    private var modeSinceMs = 0L

    /**
     * Section 1 (FOUND latch): последний валидный bearing перед входом в FOUND.
     * При FOUND стрелка ведёт на этот bearing (если есть), а не на null/0°.
     * Приоритет: spatialFix > scan.result > last latched.
     */
    private var lastValidFoundBearing: Double? = null

    /**
     * Section 1 (FOUND latch): момент фиксации lastValidFoundBearing.
     * Если слишком старый — не латчим (bearing устарел).
     */
    private var lastValidFoundBearingMs: Long = 0L

    /**
     * Block C: Hot/Cold-арбитраж ведёт стрелку в этом тике (blind-режим, не
     * FOUND, скан не RUNNING). Читается [recompute] для публикации стрелки
     * БЕЗ фолбэка на градиент: FLAT обязан действительно скрыть стрелку.
     */
    private var hotColdArrowActive = false

    /** Block C: Hot/Cold-состояние для NavState/UI (null — arbitration не активен). */
    private var hotColdStateForUi: String? = null

    /** Block C: Δ уровня Hot/Cold (curr−prev медиана), дБ; null — нет. */
    private var hotColdDeltaForUi: Double? = null

    /** Scan360 DONE hygiene: pre-scan bearing/source snapshot for revert on low gate. */
    private var preScanBearing: Double? = null
    private var preScanBearingSource: String? = null

    /** Immediate arrow snap after Scan360 completes (bypasses SOURCE_SWITCH_STREAK). */
    private var scanJustFinished = false

    /** Scan360 DONE summary for SessionLog (consumed and cleared by service). */
    var lastScanDoneSummary: String? = null
        private set

    private var lastDirectRxMs: Long = 0L
    private var lastDirectRssi: Double = Double.NaN
    private var lastDirectSnr: Double = Double.NaN
    var lastSampleRejectReason: String? = null
        private set

    /**
     * Burst-действие последнего сэмпла (null — нет): "los_replace" —
     * LOS recovery replaced faded sample. Сериализуется сервисом в SessionLog.
     */
    var lastSampleBurstAction: String? = null
        private set

    /** Момент последнего реального blind-bearing (для stale-arrow guard), мс. */
    private var lastRealBlindMs: Long = 0L

    /** v5.3 Section 8: rate-limit for the compass-block diagnostics log, ms. */
    private var lastCompassDiagMs: Long = 0L

    /** Fix 5: rate-limit flag for acc-gate Log.w (one per episode). */
    private var accGateLogged = false

    // Локальная система координат градиента (ENU от первого фикса)
    private var originLat: Double? = null
    private var originLon: Double? = null
    private var lastSamplePathM = Double.NaN

    /** Момент последнего замеров RSSI (мс) — для темпа вращения в Scan360. */
    private var lastSampleMs = 0L

    /** Момент добавления последнего градиент-луча в rayFix — рейт-лимит. */
    private var lastGradientRayMs = 0L

    /**
     * Уровни S, попавшие в окно градиента (диагностика/тесты): градиент
     * обязан получать СЫРОЙ S, а не медиану+EMA.
     */
    val gradientSampleLevels: List<Double> get() = gradient.sampleLevels

    // ── Диагностика пассивного окна (тесты позиционной целостности T3) ────────

    /** true — текущий [Scan360.result] является пассивным (passive=true). */
    val scanDebugPassiveResult: Boolean get() = scan.result?.passive == true

    /** v5.2 §3: заведено ли пассивное окно сбора — тесты авто-пассива. */
    val scanDebugCollecting: Boolean get() = scan.collecting

    /** Заполненные бины пассивного окна — для теста сброса. */
    val scanDebugFilledBins: Int get() = scan.filledBins()

    // ── T1.6: снимок для SessionLog ─────────────────────────────────────────

    /** Текущий режим FSM — для JSONL-логгера. */
    val logModeName: String get() = mode.name

    /** Текущий азимут стрелки — для JSONL-логгера. */
    val logBearingDeg: Double? get() = bearing

    /** Источник стрелки («nav»/«blind»/«scan-target») — для JSONL-логгера. */
    val logBearingSource: String? get() = bearingSource

    /** Фаза скана — для JSONL-логгера. */
    val logScanPhaseName: String get() = scan.phase.name

    /** Gate результата скана/окна — для JSONL-логгера (null — результата нет). */
    val logScanGateName: String? get() = scan.result?.gate?.name

    /** ω курса (°/с) по кольцу азимута скана — для JSONL-логгера. */
    val logHeadingOmegaDps: Double? get() = scan.omegaNow()

    // ── v5.2 §3: диагностика regime-слоя для JSONL-логгера ────────────────

    /** Текущий Regime — для JSONL-логгера. */
    val logRegimeName: String get() = regime.name

    /** Чем держится стрелка (NONE|LAST|COURSE|PEAK) — для JSONL-логгера. */
    val logArrowHoldName: String get() = arrowHold.name

    /** Возраст удержания, мс — для JSONL-логгера. */
    val logHoldAgeMs: Long get() = holdAgeMs

    /** Компас недостоверен — для JSONL-логгера. */
    val logCompassUntrusted: Boolean get() = compassUntrusted

    /** Ось хвата недостоверна (телефон не горизонтально) — для JSONL-логгера. */
    val logTiltUntrusted: Boolean get() = axisUntrusted

    /** Точность fusion-датчика курса (SENSOR_STATUS_*) — для JSONL-логгера. */
    val logHeadingAccuracy: Int? get() = headingAccuracy

    /** Текущий градиент достоверен — для JSONL-логгера. */
    val logGradientReliable: Boolean
        get() = gradient.estimate(calibration.sigmaR, debugNowMs ?: System.currentTimeMillis())?.reliable == true

    /** База HotCold-трекера (медиана «холодного» окна), дБм — для JSONL. */
    val logHotColdBaseM: Double? get() = hotColdTracker.prevMedianDb

    /**
     * v5.2 §3: приём строк ARROW_TRACE сервисом (событие "arrow-trace" в
     * SessionLog). Ставится [NavigatorService]; в юнит-тестах не задан.
     */
    var arrowTraceSink: ((String) -> Unit)? = null

    /** Порог старения пассивного окна (max(20, acc·1.5)) — тесты T1.3. */
    val scanDebugDriftThresholdM: Double get() = scan.driftThresholdM

    /** Точность GNSS якоря пассивного окна — тесты T1.3. */
    val scanDebugWindowAccuracyM: Float get() = scan.windowAccuracyM

    /** Позиционное старение окна от текущей own — для теста сброса. */
    fun scanDebugWindowStale(): Boolean {
        val o = own ?: return false
        return scan.windowStale(o.lat, o.lon)
    }

    /** Выставлен ли якорь пассивного окна (координаты не NaN) — тесты. */
    val scanDebugAnchorSet: Boolean
        get() = scan.collectAnchorLat.isFinite() && scan.collectAnchorLon.isFinite()

    /** Полный результат скана/окна (gate, confidence, passive) — тесты T4. */
    val scanDebugResult: Scan360.Result? get() = scan.result

    // ── Диагностика слепого арбитража (тесты T4) ───────────────────────────

    /** Оценка пересечения лучей (null — вырождена) — тесты приоритетов. */
    val raySolutionDebug: RayFix.Solution? get() = raySolution

    /** Число лучей в трекере — тесты σ-гейта. */
    val rayCountDebug: Int get() = rayFix.size()

    /** R7: серия Δ-отклонений — для JSONL-снимка картового модуля. */
    val diagDeltaFailStreak: Int get() = deltaFailStreak

    /** R7: причина последнего Δ-отклонения цели (null — не отклонялась). */
    val diagDeltaRejectReason: String? get() = beacon.lastRejectReason

    /**
     * Block C: снимок лучей RayFix для слоя карты («Лучи», по умолчанию
     * выключен): точка замера + азимут. Пусто — лучей нет.
     */
    @Suppress("unused") // читается из MainActivity.navJson (слой карты)
    val rayFixRays: List<RayFix.Ray> get() = rayFix.snapshot()

    /** Добавить луч напрямую (тесты: вырожденный/полный rayFix). */
    fun addDebugRay(ray: RayFix.Ray) {
        rayFix.add(ray)
        val oLat = originLat ?: return
        val oLon = originLon ?: return
        raySolution = rayFix.estimate(oLat, oLon)
    }

    /** Установить теневой клин (тест wedge-защиты). */
    fun setDebugWedge(bearingDeg: Double) {
        wedgeBearing = bearingDeg
        wedgeBearingAtMs = System.currentTimeMillis()
    }

    /** Запустить прогон скана (тест RUNNING-немедленности T5). */
    fun startDebugScan(nowMs: Long) = startScan360(nowMs)

    /** Prompt текущего прогона — тесты «стоп-и-смотри». */
    val scanPromptDebug: Scan360.Prompt? get() = scanPrompt

    /** Пространственная оценка цели (T8) — тесты/диагностика. */
    val spatialFixDebug: SpatialLocator.Fix? get() = spatialFix

    /** Записать точку журнала и пересчитать оценку (тест T8). */
    fun addSpatialSampleDebug(tMs: Long, lat: Double, lon: Double, sDb: Double) {
        spatialLog.add(SpatialLog.Entry(tMs, lat, lon, headingDeg, sDb))
        spatialFix = SpatialLocator.estimate(spatialLog.snapshot(), n = calibration.n)
    }

    // ── T3.3: однотап-калибровка «Я в 10 м от маяка, лицом к нему» ──────────

    /**
     * Начать сбор пакетов для однотап-калибровки (кнопка в UI).
     *
     * Пользователь должен стоять в ~10 м от маяка и быть к нему развёрнут
     * пеленгатором (хват единый — горизонтально, верхним торцом вперёд,
     * антенна вертикально). Дальше
     * [RssiCalibrationWizard.ONE_TAP_MIN_PACKETS] пакетов копятся сами и
     * калибровка применяется автоматически (см. [offerOneTapSample]).
     *
     * @return текст для UI («СТОЙТЕ В 10 М … сбор 3 пакетов…»).  
     */
    fun beginOneTapCalibration(): String {
        oneTap.reset()
        oneTapCalibrating = true
        return "СТОЙТЕ В 10 М ОТ МАЯКА, ЛИЦОМ К НЕМУ — сбор " +
            "${RssiCalibrationWizard.ONE_TAP_MIN_PACKETS} пакетов…"
    }

    /** Отменить сбор однотап-калибровки (кнопка «отмена» / повтор). */
    fun cancelOneTapCalibration() {
        oneTap.reset()
        oneTapCalibrating = false
    }

    /**
     * Подать сырой S пакета в накопитель однотапа (вызывается из [onSample]).
     * При наборе [RssiCalibrationWizard.ONE_TAP_MIN_PACKETS] неприемлемых по
     * насыщению замеров калибровка применяется автоматически:
     * `rssi1m = S_med + 10·n·log10(10 м)`, источник —
     * [RssiCalibration.Source.ONE_TAP].
     *
     * @return текст результата; null — сбор ещё идёт или не начат.
     */
    fun offerOneTapSample(sDb: Double): String? {
        if (!oneTapCalibrating) return null
        oneTap.offer(sDb)
        if (!oneTap.ready) return null
        /* Наклон берём из уже известной пространственной оценки, если она
           есть: SpatialLocator v2 (T3.2) подгоняет n из данных, и это лучше
           любого априора. Иначе — текущий n калибровки. */
        val n = spatialFix?.n ?: calibration.n
        val res = oneTap.result(n) ?: return null
        calibration.rssi1m = res.rssi1m
        calibration.isCalibrated = true
        /* Источник ONE_TAP: Δ-тест по такой модели GO_TO НЕ блокирует —
           наклон не измерен (см. KDoc RssiCalibration.calibrationSource). */
        calibration.calibrationSource = RssiCalibration.Source.ONE_TAP
        oneTapCalibrating = false
        Log.w(TAG, "one-tap: S=${"%.1f".format(res.medianS)} дБм на 10 м → rssi1m=${"%.1f".format(res.rssi1m)} дБм (n=${"%.1f".format(res.n)})")
        return "ОДНОТАП: S=${"%.1f".format(res.medianS)} дБм на 10 м → " +
            "rssi1m=${"%.1f".format(res.rssi1m)} дБм (n=${"%.1f".format(res.n)}, " +
            "пакетов=${res.usedPackets}) — сохранено"
    }

    // ── T3.3.4: watchdog крепления пеленгатора ────────────────────────

    /**
     * T3.3.4: «скачок уровня БЕЗ движения» — признак того, что пеленгатор
     * перестал стоять там, где стоял (крючок расстегнулся, антенна легла на
     * тело, рука закрыла штырь). При едином хвате (пеленгатор держат
     * горизонтально, верхним торцом вперёд, положение крепления не меняется
     * весь сеанс) такое изменение уровня
     * физически невозможно объяснить ни расстоянием, ни курсом:
     *  - позиция не сменилась (< [MOUNT_STILL_M] м);
     *  - курс не сменился (< [MOUNT_STILL_HEADING_DEG]°);
     *  - а медиана уровня скакнула > [MOUNT_JUMP_DB].
     * Остальные объяснения (мультипат, смена поляризации) реже и короче по
     * времени, поэтому требуется подтверждение [MOUNT_JUMP_STREAK] замеров
     * подряд — одиночный всплеск флага не поднимает.
     *
     * Диагностика, не блокировка: движение по-прежнему разрешено, но advice
     * просит проверить крепление — иначе пользователь будет «искать» цель,
     * которой рядом нет, по уровню, больше не связанному с расстоянием.
     */
    private fun updateMountWatchdog(sDb: Double, nowMs: Long) {
        // Собственное медианное окно watchdog (НЕ переиспользуем rawWindow шкалы:
        // оно чистится в blind-режиме и в нём лежит уже отфильтрованный уровень).
        mountWindow.addLast(sDb)
        while (mountWindow.size > MOUNT_WINDOW) mountWindow.removeFirst()
        val median = mountWindow.sorted()[mountWindow.size / 2]

        val prevPos = mountRefPos
        val prevHeading = mountRefHeading
        val prevMedian = mountRefMedianMs
        if (prevPos == null || prevHeading == null || prevMedian == null) {
            /* Якорь ставим на СПОКОЙНУЮ картину, а не на первый замер сеанса:
               первый замер мог приходиться ровно на расшатанный пеленгатор, и
               тогда «скачок» сравнивался бы сам с собой и никогда не копился.
               Пока окно не заполнено и медиана ещё плавает — ждём; когда два
               подряд замера дают разницу ≤ MOUNT_JUMP_DB, картина успокоилась
               и с неё имеет смысл мерить будущие скачки. */
            val o0 = own
            val h0 = headingDeg
            if (o0 != null && h0 != null && mountWindow.size >= MOUNT_WINDOW &&
                abs(median - prevMedianInWindow()) <= MOUNT_JUMP_DB
            ) {
                mountRefPos = o0.lat to o0.lon
                mountRefHeading = h0
                mountRefMedianMs = median
                mountRefMs = nowMs
            }
            mountJumpStreak = 0
            mountNote = null
            return
        }

        /* Позиция и курс — якоря сравнения. Без GNSS-фикса или без курса
           «скачок» неотличим от ходьбы/разворота — гейт молчит. */
        val o = own ?: return
        val hd = headingDeg ?: return
        val movedM = Geo.distance(prevPos.first, prevPos.second, o.lat, o.lon)
        val turnedDeg = Geo.angularDistance(prevHeading, hd)

        if (movedM < MOUNT_STILL_M && turnedDeg < MOUNT_STILL_HEADING_DEG &&
            abs(median - prevMedian) > MOUNT_JUMP_DB
        ) {
            /* СКАЧОК на месте. Якорь позиции/курса НЕ обновляем: сравнение
               обязано оставаться к тому же «спокойному» состоянию, иначе
               второй подряд скачок никогда не накопит streak (каждый замер
               сравнивался бы с уже «скакнувшим» уровнем и выглядел бы нормой).
               Обновление якоря происходит ТОЛЬКО в ветке нормального
               поведения — то есть после того, как картина стабилизировалась. */
            mountJumpStreak++
            if (mountJumpStreak >= MOUNT_JUMP_STREAK) {
                mountSuspect = true
                mountNote =
                    "УРОВЕНЬ СКАКНУЛ НА ${"%.0f".format(abs(median - prevMedian))} дБ БЕЗ СМЕЩЕНИЯ " +
                        "(${"%.1f".format(movedM)} м, курс ${"%.0f".format(turnedDeg)}°) — " +
                        "ПРОВЕРЬТЕ КРЕПЛЕНИЕ ПЕЛЕНГАТОРА: держать ГОРИЗОНТАЛЬНО весь сеанс, " +
                        "верхним торцом вперёд, антенна вертикально"
                Log.w(TAG, "mount-watchdog: jump=${"%.1f".format(median - prevMedian)} dB, " +
                    "shift=${"%.1f".format(movedM)} m, turn=${"%.0f".format(turnedDeg)} deg, streak=$mountJumpStreak")
            }
        } else {
            // Нормальное поведение: якорь переносим на текущее состояние и
            // гасим подозрение — картина стабилизировалась.
            mountJumpStreak = 0
            mountSuspect = false
            mountNote = null
            mountRefPos = o.lat to o.lon
            mountRefHeading = hd
            mountRefMedianMs = median
        }
        mountRefMs = nowMs
    }

    /**
     * Медиана окна watchdog БЕЗ нового замера — для гейта «картина успокоилась»
     * при установке якоря: сравниваем текущее окно с его же составом без
     * последнего элемента (иначе сравнение было бы «медиана против себя»).
     */
    private fun prevMedianInWindow(): Double {
        if (mountWindow.size < 2) return mountWindow.sorted()[mountWindow.size / 2]
        val without = mountWindow.toList().dropLast(1)
        val sorted = without.sorted()
        return sorted[sorted.size / 2]
    }

    /** T3.3.4: подозрительное расшатывание крепления (устойчивый скачок уровня). */
    var mountSuspect: Boolean = false
        private set

    /** T3.3.4: подсказка «проверьте крепление»; null — подозрений нет. */
    var mountNote: String? = null
        private set

    /** T3.3.4: медианное окно watchdog (сырые S). */
    private val mountWindow = ArrayDeque<Double>()

    /** T3.3.4: якорь позиции сравнения (lat, lon). */
    private var mountRefPos: Pair<Double, Double>? = null

    /** T3.3.4: якорь курса сравнения, градусы. */
    private var mountRefHeading: Double? = null

    /** T3.3.4: якорь медианы уровня, дБм. */
    private var mountRefMedianMs: Double? = null

    /** T3.3.4: момент последнего обновления якоря, мс. */
    private var mountRefMs: Long = 0L

    /** T3.3.4: замеров подряд со скачком уровня (устойчивость). */
    private var mountJumpStreak = 0

    /**
     * Азимут телефона, градусы (0 = север).
     *
     * @param deg          истинный азимут оси корпуса
     * @param fusionIsGame true — сенсор GAME_ROTATION_VECTOR (нет магнитометра,
     *   курс не привязан к северу вообще)
     * @param accuracy     SENSOR_STATUS_* от onAccuracyChanged; null — не сообщалась
     * @param wallClockMs  wall-clock время (System.currentTimeMillis), мс.
     *   Таблица часов проекта: все watchdog'и курса ЖИВУТ НА WALL-CLOCK;
     *   монотонное event.timestamp сюда передавать ЗАПРЕЩЕНО. Параметр
     *   вынесен для тестируемости (эмуляция «сейчас» в юнит-тестах).
     */
    fun setHeading(
        deg: Double,
        fusionIsGame: Boolean = false,
        accuracy: Int? = null,
        wallClockMs: Long = System.currentTimeMillis(),
        magneticUnreliable: Boolean = false,
        matrixFrozen: Boolean = false,
        axisUntrusted: Boolean = false,
    ) {
        val now = wallClockMs
        val prev = headingDeg
        headingDeg = deg
        headingFusionUnreliable = fusionIsGame
        this.magneticUnreliable = magneticUnreliable
        this.matrixFrozen = matrixFrozen
        this.axisUntrusted = axisUntrusted
        accuracy?.let {
        // G: фиксируем момент смены точности — для «не залипает ли LOW после
        // калибровки». Кадры setHeading идут 15 Гц; logcat шуметь не должен,
        // поэтому смену пишем только при реальном изменении значения.
        if (headingAccuracy != it) {
            headingAccuracyChangedMs = wallClockMs
            Log.w(TAG, "compass: точность SENSOR_STATUS $headingAccuracy → $it")
        }
        headingAccuracy = it
    }
        // A6: приём кадра фиксируется КАЖДЫЙ вызов — silent считает от него.
        headingLastRxMs = now
        // Watchdog курса: считаем «изменился» только сдвиг больше порога — иначе
        // шум ±0.5° держал бы залипший курс «свежим» навсегда.
        if (prev == null || abs(normalizeDeg(deg - prev)) > HEADING_CHANGE_DEG) {
            headingLastChangeMs = now
            headingChangeStreak++
        } else {
            headingChangeStreak = 0
        }
        // Диагностика шага 0: тип сенсора + точность + наклон + сырой азимут.
        // Log.w — на MIUI/LineageOS debug-логи режутся политикой прошивки.
        if (now - lastHeadingLogMs >= HEADING_LOG_INTERVAL_MS) {
            lastHeadingLogMs = now
            Log.w(
                TAG,
                "heading: deg=${"%.1f".format(deg)} game=$fusionIsGame acc=${accuracy ?: "n/a"} " +
                    "streak=$headingChangeStreak stale=$headingStale silent=$headingSilent",
            )
        }
    }

    /** Сколько подряд замеров азимута пришли БЕЗ изменения (для диагностики). */
    var headingChangeStreak: Int = 0
        private set

    /** Момент последней строки лога курса — рейт-лимит диагностики. */
    private var lastHeadingLogMs = 0L

    private fun normalizeDeg(deg: Double): Double = (deg % 360.0 + 360.0) % 360.0

    /** Азимут в кольцо скана (интерполяция heading в момент приёма пакета). */
    fun scanOnHeading(tsMs: Long, deg: Double) = scan.onHeading(tsMs, deg)

    /** Идёт ли сейчас прогон скана (для ускоренного пинга в сервисе). */
    val scanRunning: Boolean get() = scan.phase == Scan360.Phase.RUNNING

    /** Block C: курс own-фикса (bearing), null — нет или низкая скорость. */
    var ownCourseDeg: Double? = null
        private set

    /** Block C: предыдущий фикс для вычисления курса при отсутствии bearing. */
    private var prevCourseFix: OwnFix? = null

    fun onOwnFix(f: OwnFix) {
        /* v5 P1: часы свежести own ОБЯЗАНЫ совпадать с часами [ownFresh].
           [ownFresh] меряет возраст от (debugNowMs ?: System.currentTimeMillis()),
           а якорь ставился от реального wall-clock: в офлайн-реплее
           (SessionReplay.simulate → debugTick(nowMs = t лога)) получалось
           «lastOwnFixMs из 2026 года, debugNowMs из лога» → ownFresh == false
           всегда, own-фикс считался ОТСУТСТВУЮЩИМ для всей геометрии, и
           ZONE_GUIDE был недостижим в сим-колонках. В проде debugNowMs == null,
           поэтому поведение байт-в-байт прежнее. */
        lastOwnFixMs = debugNowMs ?: System.currentTimeMillis()
        // Фикс без GNSS-фиксации (точность > 150 м — cell/Wi-Fi в помещении):
        // координаты «плывут» на сотни метров, в навигацию не берём — только на карту.
        if (f.accuracyM > MAX_OWN_ACCURACY_M) {
            ownCoarse = f
            return
        }
        ownCoarse = null
        // Fix 5: reset acc-gate rate-limit when accuracy recovers.
        if (f.accuracyM <= 35.0f) accGateLogged = false

        // GNSS frozen detection logic
        ownFixHistory.add(f)
        if (ownFixHistory.size > 10) ownFixHistory.removeAt(0) // keep only last 10

        if (ownFixHistory.size >= 3) {
            val oldest = ownFixHistory.first()
            val newest = ownFixHistory.last()
            val spanMs = newest.tsMs - oldest.tsMs
            if (spanMs > 20_000L) {
                var maxDist = 0.0
                for (i in ownFixHistory.indices) {
                    for (j in i + 1 until ownFixHistory.size) {
                        val d = Geo.distance(
                            ownFixHistory[i].lat, ownFixHistory[i].lon,
                            ownFixHistory[j].lat, ownFixHistory[j].lon
                        )
                        if (d > maxDist) maxDist = d
                    }
                }
                if (maxDist < 3.0) {
                    ownFrozen = true
                } else {
                    ownFrozen = false
                    ownFixHistory.clear() // reset history if moved
                }
            }
        }
        // Reset ownFrozen if a new fix moves > 5.0 m away
        if (own != null) {
            val d = Geo.distance(own!!.lat, own!!.lon, f.lat, f.lon)
            if (d > 5.0) {
                ownFrozen = false
                ownFixHistory.clear()
            }
        }
        /* T1.3 (порядок важен): сначала сброс пассивного окна по ушедшему фиксу
           (механика T3, честный note), ПОТОМ якорь тянется за новым фиксом.
           noteWindowPosition перетягивает якорь только дальше ANCHOR_SNAP_M,
           так что дрейф в пределах snap-порога остаётся измеримым. */
        if (scan.collecting) {
            val prev = own
            if (mode != NavMode.FOUND && prev != null &&
                scan.result?.passive == true && scan.windowStale(f.lat, f.lon)
            ) {
                val driftM = Geo.distance(scan.collectAnchorLat, scan.collectAnchorLon, f.lat, f.lon)
                if (driftM > 150.0 || f.accuracyM > 35.0f) {
                    scan.startCollecting(nowMs = f.tsMs, keepResult = false, lat = f.lat, lon = f.lon)
                    blindNote = "модель круга сброшена: ушли >${"%.0f".format(scan.driftThresholdM)} м — доберите оборотом"
                    Log.w(TAG, "passive-reset(fix): drift=${"%.0f".format(driftM)} м — full clear")
                } else {
                    val kept = scan.reAnchorWindow(f.tsMs, f.lat, f.lon)
                    blindNote = "модель круга переякорена: сохранено $kept замеров"
                    Log.w(TAG, "passive-reanchor(fix): drift=${"%.0f".format(driftM)} м, kept=$kept")
                }
            }
            scan.noteWindowPosition(f.lat, f.lon, f.accuracyM)
        }
        own = f
        /* Commit 2: собственный фикс — кандидат в якорь СЛЕДУЮЩЕГО finish()
           ручного скана. В отличие от [noteWindowPosition] (пассивный якорь
           тянется за позицией), это значение будет ЗАМОРОЖЕНО в finish() и
           больше не изменится до следующего скана. */
        if (scan.phase == Scan360.Phase.RUNNING) {
            scan.noteOwnForScanFinish(f.lat, f.lon, f.accuracyM)
        }
        if (originLat == null) {
            originLat = f.lat
            originLon = f.lon
        }
        /* v5 P2 (§5 item 3): ПЛОХОЙ фикс не добавляется в одометр.
           acc > HC_MAX_ACC_M (35 м) — геометрия шага это шум, и шумный шаг
           раздувает pathM, из-за чего DIST-окна HotColdTracker'а уезжают и
           голодают (ровно дефект поля session-20261227-123436).
           Пропуск ИМЕННО добавки, а не сброс: totalM, окна и bestCell
           сохраняются — иначе каждый плохой фикс обнулял бы накопленный путь
           и HOT_COLD начинал бы сбор базы заново.
           Odometer.add сам отбрасывает шумный шаг по noiseFloor, но он не
           знает про HC_MAX_ACC_M и при speedMps ≥ MIN_SPEED_MPS всё равно
           принимает большой шаг — поэтому гейт стоит здесь. */
        val badFix = f.accuracyM > HotColdTracker.HC_MAX_ACC_M.toFloat()
        if (!badFix) {
            odometer.add(f.lat, f.lon, f.accuracyM, f.speedMps, f.tsMs)
        } else {
            Log.w(
                TAG,
                "odometer: фикс пропущен (acc=${"%.0f".format(f.accuracyM)} м > " +
                    "${"%.0f".format(HotColdTracker.HC_MAX_ACC_M)} м) — путь не растёт, " +
                    "окна/bestCell сохранены",
            )
        }

        // Block C: курс own-фикса.
        ownCourseDeg = f.courseDeg?.toDouble()
        if (ownCourseDeg == null) {
            val p = prevCourseFix
            if (p != null && p.accuracyM <= 20f && f.accuracyM <= 20f) {
                val d = Geo.distance(p.lat, p.lon, f.lat, f.lon)
                if (d >= 5.0) ownCourseDeg = Geo.bearing(p.lat, p.lon, f.lat, f.lon)
            }
        }
        if (f.accuracyM <= 20f) prevCourseFix = f
    }

    /** Сброс при смене выбранного узла. */
    fun resetForNode() {
        smoother.reset()
        gradient.reset()
        lastGradientHeading = null
        beacon.reset()
        scan.cancel()
        scanPrompt = null
        rayFix.clear()
        raySolution = null
        spatialLog.clear()
        spatialFix = null
        lastSpatialFixMs = 0L
        smoothedRssi = null
        rawWindow.clear()
        rawSWindow.clear()
        closeExitStreak = 0
        foundRssiStreak = 0
        modeSinceMs = 0L
        lastRawS = null
        lastSnr = null
        ownFrozen = false
        ownFixHistory.clear()
        lastStreakSampleMs = 0L
        // Задача A: состояние линка сбрасывается сменой маяка.
        rawS = null
        rawSAtMs = 0L
        linkWarn = false
        linkLost = false
        // Задача B: регион и «куда идти» — тоже сменой маяка.
        navRegion = null
        walkBearingDeg = null
        walkDistM = null
        mode = NavMode.COLD
        bearing = null
        deltaDb = null
        deltaFailStreak = 0
        wedgeBearing = null
        wedgeBearingAtMs = 0L
        ownCourseDeg = null
        prevCourseFix = null
        /* T3.3: другой маяк — другая картина пеленгов, накопленное расхождение
           к нему отношения не имеет. Однотап-сбор тоже сбрасываем: калибровка
           «в 10 м от МАЯКА» после смены узла измеряла старый маяк. */
        bearingSpreadDeg = 0.0
        divergenceStreak = 0
        bearingDivergent = false
        bearingDivergenceNote = null
        oneTap.reset()
        oneTapCalibrating = false
        // T3.3.4: якоря watchdog крепления — другой маяк, другой сеанс хвата.
        mountWindow.clear()
        mountRefPos = null
        mountRefHeading = null
        mountRefMedianMs = null
        mountRefMs = 0L
        mountJumpStreak = 0
        mountSuspect = false
        mountNote = null
        lastSamplePathM = Double.NaN
        lastSampleMs = 0L
        rssiHistory.clear()
        blindPhase = null
        blindEstDistanceM = null
        blindNote = ""
        scanAbortReason = null
        lastRealBlindMs = 0L
        lastSampleBurstAction = null
        lastDirectRxMs = 0L
        lastDirectRssi = Double.NaN
        lastDirectSnr = Double.NaN
        lastSampleRejectReason = null
        // Block C: hot/cold — другой маяк, другой профиль уровня.
        hotColdTracker.reset()
        hotColdArrowActive = false
        hotColdStateForUi = null
        // v5.1 (§3.6): анти-флик — другой маяк, направление начинается заново.
        hotColdFlipGate.reset()
        scanJustFinished = false
        hotColdDeltaForUi = null
        /* v5 P0: regime-слой — другой маяк, другой сеанс пеленга.
           Сбрасываем ВСЁ, включая PROXIMITY-латч: [invalidateArrowHold]
           латч намеренно не трогает, но смена маяка — единственное правило,
           которое обязано его убить (азимут старого маяка к новому не имеет
           отношения). */
        regime = Regime.BOOTSTRAP
        regimeSinceMs = 0L
        regimeProxEnterStreak = 0
        regimeProxExitStreak = 0
        regimeNearRssiStreak = 0
        regimeRecedeStreak = 0
        regimeJustChanged = false
        regimeSnapped = null
        /* Счётчики snap — диагностика сеанса, но смена маяка обнуляет и их:
           иначе счётчик нового сеанса включал бы пропуски старого и «snap ≤ 1
           тик» стало бы невозможно проверить по живому движку. */
        regimeSnapCount = 0
        regimeSnapArmedCount = 0
        lastValidArrowBearing = null
        lastValidArrowMs = 0L
        arrowHold = ArrowHold.NONE
        // G8: счётчик пакетов маяка без decoded сбрасывается сменой маяка.
        encryptedFromTarget = 0
        // Смена маяка = другая картина круга: пассивное окно чистое.
        if (!blindMode) {
            scan.stopCollecting()
        } else if (scan.collecting) {
            /* T1.3: blind-режим сохраняем — окно НЕ глушим, а переякориваем
               на текущую позицию с очисткой бинов (другой маяк — другая
               картина круга; бины старого маяка в новый не переходят). */
            val o = own
            scan.startCollecting(
                lat = o?.lat ?: Double.NaN,
                lon = o?.lon ?: Double.NaN,
                accuracyM = o?.accuracyM ?: 0f,
            )
        }
    }

    /**
     * Включить/выключить слепой режим («ПОИСК БЕЗ КООРДИНАТ»). В klючённом
     * азимут ведётся по сигналу/сканам даже при наличии GPS-координат маяка.
     */
    fun setBlindMode(on: Boolean) {
        blindMode = on
        if (on) {
            // Пассивный сбор «живой модели круга»: бины копятся с каждого
            // пакета маяка (с привязкой к GNSS-фиксу телефона) без СКАН 360.
            // Координаты окна — точка привязки для позиционного старения.
            val o = own
            scan.startCollecting(
                lat = o?.lat ?: Double.NaN,
                lon = o?.lon ?: Double.NaN,
                accuracyM = o?.accuracyM ?: 0f,
            )
        } else {
            scan.stopCollecting()
            blindPhase = null
            blindEstDistanceM = null
            blindNote = ""
        }
    }

    /** Set the explicit arrow mode (HOT_COLD, SCAN_360, AUTO). */
    fun setArrowMode(mode: ArrowMode) {
        /* v5.4 FIX 2.1: выход из SCAN_360 — оператор сменил режим стрелки,
           а скан ещё RUNNING. Abort БЕЗ фантомного DONE-пеленга
           (stopScan360/finish здесь запрещены); ручной результат не трогаем. */
        if (mode != ArrowMode.SCAN_360 && scan.phase == Scan360.Phase.RUNNING) {
            scan.abort("ОТМЕНА ОПЕРАТОРОМ")
            scanPrompt = null
        }
        arrowMode = mode
        // Reset hot/cold tracker on mode change
        hotColdTracker.reset()
        hotColdArrowActive = false
        hotColdStateForUi = null
        hotColdDeltaForUi = null
        // v5.1 (§3.6): анти-флик — другой режим, направление начинается заново.
        hotColdFlipGate.reset()
    }

    /** Последний завершённый скан добавлен в трекер лучей; пересчитываем оценку. */
    private fun onScanFinished() {
        val r = scan.result ?: return
        val o = own ?: return
        rayFix.add(
            RayFix.Ray(
                lat = o.lat,
                lon = o.lon,
                bearingDeg = r.bearingDeg,
                confidence = r.confidence,
                timeSec = System.currentTimeMillis() / 1000L,
            ),
        )
        originLat?.let { oLat -> originLon?.let { oLon -> raySolution = rayFix.estimate(oLat, oLon) } }
    }

    /**
     * Сводка DONE для SessionLog: gate, φ, контраст max-vs-антипод (2·depth)
     * и таблица бина (центр → медиана S → число замеров). Читается сервисом
     * один раз (сбрасывается в [consumeScanDoneSummary]).
     */
    private fun buildScanDoneSummary(r: Scan360.Result): String = buildString {
        append("scan-done;gate=").append(r.gate)
        append(";phi=").append("%.0f".format(r.bearingDeg))
        append(";contrastDb=").append("%.1f".format(2.0 * r.depthDb))
        append(";conf=").append("%.2f".format(r.confidence))
        /* v5.5 (ФИКС 3): честный исход скана — «стрелка ведёт» засчитывается
           ТОЛЬКО если φ прошёл тот же гейт, что и ветка явного SCAN_360 DONE
           в [updateBlind]. Иначе утверждение «стрелка ведёт» было бы неправдой. */
        if (r.coveredSectors < PASSIVE_MIN_BINS) {
            append(";outcome=бинов_мало;note=")
            append("СКАН 360°: бинов ").append(r.coveredSectors).append('/').append(r.totalSectors)
            append(" <").append(PASSIVE_MIN_BINS).append(" — доберите секторы")
        } else if (r.shadowSuspect) {
            append(";outcome=отклонён_ось_тела;note=")
            append("СКАН 360°: пик ").append("%.0f".format(r.bearingDeg))
            append("°, но ось тела ±180° — СТРЕЛКА НЕ ИЗМЕНЕНА, повторите со сдвигом 20–30 м")
        } else if (r.confidence <= BlindLocator.SCAN_MIN_CONFIDENCE) {
            append(";outcome=отклонён_низкая_уверенность;note=")
            append("СКАН 360°: пик ").append("%.0f".format(r.bearingDeg))
            append("°, но низкая уверенность ").append("%.2f".format(r.confidence))
            append(" — СТРЕЛКА НЕ ИЗМЕНЕНА, повторите со сдвигом 20–30 м")
        } else {
            val estM = smoothedRssi?.let {
                if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
            }
            if (scanManualResultStale(estM)) {
                append(";outcome=отклонён_ушли_от_точки;note=")
                append("СКАН 360°: пик ").append("%.0f".format(r.bearingDeg))
                append("°, но ушли от точки — СТРЕЛКА НЕ ИЗМЕНЕНА, повторите со сдвигом 20–30 м")
            } else {
                append(";outcome=учтён_стрелка_ведёт")
            }
        }
        val bins = scan.binCount
        val sector = 360.0 / bins
        for (b in 0 until bins) {
            val cnt = scan.sampleCountOf(b)
            if (cnt <= 0) continue
            val center = (b * sector + sector / 2.0).toInt()
            append(";bin").append(center)
            scan.binMedianS(b)?.let { append("=S%").append("%.1f".format(it)) }
            append(":n").append(cnt)
        }
    }

    /** Забрать и ОДИН РАЗ обнулить сводку DONE (сервис пишет её в SessionLog). */
    fun consumeScanDoneSummary(): String? = lastScanDoneSummary.also { lastScanDoneSummary = null }

    /**
     * v5.1 (§3.2): сводка «пустого центра» для SessionLog: own стоит у центра
     * устаревшего spatialFix, уровень цели слаб, старая половина журнала
     * обрезана и рейт-лимит пересчёта сброшен. Читается сервисом один раз
     * (сбрасывается в [consumeZoneReexpandSummary]), по образцу scan-done.
     */
    private var lastZoneReexpandSummary: String? = null

    /**
     * v5.1: забрать и ОДИН РАЗ обнулить сводку «zone-reexpand» — сервис
     * пишет её в SessionLog тиком 1 Гц (по образцу consumeScanDoneSummary).
     */
    fun consumeZoneReexpandSummary(): String? = lastZoneReexpandSummary.also { lastZoneReexpandSummary = null }

    /** Оценка координат цели по пересечению лучей (null — вырожденные лучи). */
    private var raySolution: RayFix.Solution? = null

    fun onSample(s: MeshSample, nowMs: Long = System.currentTimeMillis()) {
        /* Диагностика сканера видна в logcat ВСЕГДА (Log.w): на MIUI/LineageOS
           debug-логи приложения режутся политикой прошивки, и Log.d не попадал
           в буфер — диагностика была невидима. */
        if (s.nodeNum.toLong() != selectedNode) {
            if (++offNodePackets % 20 == 0) {
                Log.w(TAG, "scan: пакет node=${s.nodeNum} != выбранный $selectedNode (всего: $offNodePackets)")
            }
            return
        }
        // Не наш канал геометрии и не прямые замеры — в фильтр не берём
        if (s.viaMqtt) {
            Log.w(TAG, "scan: пакет MQTT — в скан не идёт")
            return
        }
        /* v5 P0: прямой ли ЭТОТ пакет — для regime-счётчиков (§3). Ставится в
           false на каждом вызове onSample и поднимается в true только в ветке
           «hops == 0 && замер принят»: ретранслированный пакет уровня локальной
           зоны не отражает, а burst_fade отбракован. */
        lastSampleDirect = false

        /* G1: координаты НЕ зависят от числа хопов и наличия rx_rssi. Позиция,
           пришедшая через ретранслятор (обычное дело на дистанции), валидна:
           раньше ранние return по hops/rssiDb обрывали весь пакет и фикс
           до beacon.accept не доходил — GO_TO не включался вообще.
           S из этого же пакета вычисляем ДО приёма координат: кросс-валидация
           (G5) обязана видеть сырой уровень ТЕКУЩЕГО пакета, а не последнего
           прямого — иначе фантом в тысячи километров при сильном сигнале
           проходил бы по старому lastRawS. */
        val sTrueNow = s.rssiDb?.let {
            SignalMath.trueSignalDbm(it, s.snr, SignalMath.LONG_FAST.second)
        }
        s.position?.let { acceptBeaconPosition(it, nowMs, sTrueNow) }

        /* G8: маяк слышен, но пакеты без decoded (другой канал/PSK) — координаты
           не расшифровать. Считаем для advice; редкий лог на каждый 10-й пакет. */
        if (s.portNum == 0 && s.position == null) {
            encryptedFromTarget++
            if (encryptedFromTarget % 10 == 0) {
                Log.w(TAG, "go_to: пакеты маяка без decoded (канал/PSK?) — всего $encryptedFromTarget")
            }
        }

        /* ФИКС 3.4 (уточнение): служебные пакеты PORT_ROUTING (portNum == 5)
           отфильтровываем ТОЛЬКО если у них нет прямого RF-замера (hops > 0 или
           rx_rssi == null). Прямой ответ на want_response (hops == 0, rx_rssi != null)
           излучается самим маяком и несёт достоверный уровень сигнала для шкалы
           и поддержания линка (иначе без GPS-лока маяк молчит в RF-тракте). */
        if (s.portNum == 5 && (s.hops > 0 || s.rssiDb == null)) {
            if (com.example.loranav.BuildConfig.DEBUG) {
                Log.w(TAG, "scan: пакет PORT_ROUTING без прямого RSSI от node=${s.nodeNum} — отфильтрован")
            }
            recompute(nowMs)
            return
        }

        /* Фильтры RSSI-тракта: градиент/скан получают только прямые пакеты
           с rx_rssi (hops>0 / нет rssi — режем, но координаты уже приняты). */

        if (s.hops > 0) {
            lastHopCount++
            Log.w(TAG, "scan: hops=${s.hops} — ретрансляция, в скан не идёт")
            // Режим/advice пересчитываются даже без RSSI-сэмплов: пакет
            // с координатами через ретранслятор обязан поднять GO_TO сразу,
            // не дожидаясь следующего прямого пакета.
            recompute(nowMs)
            return
        }
        val rssi = s.rssiDb ?: run {
            Log.w(TAG, "scan: rx_rssi отсутствует (сентинел/мусор) — в скан не идёт")
            recompute(nowMs)
            return
        }
        // Истинная мощность сигнала S из (RSSI, SNR): гладкая формула
        // S = RSSI − 10·log10(1 + 10^(−SNR/10)). У пола (SNR<0) сырой RSSI
        // застревает на шуме, а S продолжает падать — range ниже пола реален.
        val sTrue = SignalMath.trueSignalDbm(rssi, s.snr, SignalMath.LONG_FAST.second)
        s.snr?.let { lastSnr = it }
        /* Сырой S для градиента — до медианы и EMA. Только сырой уровень
           отражает ПРОСТРАНСТВЕННЫЙ наклон сигнала между точками замера. */
        lastRawS = sTrue
        /* Сырой S — БЕЗ медианы и EMA: для относительной индикации и для UI рядом
           со сглаженным. Полевой вопрос «нет ощущения, что данные в моменте
           используются» упирается именно сюда: сглаженное живёт минуты. */
        rawS = sTrue
        rawSAtMs = nowMs
        lastSampleMs = nowMs

        // Отбраковка мусора (burst-pair corrupt RSSI / gyro glitch)
        // + fade-aware burst-pair: multipath fade vs LOS recovery.
        //
        // EMA pollution from one burst is ≤ α·8 dB ≈ 2 dB for one tick —
        // accepted (do NOT attempt to undo the faded sample in smoothedRssi).
        val omegaNow = abs(scan.logOmegaAt(nowMs) ?: 0.0)
        var sampleRejectReason: String? = null
        lastSampleBurstAction = null
        if (omegaNow > 500.0) {
            sampleRejectReason = "omega_glitch"
        } else if (s.hops == 0 && s.rssiDb != null && s.snr != null) {
            if (nowMs - lastDirectRxMs <= 1500L) {
                val dRssi = sTrue - lastDirectRssi
                val dSnr = s.snr - lastDirectSnr
                if (abs(dRssi - dSnr) > 6.0) {
                    // Fade-aware burst: decide which packet is stronger.
                    val sTrueLast = lastDirectRssi
                    if (sTrue <= sTrueLast) {
                        // NEW packet is WEAKER — multipath fade, reject it.
                        sampleRejectReason = "burst_fade"
                        // Do NOT update lastDirect* — keep the stronger one.
                    } else {
                        // NEW packet is STRONGER — LOS recovery. Accept and
                        // replace the faded sample in the tract.
                        sampleRejectReason = null
                        lastSampleBurstAction = "los_replace"
                        // a) GradientTracker: replace last if fresh.
                        val oGr = own
                        if (oGr != null && originLat != null && originLon != null) {
                            val (eNew, nNew) = Geo.toENU(originLat!!, originLon!!, oGr.lat, oGr.lon)
                            gradient.replaceLastIfFresh(
                                nowMs, 1500L, 3.0,
                                GradientTracker.Sample(
                                    odometer.totalM, sTrue, eNew, nNew,
                                    snrDb = s.snr,
                                    accuracyM = oGr.accuracyM,
                                    omegaDps = abs(scan.logOmegaAt(nowMs) ?: 0.0),
                                    headingDeg = headingDeg,
                                    tMs = nowMs,
                                ),
                            )
                        }
                        // b) SpatialLog: replace last if fresh.
                        own?.let { oSl ->
                            spatialLog.replaceLastIfFresh(
                                nowMs, 1500L, 3.0,
                                SpatialLog.Entry(
                                    tMs = nowMs,
                                    lat = oSl.lat, lon = oSl.lon,
                                    headingDeg = headingDeg, sDb = sTrue,
                                    accuracyM = oSl.accuracyM,
                                    omegaDegPerSec = abs(scan.logOmegaAt(nowMs) ?: 0.0),
                                    snrDb = s.snr,
                                ),
                            )
                        }
                        // c) Scan360: remove faded packet's contribution.
                        // (handled by caller which knows the first packetId)
                        // The replacement packet will be fed via normal onPacket below.
                    }
                }
            }
            // Update lastDirect* only when NOT rejected as burst_fade.
            if (sampleRejectReason == null) {
                lastDirectRxMs = nowMs
                lastDirectRssi = sTrue
                lastDirectSnr = s.snr
            }
        }
        lastSampleRejectReason = sampleRejectReason

        if (sampleRejectReason == null) {
            /* T3.3.4: watchdog крепления — на КАЖДОМ прямом пакете (hops=0):
               ретрансляция проходит по другому пути, и «скачок» там — смена
               ретранслятора, а не расшатанный пеленгатор. */
            if (s.hops == 0) updateMountWatchdog(sTrue, nowMs)
        }

        /* T3.3: однотап-калибровка — сырой S (не smoothedRssi: сглаженное
           отстаёт на десятки секунд и на 10 м от маяка ещё и в зоне
           насыщения) в накопитель; при наборе-needed пакетов калибровка
           применяется сама. */
        if (oneTapCalibrating) offerOneTapSample(sTrue)

        /* v5.3 Section 3: own fix freshness. A fix older than OWN_FIX_MAX_AGE_MS is
           treated as ABSENT for every position-dependent consumer (spatialLog,
           gradient, scan passive, odometer, acc gate, bearing origins). ownDisplay
           keeps the stale fix for the UI, marked with "[фикс устарел]".
           Root cause of session-20261226-190542: the dead GPS kept feeding a
           3623 s-old fix into the geometry, so points never accumulated and no
           arrow was ever published (even at S=-24 dBm). */
        val ownForNav = own?.takeIf { ownFresh }

        /* v5.3 Section 4: MOTION-AWARE accuracy gate. A flat "acc > 35 m" rule
           blocked everything while standing still in an urban canyon — exactly
           when the user needs the arrow. New matrix:
             acc > 35 m                      -> always blocked (geometry is noise)
             scan RUNNING                    -> never blocked (compass-side fit, GNSS is optional)
             speed < 0.4 m/s (standing)      -> blocked above 25 m (strict: no parallax)
             moving                          -> never blocked (odometry gives the baseline)
           Rate-limited Log.w with the acc/speed/phase reason. */
        val scanRunningNowGate = scan.phase == Scan360.Phase.RUNNING
        val of = ownForNav
        val accGateBlocked = of != null && when {
            of.accuracyM > 35.0f -> true
            scanRunningNowGate -> false
            of.speedMps < 0.4f -> of.accuracyM > 25.0f
            else -> false
        }
        if (accGateBlocked && !accGateLogged) {
            accGateLogged = true
            Log.w(
                TAG,
                "acc-gate: blocked (acc=${"%.0f".format(of!!.accuracyM)} м " +
                    "speed=${"%.1f".format(of.speedMps)} м/с " +
                    "phase=${scan.phase.name}) — градиент/журнал/скан пропущены",
            )
        } else if (!accGateBlocked) {
            accGateLogged = false
        }

        /* T8: журнал пространственных замеров — «когда, где, курс, S».
           Только при GNSS-фиксе телефона (own): без координат точка
           бесполезна для МНК. Пересчёт оценки — в tick (рейт-лимит).
           T3.1: качество замера (точность GNSS, |ω| курса, SNR) — SpatialLog
           децимирует по ключу (клетка × сектор курса) и оставляет в нём
           ЛУЧШИЕ записи, а SpatialLocator строит из них веса 1/σ². */
        if (sampleRejectReason == null && !accGateBlocked && !ownFrozen) {
            /* v5.3 Section 3: ownForNav (null when the fix is stale) — a stale
               point has no valid coordinates, so it must not enter the MNK log. */
            ownForNav?.let { o3 ->
                spatialLog.add(
                    SpatialLog.Entry(
                        tMs = nowMs,
                        lat = o3.lat,
                        lon = o3.lon,
                        headingDeg = if (compassUntrusted) null else headingDeg,
                        sDb = sTrue,
                        accuracyM = o3.accuracyM,
                        omegaDegPerSec = abs(scan.logOmegaAt(nowMs) ?: 0.0),
                        snrDb = s.snr,
                    ),
                )
            }
        }

        /* Медиана перед EMA: одиночный всплеск (насыщение, multipath) не должен
           дёргать шкалу и режимы. В blind-режиме — медиана-1: окно RAW_WINDOW=3
           при пакете раз в 12 с добавляло ~36 с задержки ровно там, где нужна
           живая реакция на поворот и шаг. */
        if (sampleRejectReason == null) {
            val median = if (blindMode) {
                sTrue
            } else {
                rawWindow.addLast(sTrue)
                while (rawWindow.size > RAW_WINDOW) rawWindow.removeFirst()
                rawWindow.sorted().let { it[it.size / 2] }
            }
            // EMA по ВРЕМЕНИ: α = 1 − exp(−Δt/τ) вместо поштучной 0.35.
            smoothedRssi = smoother.step(median, nowMs)
            // Block B: быстрый уровень для FSM (медиана 5 пакетов, без EMA).
            rawSWindow.addLast(sTrue)
            while (rawSWindow.size > 5) rawSWindow.removeFirst()
        }
        /* T1.5: окно тренда пополняется ЗДЕСЬ — один раз на пакет, а не на
           каждый вызов state()/rssiTrend() (pushUiState зовётся на каждом
           пакете/тике/обновлении списка узлов). */
        smoothedRssi?.let {
            rssiHistory.addLast(it)
            while (rssiHistory.size > TREND_WINDOW) rssiHistory.removeFirst()
        }

        // Пакет → замер в сектор скана (атрибуция по heading в момент приёма,
        // интерполяция по кольцу азимута). Завершённый прогон становится лучом.
        if (sampleRejectReason == null) {
            if (scan.phase == Scan360.Phase.RUNNING) {
                // T2.2: качество замера для нормированного веса (snr/acc/ω).
                scan.onPacket(
                    nowMs, sTrue, s.packetId,
                    snrDb = s.snr,
                    accuracyM = own?.accuracyM ?: 0f,
                    omegaDps = kotlin.math.abs(scan.logOmegaAt(nowMs) ?: 0.0),
                    tsMs = nowMs,
                )
                // Насыщение: сэмпл «прокалывается» (не в бин) — сам по себе не
                // abort. Непрерывно ≥ satAbortN подряд → цель в зоне насыщения,
                // прерываем с честной причиной (молоть мусор бессмысленно).
                if (scan.inSaturationZone) {
                    scan.abort(
                        "насыщение приёмника (S≥${"%.0f".format(RssiCalibration.SATURATION_DBM - 5.0)} дБм) — " +
                            "цель слишком близко, отойдите 50–100 м или шаг-и-сравнение",
                    )
                    scanAbortReason = scan.abortReason
                    scanPrompt = null
                } else {
                    Log.w(
                        TAG,
                        "scan360: пакет node=${s.nodeNum} port=${s.portNum} id=${s.packetId} " +
                            "hops=${s.hops} rssi=${s.rssiDb} snr=${s.snr} S=${"%.1f".format(sTrue)} " +
                            "бины=${scan.filledBins()}/${scan.binCount} rej=${scan.rejectedCount} sat=${scan.saturatedCount}",
                    )
                }
            } else if (scan.collecting && ownForNav != null && !accGateBlocked) {
                /* Пассивный сбор «живой модели круга» (ПОИСК БЕЗ КООРДИНАТ):
                   каждый пакет маяка — замер в бин по курсу, привязанный к
                   текущему GNSS-фиксу телефона (own != null: без спутниковой
                   фиксации бин без координат бесполезен — не кладём).
                   Именно эта привязка «пакет × курс × координаты» давала
                   раньше постоянные обращения к GPS при слепом поиске. */
                // T2.2: качество замера для нормированного веса (snr/acc/ω).
                scan.onPacket(
                    nowMs, sTrue, s.packetId,
                    snrDb = s.snr,
                    accuracyM = own?.accuracyM ?: 0f,
                    omegaDps = abs(scan.logOmegaAt(nowMs) ?: 0.0),
                    tsMs = nowMs,
                )
                /* Позиционная целостность: пассивная модель круга описывает
                   картину ВОКРУГ ТОЧКИ ПРИВЯЗКИ. Тянуть якорь за пользователем
                   (ранее noteWindowPosition) нельзя: бины «старой» локации
                   усреднялись бы с «новой» — систематический сдвиг φ. Уход > 20 м
                   обрабатывает updateBlind: окно сбрасывается с честным note. */
            }
        }

        // Сэмпл градиента — по метрам пути, не по времени
        /* v5.3 Section 3: ownForNav — a stale fix has no valid coordinates,
           so the gradient ray would be anchored at the wrong place. */
        val o = ownForNav
        val oLat = originLat
        val oLon = originLon
        if (o != null && oLat != null && oLon != null) {
            val pathM = odometer.totalM
            if (lastSamplePathM.isNaN() || pathM - lastSamplePathM >= 3.0) {
                val (e, n) = Geo.toENU(oLat, oLon, o.lat, o.lon)
                if (sampleRejectReason == null && !accGateBlocked) {
                    /* U-turn detection: if heading changed >120° since last
                       gradient sample, the gradient profile is invalid — reset.
                       Guard: skip when compass is untrusted (heading may jump). */
                    val currentHeading = headingDeg
                    if (lastGradientHeading != null && currentHeading != null && !compassUntrusted) {
                        val headingDelta = Geo.angularDistance(currentHeading, lastGradientHeading!!)
                        if (headingDelta > 120.0) {
                            gradient.reset()
                            wedgeBearing = null
                            wedgeBearingAtMs = 0L
                            lastSamplePathM = Double.NaN
                            Log.w(TAG, "gradient: U-turn detected (Δ=${"%.0f".format(headingDelta)}°), reset tracker")
                        }
                    }
                    /* СЫРОЙ S, не smoothedRssi: медиана+EMA сдвигали градиент
                       пространственно на 40–85 м (сглаженное «отстаёт» от текущей
                       позиции при движении). lastRawS гарантированно non-null:
                       оно проставляется выше в том же onSample до этого блока.
                       T2.2: качество замера (snr/acc/ω) — для весов МНК. */
                    gradient.add(
                        GradientTracker.Sample(
                            pathM, lastRawS!!, e, n,
                            snrDb = s.snr,
                            accuracyM = o.accuracyM,
                            omegaDps = abs(scan.logOmegaAt(nowMs) ?: 0.0),
                            headingDeg = headingDeg,
                            tMs = nowMs,
                        ),
                    )
                    lastGradientHeading = headingDeg
                    lastSamplePathM = pathM
                    // Теневой клин: направление движения, после которого RSSI упал ≥3 дБ.
                    // Запрещённая полуплоскость центрирована именно на этом направлении —
                    // храним БЕЗ +180 (старый код хранил «на цель» и в computeBearing
                    //否决ал градиент ровно тогда, когда тот согласовывался с клином).
                    gradient.detectShadowDrop()?.let { dropBrg ->
                        wedgeBearing = dropBrg
                        wedgeBearingAtMs = nowMs
                    }
                }
                // Reliable-градиент → луч в RayFix (координаты цели появляются
                // из самой ходьбы, без ручного СКАН). Малый вес 0.3: градиент
                // шумнее скана; рейт-лимит 30 с — один луч на отрезок пути,
                // иначе лучи из одной точки вырождают пересечение.
                val g = if (!accGateBlocked && !ownFrozen) gradient.estimate(calibration.sigmaR, nowMs) else null
                if (g != null && g.reliable && nowMs - lastGradientRayMs > GRADIENT_RAY_INTERVAL_MS) {
                    lastGradientRayMs = nowMs
                    /* T2.3: честный вес градиент-луча вместо фиксированных 0.3:
                       confidence = clamp(gain·base/(2σ_r), 0.2, 0.6) — длинный
                       достоверный градиент весит больше, короткий у фильтра
                       — меньше; потолок 0.6 (скан с gate HIGH остаётся важнее). */
                    val gradConf = (g.gainDbPerM * g.baseM / (2.0 * calibration.sigmaR))
                        .coerceIn(GRADIENT_RAY_CONF_MIN, GRADIENT_RAY_CONF_MAX)
                    rayFix.add(
                        RayFix.Ray(
                            lat = o.lat,
                            lon = o.lon,
                            bearingDeg = g.bearingDeg,
                            confidence = gradConf,
                            timeSec = nowMs / 1000L,
                        ),
                    )
                    originLat?.let { oLat -> originLon?.let { oLon -> raySolution = rayFix.estimate(oLat, oLon) } }
                    Log.w(TAG, "gradient-ray: φ=${"%.0f".format(g.bearingDeg)}° база=${g.baseM.toInt()} м Δ=${"%.1f".format(g.deltaDb)} дБ — лучей=${rayFix.size()}")
                }
            }
        }

        /* Block C: feed HotColdTracker when hops == 0, sample accepted, !accGateBlocked.
           v5.3 Section 5: cell-based feed — every accepted direct packet updates
           the 10 m grid cell statistics (median sDb / n / lastUpdatedMs) even
           when the odometer baseline is unavailable, so HOT_COLD keeps working
           without GNSS (cells do not depend on pathM at all).
           v5.3 Section 3 FALLBACK: when own is stale/absent or the acc gate
           blocks cells, pathM == null puts the tracker into TIME mode windows;
           it must NOT be reset on turns or stops. */
        if (s.hops == 0 && sampleRejectReason == null) {
            /* v5.2 §3 (спека v5.1 §3.5): авто-пассив — узел выбран,
               blind-предикат выключен, ведомый прогон не идёт: пассивный
               сбор «живой модели круга» заводится на принятом прямом пакете
               без нажатия кнопки. RUNNING фаза не трогается (её бины ведёт
               сам прогон). */
            if (autoPassiveCollect && selectedNode != null && !blindMode &&
                scan.phase != Scan360.Phase.RUNNING
            ) {
                val oAp = own
                if (!scan.collecting && oAp != null && oAp.accuracyM <= 35.0f) {
                    scan.startCollecting(
                        nowMs = nowMs,
                        lat = oAp.lat,
                        lon = oAp.lon,
                        accuracyM = oAp.accuracyM,
                    )
                }
            }
            lastSampleDirect = true
            val fresh = ownForNav
            /* v5.1 (§3.3): координаты в клетку передаём ТОЛЬКО при
               ownFresh && !accGateBlocked (acc ≤ HC_MAX_ACC_M): скачки
               GNSS с acc = 78…123 м (session-20261228) рисовали клетки
               ВДОВЁЛ от собственной позиции — bestCell указывал на шум.
               lat/lon == null → feedCell наблюдение отбрасывает (клетке
               нужна позиция); time-окна [feed] продолжают питаться как раньше. */
            val cellFix = fresh?.takeIf { !accGateBlocked }
            hotColdTracker.feedCell(
                nowMs = nowMs,
                lat = cellFix?.lat,
                lon = cellFix?.lon,
                sDb = sTrue,
            )
            // Distance-mode windows require a live odometer baseline.
            val validPathM = if (fresh != null && !ownFrozen && !accGateBlocked) {
                odometer.totalM
            } else {
                null
            }
            hotColdTracker.feed(nowMs, validPathM, sTrue)
        }

        recompute(nowMs)
    }

    /**
     * G1: приём координат маяка — НЕ зависит от hops и наличия rx_rssi.
     * Вызывается сразу после фильтров selectedNode/viaMqtt в [onSample].
     * Кросс-валидация (G5): координаты ↔ сигнал по lastRawS (не smoothedRssi):
     * допуск distanceFrom(S)·20 м + 1 км (не 8× + 300 м) — маяк в 3 км при
     * S=−100 дБм принимается; фантомный Монблан в 2582 км при −94 дБм —
     * по-прежнему отклоняется. Насыщение приёмника — цель рядом, жёсткие 300 м.
     */
    private fun acceptBeaconPosition(pos: MeshPosition, nowMs: Long, sTrueNow: Double?) {
        lastPositionRxMs = nowMs
        val fix = beacon.accept(pos, nowMs)
        if (fix == null) {
            /* G0: на каждом отказе beacon.accept — Log.w с полным полем позиции:
               в logcat видно, ПОЧЕМУ GO_TO не включается, а не «просто не определися».
               Log.w, не Log.d — на MIUI/LineageOS debug-логи режутся прошивкой. */
            Log.w(
                TAG,
                "go_to: позиция маяка ОТКЛОНЕНА: ${beacon.lastRejectReason} — " +
                    "time=${pos.timeSec} source=${pos.source} sats=${pos.sats} " +
                    "bits=${pos.precisionBits} ageS=${(nowMs / 1000L - pos.timeSec).coerceAtLeast(0L)} " +
                    "lat=${pos.lat} lon=${pos.lon}",
            )
            recompute(nowMs)
            return
        }
        Log.w(
            TAG,
            "go_to: позиция принята: σ≈${"%.0f".format(fix.sigmaM)} м sats=${pos.sats} " +
                "source=${pos.source} age=${"%.0f".format(fix.ageS)} с",
        )
        val o2 = own ?: return
        // G5: кросс-валидация только по СЫРОМУ S (lastRawS) — smoothedRssi
        // отстаёт на минуты и систематически завышает/занижает допуск.
        /* Фантомный Монблан (полевой кейс): координаты в 2582 км при −94 дБм.
           Старый допуск distanceFrom(−94)·8+300 ≈ 2 км его отсекал, но так же
           отсекал и законные 3 км при −100 дБм. Новый допуск — ×20 + 1 км
           (3 км при −100: допуск ≈ 44 км — принимается), а фантом в тысячи
           километров отсекается физическим потолком: LoRa-связь дальше
           CROSS_CHECK_MAX_M не бывает при любом правдоподобном S. */
        val sNow = sTrueNow ?: lastRawS ?: return
        val maxM = minOf(
            CROSS_CHECK_MAX_M,
            if (sNow < RssiCalibration.SATURATION_DBM) {
                calibration.distanceFrom(sNow) * 20.0 + 1000.0
            } else 300.0, // насыщение приёмника: цель в пределах сотен метров
        )
        val d = Geo.distance(o2.lat, o2.lon, fix.lat, fix.lon)
        if (d > maxM) {
            beacon.rejectCurrent(
                "координаты маяка (%.0f км) не сходятся с сигналом (~%.0f м по RSSI) — ".format(d / 1000.0, maxM) +
                    "узел без GNSS-лока, координата stale/manual",
            )
            // Фикс отклонён — пересчёт с пустым beacon.currentFix() обязан
            // пройти СРАЗУ: иначе state() донесёт до UI/тестов отклонённый
            // фикс как валидный до следующего тика 1 Гц.
            recompute(nowMs)
            Log.w(TAG, "go_to: кросс-валидация ОТКЛОНИЛА фикс: d=${"%.0f".format(d)} м > maxM=${"%.0f".format(maxM)} м")
            return
        }
        /* G8/тесты: state() читает SNAPSHOT recompute — после приёма позиции
           пересчитываем режим сразу, не дожидаясь следующего тика 1 Гц. */
        recompute(nowMs)
    }


    /** Запустить скан: свободный оборот, МНК-фит по всему кругу (см. [scan]). */
    fun startScan360(nowMs: Long = System.currentTimeMillis()) {
        /* Полевое (после 8ccaefa «отказ при compassUntrusted»): проверка
           магнитометра УБРАНА по решению разработчика — скан должен
           запускаться как работал раньше. Предупреждение остаётся в advice
           (compassNote), но старт не блокирует. */
        if (compassUntrusted) {
            Log.w(TAG, "scan360: старт при недостоверном компасе (fusion=$headingFusionUnreliable, acc=$headingAccuracy) — проверка отключена")
        }
        /* Приоритет 0: в зоне насыщения (цель в десятках метров) скан физически
           не работает — диаграмма плоская, RSSI/SNR прыгают на ±10 дБ. Отказ
           вместо вида: advice «отойдите 50–100 м / шаг-и-сравнение». */
        val sm = smoothedRssi
        if (sm != null && sm >= RssiCalibration.SATURATION_DBM - 5.0) {
            scanAbortReason =
                "Цель слишком близко для СКАН 360 (S=${"%.0f".format(sm)} дБм — насыщение): " +
                    "отойдите 50–100 м или используйте «шаг-и-сравнение» змейкой ±2 м."
            Log.w(TAG, "scan360: отказ — насыщение S=${"%.1f".format(sm)}")
            return
        }
        /* P3.4: НЕ пересоздаём Scan360 — пассивные бины и кольцо азимута
           живут дальше. Prefill: если пассивное окно свежее (якорь near
           текущей own), его бины — отправная точка ведомого обхода (обходим
           только недобранные). start сам выключает collecting; stopCollecting
           после start НЕ вызываем — он стёр бы prefill и результат. */
        val o = own
        val prefill = scan.collecting && o != null && !scan.windowStale(o.lat, o.lon)
        scanAbortReason = null
        /* Scan360 DONE hygiene: snapshot pre-scan bearing/source so we can
           revert if the scan finishes with a low gate (don't show last
           visited bin center as scan result). */
        preScanBearing = bearing
        preScanBearingSource = bearingSource
        scan.start(nowMs, keepBins = prefill)
        /* Commit 2: стартовый own — кандидат в якорь finish() на случай, если
           за время обхода ни одного нового GNSS-фикса не придёт (иначе
           якорь остался бы от предыдущего скана). */
        o?.let { scan.noteOwnForScanFinish(it.lat, it.lon, it.accuracyM) }
        // Синхронизация blindPhase: во время RUNNING advice НЕ печатает
        // «направление ещё не определено» (чинит мерцание ПОИСК ПО СИГНАЛУ).
        if (blindMode || blindActive()) blindPhase = BlindLocator.Phase.NEEDS_SCAN
        Log.w(TAG, "scan360: старт ведомого обхода (45°/бин, prefill=$prefill, бины ${scan.filledBins()})")
    }

    /** Остановить скан вручную: считает по накопленному (gate может быть LOW). */
    fun stopScan360(): Scan360.Result? = scan.finish()

    /**
     * T2.1: идёт ли сейчас ведомый прогон скана — сервис по этому признаку
     * выбирает ускоренный темп пинга (8 с, EU_868 + бюджет). На всех выходах
     * (finish/abort/cancel/resetForNode/disconnect) фаза перестаёт быть
     * RUNNING → [desiredPingPeriodMs] сам возвращается к 12 с.
     */
    val scanRunningNow: Boolean get() = scan.phase == Scan360.Phase.RUNNING

    /** T2.1: желаемый период пинга, мс: 8 с во время скана, иначе 12 с. */
    fun desiredPingPeriodMs(): Long =
        if (scanRunningNow) SCAN_FAST_PING_PERIOD_MS else SCAN_SLOW_PING_PERIOD_MS

    /** Текущий Prompt скана для UI (null — скан не идёт). */
    var scanPrompt: Scan360.Prompt? = null
        private set

    /**
     * Прогон скана: тик + завершение в луч RayFix. DONE → сразу
     * onScanFinished(): стрелка ведёт на φ результата немедленно,
     * REFINE-прогона больше нет. Вызывается из сервис-тикера 1 Гц.
     */
    private fun tickScan(nowMs: Long) {
        if (scan.phase != Scan360.Phase.RUNNING) {
            // Пассивное окно («живая модель круга», blind-режим): тик
            // публикует живой фит в scan.result (passive=true) или гасит
            // его при тонком покрытии; фаза скана при этом не меняется.
            if (scan.collecting) scan.tick(nowMs)
            // Scan360 мог сам сделать abort (пропали пакеты/пустой фит) —
            // ловим причину и пробрасываем в UI (scanAbortReason).
            scan.abortReason?.let { r ->
                scanAbortReason = r
                Log.w(TAG, "scan360: abort — $r")
            }
            scanPrompt = null; return
        }
        val prompt = scan.tick(nowMs)
        scanPrompt = prompt
        if (scan.phase == Scan360.Phase.IDLE && scan.abortReason != null) {
            // abort внутри tick (таймаут без пакетов / вырожденный фит) —
            // фиксируем и гасим промпт; UI показывает причину.
            scanAbortReason = scan.abortReason
            scanPrompt = null
            return
        }
        if (scan.phase == Scan360.Phase.DONE) {
            scan.result?.let { r ->
                Log.w(TAG, "scan360: DONE (gate=${r.gate}, φ=${"%.0f".format(r.bearingDeg)}°, σ≈${"%.0f".format(r.sigmaDeg)}°, depth=${"%.1f".format(r.depthDb)} дБ)")
                /* Scan360 DONE hygiene: expose summary for service log. */
                lastScanDoneSummary = buildScanDoneSummary(r)
            }
            /* Scan360 DONE hygiene: at LOW gate, revert bearing/source to
               pre-scan values so UI doesn't show last visited bin center
               as scan result. */
            val r = scan.result
            /* v5.6 WP-1: revert also when DONE is EXPLICITLY rejected by the
               SCAN_360 gate (LOW gate ИЛИ shadowSuspect ИЛИ confidence ≤
               SCAN_MIN_CONFIDENCE ИЛИ scanManualResultStale) — тот же набор,
               что в ветке ArrowMode.SCAN_360 в [updateBlind]. Полевой дефект
               v5.5: отклонённый φ не публиковался, но bearing оставался на
               центре последнего visited-бина, а через 20 с REGIME_HOLD_TTL_MS
               стрелка гасла в «НЕТ ПЕЛЕНГА» вместо возврата к до-скановому
               пеленгу. Якорь lastValidArrowMs НЕ трогаем — таймеры не
               стекаются (§3). */
            if (r != null) {
                val revertEstM = smoothedRssi?.let {
                    if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
                }
                val rejectedDone = r.gate == Scan360.Gate.LOW ||
                    (arrowMode == ArrowMode.SCAN_360 && !compassUntrusted &&
                        (r.shadowSuspect ||
                            r.confidence <= BlindLocator.SCAN_MIN_CONFIDENCE ||
                            scanManualResultStale(revertEstM)))
                if (rejectedDone) {
                    bearing = preScanBearing
                    bearingSmooth = preScanBearing
                    bearingSource = preScanBearingSource
                    sourceStreak = 0
                    Log.w(TAG, "scan360: DONE rejected — reverted bearing to pre-scan state")
                }
            }
            // DONE → луч RayFix; стрелка из scanBearing появится в recompute.
            // Immediate arrow snap: bypass SOURCE_SWITCH_STREAK for first publish.
            val r2 = scan.result
            // v5.5 (ФИКС 2b): обход SOURCE_SWITCH_STREAK не взводится для
            // отклонённого скана (ось тела / низкая уверенность).
            if (r2 != null && r2.gate != Scan360.Gate.LOW &&
                !r2.shadowSuspect &&
                r2.confidence > BlindLocator.SCAN_MIN_CONFIDENCE
            ) {
                scanJustFinished = true
            }
            onScanFinished()
            /* Ручной прогон закончился: в blind-режиме пассивный сбор
               («живая модель круга») ПРОДОЛЖАЕТСЯ на накопленных бинах —
               keepResult=true: результат DONE и бины НЕ сбрасываются,
               стрелка не гаснет после финиша скана; новые пакеты лишь
               уточняют φ живой модели. */
            if (blindMode) {
                val o2 = own
                scan.startCollecting(
                    nowMs,
                    keepResult = true,
                    lat = o2?.lat ?: Double.NaN,
                    lon = o2?.lon ?: Double.NaN,
                )
            }
        }
    }

    /** Периодический пересчёт (старение фикса маяка и т.п.). */
    fun tick(nowMs: Long = System.currentTimeMillis()) {
        // T2.2: эталонный σ_r весов скана — живой из калибровки.
        if (scan.cfg.sigmaR != calibration.sigmaR) {
            scan.cfg = scan.cfg.copy(sigmaR = calibration.sigmaR)
        }
        tickScan(nowMs)
        recomputeSpatial(nowMs)
        recompute(nowMs)
    }

    /** Момент последнего пересчёта пространственной оценки, мс (рейт-лимит). */
    private var lastSpatialFixMs = 0L

    /**
     * v5.1 (§3.2) «пустой центр»: сколько ПРОДОЛЖИТЕЛЬНЫХ пакетов own стоит
     * в [ZONE_EMPTY_CENTER_RADIUS_M] метрах от центра spatialFix при слабом
     * уровне. Сбрасывается на пакете ≥ −72 дБм или ушедшем из-за 35 м.
     */
    private var emptyCenterStreak = 0

    /** v5.1: момент последней обрезки spatialLog, мс (COOLDOWN ≥ 60 с). */
    private var lastZoneReexpandMs = 0L

    // ── v5.1 (§3.6): анти-флик hotcold-кандидата стрелки ─────────────────────
    //
    // Логика гейта вынесена в чистый [HotColdFlipGate] (тестируется без
    // движка): первое появление и продолжение ведущего направления — ведёт;
    // СМЕНА (APPROACH↔RECEDE, в обе стороны) — гейт до
    // [HotColdFlipGate.CONFIRM_DELTA] (2) подряд однонаправленных дельт;
    // FLAT не ведёт и серию прерывает.
    //
    // ОБЛАСТЬ ДЕЙСТВИЯ (правка 2): гейт влияет ТОЛЬКО на hotcold-кандидата
    // стрелки — поле [ArrowInputs.hotColdState] (сим-колонка реплея и
    // [RegimeArbiter.decideArrow]) и прод-ветку HOT_COLD в [updateBlind].
    // Внутренние счётчики движка (regimeRecedeStreak — инвалидация hold,
    // proxEnter/proxExit/nearRssi streaks по сырому S) читают состояние
    // трекера/сырые пакеты напрямую и гейтом НЕ гейтятся.
    // UI-плашка hotColdStateForUi/hotColdDeltaForUi — МГНОВЕННАЯ.
    private val hotColdFlipGate = HotColdFlipGate()

    /**
     * T8: пересчёт пространственной оценки цели из журнала ходьбы.
     * Рейт-лимит 30 с: сетка МНК тяжёлая, а журнал меняется медленно
     * (пакет маяка раз в 12 с). Гейт (≥20 точек, база ≥50 м) внутри
     * [SpatialLocator] — при недоборе spatialFix гаснет.
     *
     * T3.2: `n` больше НЕ задаётся снаружи — оценщик подгоняет показатель
     * затухания сам (лес 3.8 против поля 2.2 — разница в остатке десятки дБ)
     * с предохранителем по разнообразию дистанций; `calibration.n` остаётся
     * только как априор/запасной путь. `sigmaR` передаётся для нормированных
     * весов `w = (σ_r/σ_i)²` (конвенция T2.2) — иначе шумный замер в подлеске
     * весил бы как чистый.
     */
    private fun recomputeSpatial(nowMs: Long) {
        /* v5.1 (§3.2) «пустой центр»: own Fresh и точный (acc ≤ 35 м),
           spatialFix есть, own стоит у его центра (< 35 м) и уровень цели
           слаб (< −72 дБм) ≥ 2 подряд — геометрия журнала устарела: обрезаем
           СТАРУЮ половину spatialLog и сбрасываем рейт-лимит пересчёта
           (пересчёт разрешится в этом же вызове). COOLDOWN ≥ 60 с между
           обрезками — иначе дребезг own у центра вырезал бы журнал
           непрерывно. Счётчик сбрасывается на пакете ≥ −72 дБм или при
           уходе из-за 35 м от центра. */
        val ofSp = own?.takeIf { ownFresh }
        val fixSp = spatialFix
        if (ofSp != null && ofSp.accuracyM <= 35.0f && fixSp != null &&
            nowMs - lastZoneReexpandMs >= ZONE_REEXPAND_COOLDOWN_MS
        ) {
            val distToFix = Geo.distance(ofSp.lat, ofSp.lon, fixSp.lat, fixSp.lon)
            val fast = fastSignalDb()
            if (distToFix < ZONE_EMPTY_CENTER_RADIUS_M && fast != null && fast < ZONE_EMPTY_CENTER_SFAST_DBM) {
                emptyCenterStreak++
            } else {
                emptyCenterStreak = 0
            }
            if (emptyCenterStreak >= ZONE_EMPTY_CENTER_STREAK) {
                val trimmed = spatialLog.trimOldHalf()
                emptyCenterStreak = 0
                /* Рейт-лимит сброшен: nowMs − 0 ≥ SPATIAL_FIX_INTERVAL_MS —
                   пересчёт пройдёт в этом же вызове, fix строится уже по
                   свежей половине журнала. */
                /* v5.3: сброс рейт-лимита пересчёта — не чаще SPATIAL_FIX_INTERVAL_MS.
                   При lastSpatialFixMs == 0 пересчёт и так разрешён гейтом ниже, подмена
                   не нужна; в реплее (часы лога) прежняя подмена 0 разрешала сетку
                   SpatialLocator на КАЖДОМ subsequent-тике. В проде lastSpatialFixMs —
                   wall-clock того же процесса: поведение байт-в-байт прежнее. */
                if (lastSpatialFixMs != 0L) lastSpatialFixMs = nowMs - SPATIAL_FIX_INTERVAL_MS
                lastZoneReexpandMs = nowMs
                val fastTxt = fast?.let { "%.1f".format(it) } ?: "null"
                lastZoneReexpandSummary = "zone-reexpand;dist=${"%.1f".format(distToFix)}" +
                    ";fastS=$fastTxt;trimmed=$trimmed"
                Log.w(
                    TAG,
                    "zone-reexpand: own у центра fix (dist=${"%.0f".format(distToFix)} м), " +
                        "fastS=${"%.1f".format(fast)} дБм — журнал обрезан на $trimmed записей",
                )
            }
        } else {
            emptyCenterStreak = 0
        }
        if (nowMs - lastSpatialFixMs < SPATIAL_FIX_INTERVAL_MS) return
        lastSpatialFixMs = nowMs
        val prev = spatialFix
        /* PHYS-фикс: адаптивный радиус поиска по оценке дистанции RSSI.
           Коробка 400 м не содержала цель в 1466 м — истинной позиции в сетке
           нет в принципе, ложный минимум «всасывал» тренд n/b. Радиус растёт
           с d_est (×2), cap 2000 м — производительность (сетка 50 м × 2000 м
           ≈ 3.2K клеток в первом проходе); при d > 1000 м и малой базе всё
           равно informative=false — искать точнее смысла нет. */
        val smSp = smoothedRssi
        val estSpatial = if (smSp != null && smSp <= RssiCalibration.SATURATION_DBM) {
            calibration.distanceFrom(smSp)
        } else null
        val radius = (2.0 * max(estSpatial ?: 400.0, 400.0)).coerceIn(400.0, 2000.0)
        spatialFix = SpatialLocator.estimate(
            spatialLog.snapshot(),
            n = calibration.n,
            searchRadiusM = radius,
            sigmaR = calibration.sigmaR,
            rssiEstM = estSpatial,
        )
        if (spatialFix != null && prev == null) {
            val f = spatialFix!!
            val o3 = own
            val brg = o3?.let { Geo.bearing(it.lat, it.lon, f.lat, f.lon) }
            Log.w(
                TAG,
                "spatial-fix: φ=${brg?.let { "%.0f".format(it) } ?: "—"}° " +
                    "σ=${"%.0f".format(f.sigmaM)} м " +
                    "(точек=${f.usedPoints} база=${"%.0f".format(f.baseSpreadM)} м " +
                    // T3.2: n и теневой член подогнаны из данных; эллипс —
                    // полуоси + азимут большой оси (по ней идёт совет маршрута).
                    "n=${"%.1f".format(f.n)} b=${"%.1f".format(f.shadowDb)} дБ " +
                    "эллипс=${"%.0f".format(f.majorAxisM)}×${"%.0f".format(f.minorAxisM)} м " +
                    "азимут=${if (f.majorAxisBearingDeg.isNaN()) "—" else "%.0f".format(f.majorAxisBearingDeg)}° " +
                    "облако=${f.cloudSize} " +
                    // PHYS-фикс: диагностика ложной уверенности видна в логе.
                    "R=${"%.0f".format(radius)} м " +
                    // Commit 3: d_best — собственная дистанция фита (вход гейта
                    // локализации, НЕ estM): по нему в приёмке сверяют, что
                    // параллаксный гейт читает параметры фита, а не калибровку.
                    "d_best=${"%.0f".format(f.dBestM)} м " +
                    "σ_физ=${if (f.sigmaPhysM.isNaN()) "—" else "${"%.0f".format(f.sigmaPhysM)} м"} " +
                    if (!f.informative) " НЕИНФОРМАТИВНО" else "" +
                    if (f.bimodal) " ЗЕРКАЛО" else "",
            )
        }
        /* Commit 2: снимок MANUAL-якоря и staleness — по этой строке в полевой
           приёмке сверяют, что устаревший ручной скан не держит стрелку. */
        scan.result?.let { r ->
            val disp = own?.let { scan.scanAnchorDisplacementM(it.lat, it.lon) }
            Log.i(
                TAG,
                "scan-snapshot: φ=${"%.0f".format(r.bearingDeg)}° gate=${r.gate} " +
                    "conf=${"%.2f".format(r.confidence)} " +
                    "rho2=${"%.3f".format(r.rho2)} amp2=${"%.2f".format(r.amp2Db)} дБ " +
                    "depth=${"%.2f".format(r.depthDb)} дБ shadow=${r.shadowSuspect} " +
                    "passive=${r.passive} " +
                    "scanAnchor=${if (scan.scanAnchorLat.isNaN()) "—" else "${scan.scanAnchorLat},${scan.scanAnchorLon}"} " +
                    "displacement=${if (disp == null) "—" else "${"%.0f".format(disp)} м"} " +
                    "ageMs=${if (scan.scanAnchorMs == 0L) "—" else "${nowMs - scan.scanAnchorMs}"} " +
                    "stale=${scanManualResultStale(smoothedRssi?.let { calibration.distanceFrom(it) })}",
            )
        }
    }

    /**
     * Тренд по последним сглаженным замерам, когда градиента ещё нет (цель рядом,
     * шагов не было): сравниваем текущий RSSI с тем, что было TRUST_WINDOW замеров назад.
     */
    private val rssiHistory = ArrayDeque<Double>()

    /**
     * Тренд по окну [TREND_WINDOW] последних сглаженных уровней. ЧИСТАЯ функция:
     * окно пополняется ТОЛЬКО в [onSample] (T1.5) — state() может вызываться
     * несколько раз за тик (pushUiState на каждом пакете/тике/списке), и
     * мутация внутри rssiTrend сдвигала окно на каждый вызов: «окно на 6
     * замеров» покрывало секунды вместо пакетов.
     */
    private fun rssiTrend(): String {
        if (rssiHistory.size < 3) return "STEADY"
        val delta = rssiHistory.last() - rssiHistory.first()
        /* v5.3 Section 7: |Δ| >= 3.0 dB or the change is inside measurement noise.
           The old 1.0 dB threshold made the label flicker APPROACH/RECEDE on pure
           noise, which read as "the beacon direction changes every packet". */
        return when {
            delta >= TREND_MIN_DELTA_DB -> "APPROACH"
            delta <= -TREND_MIN_DELTA_DB -> "RECEDE"
            else -> "STEADY"
        }
    }

    /**
     * v5.3 Section 7: true when the RSSI window is full but the trend did not clear
     * [TREND_MIN_DELTA_DB] — the UI shows "НЕЗНАЧИМО (|Δ| < 3 дБ)" instead of a
     * misleading STEADY/APPROACH/RECEDE label.
     */
    private val trendWindowFull: Boolean get() = rssiHistory.size >= TREND_WINDOW

    /** v5.3 Section 7: raw |Δ| of the current RSSI trend window, dB (null if too short). */
    private val trendRawDeltaDb: Double?
        get() = if (rssiHistory.size < 3) null else rssiHistory.last() - rssiHistory.first()

    /**
     * Задача A: warn/lost-состояние линка по последнему ПРЯМОМУ пакету маяка
     * ([rawSAtMs] — момент приёма прямого пакета с rx_rssi). Пакеты через
     * ретранслятор и без rx_rssi таймер НЕ сбрасывают: пеленгатор слышит
     * только прямой эфир.
     *
     * - молчание > [LINK_WARN_MS] → linkWarn («маяк молчит»);
     * - молчание > [LINK_LOST_MS] → linkLost: RF-состояние очищается
     *   (уровень больше не отражает реальность), mode НЕ сбрасывается (FOUND
     *   не гасим);
     * - первый свежий пакет → warn/lost сброшены.
     */
    private fun updateLinkState(nowMs: Long) {
        if (rawSAtMs <= 0L) return
        val ageMs = nowMs - rawSAtMs
        when {
            ageMs > LINK_LOST_MS -> {
                if (!linkLost) {
                    linkLost = true
                    linkWarn = true
                    smoothedRssi = null
                    smoother.reset()
                    rawWindow.clear()
                    rawSWindow.clear()
                    closeExitStreak = 0
                    foundRssiStreak = 0
                    rssiHistory.clear()
                    lastSnr = null
                    /* Block C: уровень маяка пропал — hot/cold-профиль больше
                       не про что сравнивать; окно трекера чистим. */
                    hotColdTracker.reset()
                    hotColdStateForUi = null
                    hotColdDeltaForUi = null
                    // v5.1 (§3.6): анти-флик — после потери связи направление
                    // не помним: новый эпизод начинает с «первого появления».
                    hotColdFlipGate.reset()
                    Log.w(TAG, "link: LOST — прямых пакетов нет ${ageMs / 1000} с")
                }
            }
            ageMs > LINK_WARN_MS -> linkWarn = true
            else -> {
                if (linkWarn || linkLost) {
                    Log.w(TAG, "link: восстановление — свежий пакет, warn/lost сброшены")
                }
                linkWarn = false
                linkLost = false
            }
        }
    }

    private fun recompute(nowMs: Long) {
        updateLinkState(nowMs)
        /* v5.3 Section 8: when compassUntrusted suppresses the blind bearing
           priorities (gradient veto + scan gate), log WHICH condition tripped.
           Field logs showed "no arrow" with no way to tell an uncalibrated
           compass from a genuinely empty signal map. Rate-limited to 30 s. */
        if (compassUntrusted && nowMs - lastCompassDiagMs > COMPASS_DIAG_INTERVAL_MS) {
            lastCompassDiagMs = nowMs
            Log.w(
                TAG,
                "compass-block: fusion=$headingFusionUnreliable acc=${headingAccuracy ?: "n/a"} " +
                    "mag=$magneticUnreliable frozen=$matrixFrozen axisUntrusted=$axisUntrusted " +
                    "mode=$mode — blind-приоритеты (градиент/скан) подавлены",
            )
        }
        val sm = smoothedRssi
        /* G6: для GO_TO дистанция считается от ownDisplay (включая грубый фикс):
           раньше при accuracy > 150 м dist = null и стрелки/дистанции не было. */
        val o = if (mode == NavMode.GO_TO) ownDisplay else own
        val fix = beacon.currentFix(nowMs)
        val dist = if (fix != null && o != null) Geo.distance(o.lat, o.lon, fix.lat, fix.lon) else null

        // Оценка дистанции по RSSI (с защитой от насыщения приёмника)
        val estM = sm?.let {
            if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
        }

        // Δ-тест непротиворечивости GPS ↔ RSSI (§3.1)
        /* G4: Δ считается по СЫРОМУ S (lastRawS), не по smoothedRssi: сглаженное
           отстаёт на 30–60 с и при движении систематически смещает Δ. */
        deltaDb = if (dist != null && lastRawS != null) lastRawS!! - calibration.predict(dist) else null
        // G4/T3.3: серию отказов Δ-теста считаем ТОЛЬКО по калиброванной
        // FIELD_FIT модели (наклон n измерен; ONE_TAP/DEFAULT дают
        // систематический уклон Δ — регрессия deltaNotBlockingOneTap).
        // Семантика счётчика прежняя; R3 меняет только AGE-гейт — он
        // переехал в rejectCurrent ниже (отклонение при ЛЮБОМ age).
        deltaFailStreak = when {
            deltaDb == null || calibration.calibrationSource != RssiCalibration.Source.FIELD_FIT -> 0
            // Порог по КАЖДОМУ пересчёту (recompute идёт и на тике 1 Гц):
            // одна и та же расходящаяся позиция даёт серию отказов быстрее,
            // чем пакеты (раз в 12 с) — блокировка наступает за ~3 с.
            abs(deltaDb!!) > DELTA_TOL_DB -> deltaFailStreak + 1
            else -> 0
        }
        /* R3 (H1-фикс, дефекты D3/D4): Δ-счётчик НЕ отклоняет фикс здесь —
           rejectCurrent() обнулил бы lastFix, dist стал бы null и Δ-счётчик
           сбросился в 0 на следующем пересчёте (серия никогда не доживает до
           DELTA_FAIL_MAX в state()). Вместо деструктивного reject серия
           копится и читается НЕДИСтруктивно в точках потребления:
           - goToBlocked (FIELD_FIT): блокирует GO_TO при streak≥MAX при ЛЮБОМ
             age (убран age>60 гейт — он обходил fresh-RTC last-known вечно);
           - state(): targetLat=null при streak≥MAX (пин/красная линия исчезают).
           Счётчик FIELD_FIT-only (T3.3): ONE_TAP/DEFAULT не отклоняют —
           наклон не измерен, их защитой остаётся age>60 гейт goToBlocked. */

        // Выбор режима. Приоритет: насыщение приёмника → FOUND, ближняя зона → CLOSE,
        // валидный GPS маяка → GO_TO (если RSSI ему не противоречит), иначе градиент/COLD.
        // Гистерезис на порогах CLOSE/FOUND: без него шумящий RSSI на столе
        // дёргает advice и режим туда-сюда каждые пару пакетов.
        val prevMode = mode
        val inClose = prevMode == NavMode.CLOSE || prevMode == NavMode.FOUND
        val inFoundOrClose = prevMode == NavMode.FOUND || prevMode == NavMode.CLOSE
        val closeEnter = RssiCalibration.CLOSE_DBM
        val closeExit = RssiCalibration.CLOSE_DBM - CLOSE_HYSTERESIS_DB
        val sFast = fastSignalDb()
        val gpsFound = dist != null && dist < 15.0 &&
            (sFast ?: Double.NEGATIVE_INFINITY) >= RssiCalibration.SATURATION_DBM - 5.0
        // Per-packet streak logic
        val isNewPacket = rawSAtMs > 0L && rawSAtMs != lastStreakSampleMs
        /* Section 1 (Mode Hysteresis): учитываем только DIRECT (hops==0) пакеты.
           Ретранслированные (hops > 0) не считаются для понижения режима —
           relayed-пакеты могут не отражать локальный уровень сигнала. */
        val isDirectPacket = lastHopCount == 0
        if (isNewPacket) {
            lastStreakSampleMs = rawSAtMs
            if (sFast != null && sFast >= FOUND_RSSI_DBM) foundRssiStreak++ else foundRssiStreak = 0
            if (inClose && sFast != null && sFast < closeExit) closeExitStreak++ else closeExitStreak = 0
            // Section 1: downgrade streak — только direct-пакеты ниже exit-порога
            if (isDirectPacket && inFoundOrClose && sFast != null && sFast < closeExit) {
                downgradeStreak++
            } else if (isDirectPacket) {
                downgradeStreak = 0
            }
            // Ретранслированные и burst_fade пакеты — не трогаем downgradeStreak
        }
        /* v5 P0: regime-счётчики — СВОИ (§1: FSM-счётчики foundRssiStreak /
           closeExitStreak / downgradeStreak не читаются и не пишутся).
           Только прямой принятый пакет. RECEDE-счётчик — для инвалидации hold. */
        if (isNewPacket && lastSampleDirect) {
            updateRegimeStreaks(sFast, nowMs)
            if (rssiTrend() == "RECEDE") regimeRecedeStreak++ else regimeRecedeStreak = 0
        }
        val blindFound = foundRssiStreak >= FOUND_RSSI_STREAK
        val closeCandidate = sFast != null && sFast >= (if (inClose) closeExit else closeEnter)
        val leaveClose = inClose && closeExitStreak >= CLOSE_EXIT_STREAK
        /* Section 1: dwell-гейт понижения из FOUND/CLOSE.
           Требования для downgrading:
           1. ≥ MODE_DOWNGRADE_DWELL_MS (15 с) в режиме
           2. ≥ MODE_DOWNGRADE_STREAK (6) consecutive DIRECT (hops==0) пакетов ниже порога */
        val dwellSatisfied = foundCloseEnteredMs > 0 &&
            (nowMs - foundCloseEnteredMs) >= MODE_DOWNGRADE_DWELL_MS
        val streakSatisfied = downgradeStreak >= MODE_DOWNGRADE_STREAK
        val downgradeAllowed = !inFoundOrClose || dwellSatisfied || streakSatisfied
        /* G2/G4/T3.3/R3: блокировка GO_TO.
           - FIELD_FIT: Δ-серия × DELTA_FAIL_MAX при ЛЮБОМ age (H1-фикс: убран
             age>60 гейт — он вечно обходил last-known координаты маяка без
             GNSS со свежими RTC-часами; дефект D3/D4).
           - ONE_TAP/DEFAULT: прежняя защита Δ-серия + age>60 с (T3.3: наклон
             не измерен, Δ-тест обвинил бы не GPS, а незнание наклона).
           Счётчик FIELD_FIT-only, поэтому для него age-гейт не нужен вовсе. */
        val goToBlocked = deltaFailStreak >= DELTA_FAIL_MAX && (
            calibration.calibrationSource == RssiCalibration.Source.FIELD_FIT ||
                (beacon.currentFix(nowMs)?.ageS ?: 0.0) > 60.0
            )
        mode = when {
            gpsFound || blindFound -> NavMode.FOUND
            fix != null && fix.sigmaM <= GO_TO_SIGMA_M && !goToBlocked -> NavMode.GO_TO
            closeCandidate && !leaveClose -> NavMode.CLOSE
            inClose && !leaveClose && downgradeAllowed -> NavMode.CLOSE
            /* Section 1: без dwell-гейта CLOSE/FOUND держится принудительно,
               пока не выполнены условия понижения. */
            inClose && !downgradeAllowed -> NavMode.CLOSE
            fix != null && fix.sigmaM <= 400.0 -> NavMode.GRADIENT
            else -> NavMode.COLD
        }
        if (mode != prevMode) {
            // Section 1: при входе в FOUND/CLOSE — фиксируем момент для dwell-гейта
            if (mode == NavMode.FOUND || mode == NavMode.CLOSE) {
                foundCloseEnteredMs = nowMs
                downgradeStreak = 0
            } else {
                foundCloseEnteredMs = 0L
            }
            /* Section 1: при FOUND↔CLOSE↔COLD переходах НЕ сбрасываем
               HotColdTracker, SpatialLocator — они живут между режимами. */
            modeSinceMs = nowMs
            Log.w(TAG, "mode: $prevMode→$mode sFast=$sFast sm=$sm dist=$dist foundStreak=$foundRssiStreak closeExit=$closeExitStreak downgrade=$downgradeStreak")
        }
        /* v5 P0: regime-слой поверх FSM. [mode] только ЧИТАЕТСЯ, не пишется (§1). */
        if (zonedArbiterEnabled) updateRegime(nowMs)

        // Пеленг: сырое направление от текущего источника — единый писатель
        // [publishBearing] в конце recompute применяет гистерезис источника
        // и круговой EMA (T5). Раньше bearing писался в трёх местах подряд
        // (computeBearing, updateBlind) без сглаживания — стрелка дрожала
        // между источниками («scan.result vs градиент» переключались каждый тик).
        val grad = gradient.estimate(calibration.sigmaR, nowMs)
        
        // Истечение теневого клина (wedge)
        if (wedgeBearing != null && (nowMs - wedgeBearingAtMs > 60_000L || 
            (grad != null && grad.reliable && grad.deltaDb > 3.0))) {
            wedgeBearing = null
            wedgeBearingAtMs = 0L
        }

        /* v5 P0: [nowMs] ОБЯЗАН передаваться явно. У [computeBearing] он есть
           параметром с дефолтом System.currentTimeMillis(), и на проде это
           эквивалентно — но FOUND-цепочка старит bestCell/latch по этому
           значению, поэтому без явной передачи офлайн-реплей (и любой тест на
           синтетических часах) получал «bestCell в 0 м, но шаг (a) не проходит»:
           nowMs − lastUpdatedMs считалось от реального wall-clock. */
        val rawBearing = computeBearing(mode, fix, dist, grad, estM, nowMs)
        // Слепой поиск по сигналу: фаза/azo/note для UI и подсказок. Активен,
        // когда включён blindMode ИЛИ у маяка нет достоверного GPS-фикса.
        // Возвращает сырой переопределённый азимут blind-арбитром (или null).
        val blindRaw = updateBlind(mode, fix, grad, estM, nowMs)
        // Относительный сектор (φ − курс): пересчитывается каждый тик 1 Гц и на
        // каждом пакете — при повороте на месте пакетов нет, а сектор меняется.
        updateRelative(nowMs)
        /* T3.3: расхождение независимых источников пеленга. Считаем ДО advice —
           расхождение обязано попасть в подсказку («повторите скан с другой
           точки»), а не остаться только в NavState. */
        updateBearingDivergence(fix, grad)
        // Единый писатель стрелки: гистерезис источника + сглаживание.
        // Raw-азимуты обоих писателей — для ARROW_TRACE (publishBearing
        // получает уже слитое значение, а трейсу нужны раздельные).
        lastRawNav = rawBearing
        lastRawBlind = blindRaw
        /* Block C: Hot/Cold — стрелка идёт ПРЯМО от blindRaw с подписью
           источника "hotcold", БЕЗ фолбэка на rawBearing (computeBearing):
           иначе FLAT (blindRaw = null) тихо откатывался бы на градиент и
           «РОВНО» рисовало бы стрелку, противореча advice. */
        /* v5 P0: regime-удержание — ЕДИНСТВЕННАЯ точка, где живёт якорь
           [lastValidArrowMs]. RUNNING-ветка не тронута (§1): [publishBearing]
           при Scan360.Phase.RUNNING делает early-return, поэтому regime-hold на
           поведение RUNNING не влияет (RunningArrowCharacterizationTest). */
        /* v5 P2 (§5 item 5): HotCold-авторитет только в BOOTSTRAP/NEAR_ZONE.
           В ZONE_GUIDE стрелку ведёт зона, а HOT_COLD остаётся плашкой
           («ТЕПЛЕЕ/ХОЛОДНЕЕ») — иначе сетка 10 м перебивала бы пространственную
           оценку там, где она точнее. */
        val hotColdAuthoritative = hotColdArrowActive &&
            (regime == Regime.BOOTSTRAP || regime == Regime.NEAR_ZONE)
        val liveArrow = if (hotColdAuthoritative) blindRaw else (blindRaw ?: rawBearing)
        /* Инвалидация hold (BOOT/NEAR/ZONE): RECEDE ≥ 2 прямых пакетов.
           PROXIMITY-латч эти правила НЕ инвалидирует (§3) — иначе стрелка
           умрёт у цели, что и есть чинимый дефект. */
        if (regimeRecedeStreak >= REGIME_RECEDE_INVALIDATE_STREAK) {
            invalidateArrowHold("recede")
            regimeRecedeStreak = 0
        }
        /* §3: linkLost → null + «вернитесь по треку». Писатель обнуляет bearing,
           но regime-слой об этом не знает — без явной инвалидации бейдж
           «удержание» остался бы при мёртвой стрелке (и PROXIMITY-латч,
           единственное исключение из инвалидации, здесь обязано уступить:
           RF-источник больше не отражает реальность). */
        if (linkLost) invalidateArrowHold("link-lost")
        val heldArrow = if (zonedArbiterEnabled) regimeArrow(liveArrow, nowMs) else liveArrow
        /* Держим — источник этого тика НЕ живой, поэтому hotcold-путь
           «немедленно скрыть при null» к удержанию не применяется: иначе
           FLAT/насыщение гасили бы стрелку ровно там, где она нужнее всего. */
        val holding = zonedArbiterEnabled && arrowHold != ArrowHold.NONE
        /* v5.2 §1: единый писатель без обходных подмен. В HOT_COLD-ветке и AUTO
           (ZONED_ARBITER == true) направление и источник приходят СТРОГО из
           RegimeArbiter.decideArrow (через [regimeArrow] → [regimeSource]):
           slew 30°/с (90°/с при |Δ|>120°) и regime-snap применяются ко всем
           переходам без исключения. sourceOverride == "hotcold" остаётся
           маркером «hotcold-источник мёртв → скрыть немедленно».
           Legacy-путь computeBearing/updateBlind («nav»/«blind») работает
           как прежде для SCAN_360 и ZONED_ARBITER == false. */
        when {
            holding -> publishBearing(heldArrow, nowMs)
            /* v5.2 §1: live-азимут публикуется БЕЗ подмены источника —
               bearingSource берётся из regimeSource (decision.source).
               sourceOverride == "hotcold" остаётся только для raw == null
               (немедленное скрытие мёртвого hotcold-источника). */
            hotColdAuthoritative ->
                publishBearing(
                    heldArrow, nowMs,
                    sourceOverride = if (heldArrow == null) "hotcold" else null,
                )
            else -> publishBearing(heldArrow, nowMs)
        }

        adviceText = buildAdvice(mode, prevMode, fix, dist, estM, sm, grad)
        /* v5 P3 (§6.3): advice режимного слоя. [regimeArrow] отработал ВЫШЕ
           (строкой выше), поэтому advice-строка режима уже известна.
           Приклеиваем её в КОНЕЦ: AdviceContractTest ассертит
           startsWith("ИДИТЕ К ТОЧКЕ GPS маяка") и contains(...) по FSM-веткам,
           а префикс трогать нельзя. Сейчас advice ставят только PROXIMITY
           (ADVICE_PROXIMITY) и ZONE_GUIDE без своей позиции — в остальных
           режимах null и текст не меняется. */
        regimeAdvice?.let { ra ->
            if (ra.isNotEmpty() && !adviceText.contains(ra)) adviceText += " · " + ra
        }

        // ── Задача B: область вероятности и «куда идти» ──
        updateRegion(fix, dist, estM, nowMs)
    }

    // ── T3.3: расхождение независимых источников пеленга ─────────────────

    /**
     * T3.3: попарная разница достоверных источников пеленга и счётчик
     * устойчивости. Источники:
     *  - φ результата скана (gate ≥ MEDIUM, окно не устарело);
     *  - пространственная оценка [SpatialLocator] (информативная, T3.2);
     *  - RayFix (≥2 луча сомкнулись в решение);
     *  - градиент (reliable, в пределах конуса достоверности).
     *
     * Физика: все четыре видят ОДИН и тот же маяк с ОДНОЙ точки. Разнос > 45°
     * означает, что хотя бы один канал врёт: мультипат в скане (φ уводится
     * отражением), ошибка калибровки/среды, разворот корпуса в момент замера.
     * Молча выбирать «лучший» нельзя — пользователь идёт в пустое место;
     * поэтому понижается уверенность и просится повторный скан.
     *
     * Устойчивость [SOURCE_DIVERGENCE_STREAK] тиков: одиночный мультипатный
     * выброс флага не поднимает.
     */
    private fun updateBearingDivergence(
        fix: BeaconTracker.BeaconFix?,
        grad: GradientTracker.Gradient?,
    ) {
        val sources = ArrayList<Double>(4)
        // 1. Результат скана: только достоверный gate и живое окно привязки.
        scan.result
            ?.takeIf {
                it.gate != Scan360.Gate.LOW && !compassUntrusted &&
                    !(it.passive && own != null && scan.windowStale(own!!.lat, own!!.lon))
            }
            ?.let { sources += it.bearingDeg }
        // 2. Пространственная оценка: только информативная (guard T3.2).
        spatialFix?.takeIf { it.informative && own != null }?.let {
            sources += Geo.bearing(own!!.lat, own!!.lon, it.lat, it.lon)
        }
        // 3. RayFix: решение есть — значит ≥2 луча сомкнулись.
        raySolution?.takeIf { own != null }?.let {
            sources += Geo.bearing(own!!.lat, own!!.lon, it.lat, it.lon)
        }
        // 4. Градиент: reliable и внутри конуса достоверности.
        grad?.takeIf { it.reliable }?.let {
            val range = smoothedRssi?.let { s ->
                if (s >= RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(s)
            } ?: fix?.let { f -> own?.let { o -> Geo.distance(o.lat, o.lon, f.lat, f.lon) } }
            if (range == null || range <= GRADIENT_CONE_M) sources += it.bearingDeg
        }

        var spread = 0.0
        for (i in sources.indices) {
            for (j in i + 1 until sources.size) {
                val d = Geo.angularDistance(sources[i], sources[j])
                if (d > spread) spread = d
            }
        }
        bearingSpreadDeg = spread
        if (sources.size < 2 || spread <= SOURCE_DIVERGENCE_DEG) {
            divergenceStreak = 0
            bearingDivergent = false
            bearingDivergenceNote = null
            return
        }
        divergenceStreak++
        if (divergenceStreak < SOURCE_DIVERGENCE_STREAK) return
        bearingDivergent = true
        bearingDivergenceNote =
            "ИСТОЧНИКИ ПЕЛЕНГА РАЗОШЛИСЬ НА ${"%.0f".format(spread)}° — " +
                "повторите скан с другой точки (сдвиг 20–30 м); пеленгатор держать ГОРИЗОНТАЛЬНО, " +
                "верхним торцом вперёд, антенна вертикально, положение крепления не менять"
        Log.w(TAG, "divergence: разнос=${"%.0f".format(spread)}° streak=$divergenceStreak")
    }

    /** Максимум попарной разницы достоверных пеленгов, градусы (T3.3). */
    private var bearingSpreadDeg: Double = 0.0

    /** Тиков подряд с разхождением > [SOURCE_DIVERGENCE_DEG]. */
    private var divergenceStreak = 0

    /**
     * PHYS-фикс (scan360-postfilter): тиков подряд, что φ скана расходится
     * с градиентом > [SCAN_ANTI_FLIP_DEG] (анти-флик переворота на оси тела).
     */
    private var scanAntiFlipStreak = 0

    /** Расхождение подтверждено (устойчиво ≥ [SOURCE_DIVERGENCE_STREAK] тиков). */
    var bearingDivergent: Boolean = false
        private set

    /** Текст подсказки о расхождении; null — расхождения нет. */
    var bearingDivergenceNote: String? = null
        private set

    // ── T5: единый писатель стрелки ─────────────────────────────────────────

    /**
     * Источник текущего bearing — для гистерезиса и UI.
     * RUNNING (стоп-и-смотри) пишется в [bearingSource] напрямую.
     */
    private var bearingSource: String? = null

    /** Источник стрелки для UI/тестов: «scan-target» / «nav» / «blind» / null. */
    val bearingSourceDebug: String? get() = bearingSource

    /** Тиков подряд, что новый источник удерживает преимущество. */
    private var sourceStreak = 0

    /**
     * Секция 0.3: текущая ось хвата из сервиса (+Y = плоский, −Z = вертикальный).
     * Обновляется из NavigatorService при каждом кадре компаса.
     * Используется в traceArrow для диагностики залипания оси.
     */
    var lastAxisFlat: Boolean? = null

    /** Сглаженный азимут стрелки (круговой EMA по времени), градусы. */
    private var bearingSmooth: Double? = null

    /**
     * true — стрелку в этом тике ведёт слепой арбитраж (для гистерезиса
     * источника «nav ↔ blind»). Выставляется в [updateBlind].
     */
    private var blindArrowActive = false

    /** Момент последнего применения сглаживания, мс (для slew-limit). */
    private var bearingSmoothMs = 0L

    // ── v5 P0: regime-слой — непрерывность стрелки ───────────────────────────
    //
    // Инвариант §3: в PROXIMITY стрелка НЕ гаснет никогда. FSM FOUND живёт
    // 60 с (FOUND_LATCH_MAX_AGE_MS), а полевой лог session-20261227-123436
    // показал: на FOUND последний опубликованный азимут был ~52 с назад, то есть
    // латч уже мёртв — и все 10 usable-пакетов CLOSE/FOUND ушли в null.
    //
    // Единый якорь [lastValidArrowMs] — момент последнего СВЕЖЕГО (не-hold)
    // азимута. Бюджет удержания per-regime: BOOT/NEAR/ZONE = REGIME_HOLD_TTL_MS,
    // PROXIMITY = PROXIMITY_LATCH_TTL_MS. Таймеры НЕ стекают: regime-hold
    // возвращает hold-азимут, пока age ≤ бюджет; [publishBearing] применяет
    // NULL_HOLD_MAX_MS только как под-лимит транзиентного null активного
    // источника и не добавляет удержание поверх regime-hold.

    /**
     * v5 P0: якорь удержания — момент последнего СВЕЖЕГО, не-hold азимута, мс.
     * 0 — ни одного валидного азимута за сеанс (hold не из чего брать).
     */
    private var lastValidArrowMs: Long = 0L

    /** v5 P0: азимут, зафиксированный в [lastValidArrowMs] (hold-кандидат). */
    private var lastValidArrowBearing: Double? = null

    /** v5 P0: текущий Regime (BOOTSTRAP до первого пересчёта). */
    private var regime: Regime = Regime.BOOTSTRAP

    /** v5 P0: чем именно держим стрелку сейчас (NONE — держим не чем). */
    private var arrowHold: ArrowHold = ArrowHold.NONE

    /**
     * v5.2 §1: источник решения [RegimeArbiter.decideArrow] последнего тика
     * (decision.source либо hold-причина). В HOT_COLD-ветке и AUTO при
     * включённом ZONED_ARBITER [publishBearing] публикует bearingSource
     * СТРОГО из него: конкретный источник («hotcold-approach», «zone», «gradient», …)
     * вместо legacy-меток «nav»/«blind»/«hotcold», и любой переход обязан пройти
     * через единый писатель со slew-limit и regime-snap.
     */
    private var regimeSource: String? = null

    /**
     * v5.2 §3 (спека v5.1 §3.5): авто-пассив — пассивный сбор «живой модели
     * круга» заводится БЕЗ нажатия кнопки, когда узел выбран
     * ([NavigatorService.selectNode] ставит true) и включается на принятом
     * прямом пакете при !blind-предикате и !RUNNING. Дефолт false —
     * поведение существующих advice-ассертов не меняется.
     */
    var autoPassiveCollect: Boolean = false

    /** v5 P0: серия прямых пакетов ≥ −45 дБм подряд (вход PROXIMITY). */
    private var regimeProxEnterStreak = 0

    /** v5 P0: серия прямых пакетов < −60 дБм подряд (выход из PROXIMITY). */
    private var regimeProxExitStreak = 0

    /** v5 P0: серия прямых пакетов ≥ −60 дБм подряд (вход NEAR по уровню). */
    private var regimeNearRssiStreak = 0

    /** v5 P0: серия прямых пакетов RECEDE подряд (инвалидация hold). */
    private var regimeRecedeStreak = 0

    /** v5 P0: момент входа в текущий Regime, мс (regime-snap, диагностика). */
    private var regimeSinceMs: Long = 0L

    /**
     * v5 P1: режим, для которого regime-snap УЖЕ был разрешён; null — движок
     * ещё ни разу не менял режим, то есть [regime] содержит ПЕРВИЧНУЮ
     * инициализацию, а не переход.
     *
     * Нужен, чтобы отделить «начало работы» от «смены режима»: см.
     * [regimeJustChanged].
     */
    private var regimeSnapped: Regime? = null

    /**
     * v5 P1: regime-snap — смена Regime в этом тике. [publishBearing] по этому
     * флагу пропускает источник НЕМЕДЛЕННО, минуя [SOURCE_SWITCH_STREAK] (5 тиков):
     * при смене режима приоритет источников меняется скачком, и ждать 5 тиков
     * подтверждения значило бы держать стрелку от СТАРОГО источника ещё 5 с после
     * смены режима (§9: задержка передачи при смене Regime ≤ 1 тик).
     * EMA/slew при этом СОХРАНЯЕТСЯ (адаптивный 90°/с при |Δ|>120°) — стрелка не
     * телепортируется, а доворачивается. Внутри одного Regime — обычный streak 5.
     */
    private var regimeJustChanged: Boolean = false

    /**
     * v5 P1: число раз, когда regime-snap ДЕЙСТВИТЕЛЬНО пропустил источник —
     * то есть [regimeJustChanged] был поднят и [publishBearing] применил новый
     * источник в этом же тике, минуя [SOURCE_SWITCH_STREAK].
     *
     * Чисто диагностический счётчик: на поведение не влияет. Нужен, потому что
     * [regimeJustChanged] потребляется внутри тика и извне его неobserv­ируемо —
     * без счётчика «snap ≤ 1 тик» (§9) проверялось бы только косвенно.
     * Растёт ТОЛЬКО при фактическом пропуске: первичная инициализация
     * (regimeSnapped == null) и смена источника внутри одного режима его не
     * увеличивают.
     *
     * ВАЖНО: этот счётчик меряет ПРИМЕНЕНИЕ, а не решение. Если в тике смены
     * режима источник не сменился ([publishBearing] вошёл в ветку `else`),
     * флаг гасится, но пропускать было нечего — счётчик не растёт. Поэтому
     * «snap ≤ 1 тик» по нему проверяется только на сценарии со СМЕНОЙ
     * источника; для самого РЕШЕНИЯ см. [regimeSnapArmedCount].
     */
    var regimeSnapCount: Int = 0
        private set

    /**
     * v5 P1: число раз, когда regime-snap был РАЗРЕШЁН — то есть [updateRegime]
     * поднял [regimeJustChanged] при фактическом переходе между РАЗНЫМИ
     * режимами после первичной инициализации.
     *
     * Отличается от [regimeSnapCount] тем, что меряет РЕШЕНИЕ, а не
     * применение: растёт в тике самой смены режима, независимо от того,
     * сменился ли в этом тике источник стрелки. Именно это и есть контракт §9
     * («задержка передачи при смене Regime ≤ 1 тик»): решение принимается в
     * тике смены, а не откладывается на [SOURCE_SWITCH_STREAK] тиков.
     *
     * Инвариант: [regimeSnapCount] ≤ [regimeSnapArmedCount] — пропустить
     * источник можно только тогда, когда это было разрешено.
     */
    var regimeSnapArmedCount: Int = 0
        private set

    /**
     * v5 P1: разрешён ли regime-snap в этом тике — только при ФАКТИЧЕСКОМ
     * переходе между РАЗНЫМИ режимами после первичной инициализации.
     *
     * Почему недостаточно `regime != prev`: на первом же тике после появления
     * spatialFix режим закономерно меняется BOOTSTRAP → ZONE_GUIDE, и это не
     * смена источника, а НАЧАЛО работы. Разрешить snap здесь означало бы
     * пропустить [SOURCE_SWITCH_STREAK] на первом тике и опубликовать стрелку
     * мгновенно — ровно то, от чего гистерезис источника и защищается
     * (BlindArbitrationTest.spatialAccurateWithUnreliableGradientDrivesArrow:
     * «первый тик: гистерезис»). Внутри одного режима флаг не поднимается вовсе.
     */

    /**
     * v5 P0: прямой ли ТЕКУЩИЙ пакет (hops == 0, замер принят) — ставится в
     * [onSample]. Нужен, потому что [recompute] вызывается и с тика 1 Гц, и из
     * [acceptBeaconPosition], где «текущего пакета» в принципе нет.
     */
    private var lastSampleDirect: Boolean = false

    /**
     * v5 P0: текущий Regime — для UI/тестов/SessionLog. Пишется только
     * [updateRegime]; FSM [mode] при этом не читается и не мутируется.
     */
    val currentRegime: Regime get() = regime

    /** v5 P0: чем держится стрелка сейчас — для UI (NONE|LAST|COURSE|PEAK). */
    val currentArrowHold: ArrowHold get() = arrowHold

    /**
     * v5 P0: возраст удержания, мс (0 — удержания нет). Считается от якоря
     * [lastValidArrowMs], а не от момента входа в hold: бюджет меряется от
     * последнего СВЕЖЕГО азимута, иначе hold продлевался бы сам собой.
     */
    val holdAgeMs: Long
        get() = if (lastValidArrowMs <= 0L) 0L
        else ((debugNowMs ?: System.currentTimeMillis()) - lastValidArrowMs).coerceAtLeast(0L)

    /**
     * v5 P0: бюджет удержания для текущего Regime, мс.
     * PROXIMITY — [PROXIMITY_LATCH_TTL_MS] (у цели стрелка обязана жить),
     * остальные — [REGIME_HOLD_TTL_MS].
     */
    private fun holdBudgetMs(): Long =
        if (regime == Regime.PROXIMITY) PROXIMITY_LATCH_TTL_MS else REGIME_HOLD_TTL_MS

    /**
     * v5 P0: обновить серию прямых пакетов для regime-гейтов.
     *
     * Вызывается ТОЛЬКО на прямом пакете (hops == 0) с принятым замером —
     * ретранслированные пакеты уровня локальной зоны не отражают. Счётчики
     * свои: FSM-счётчики (foundRssiStreak/closeExitStreak/downgradeStreak)
     * не читаются и не пишутся (инвариант §1).
     */
    private fun updateRegimeStreaks(sFast: Double?, nowMs: Long) {
        if (sFast == null) return
        // Вход PROXIMITY: прямые пакеты ≥ FOUND_RSSI_DBM (−45) подряд.
        if (sFast >= FOUND_RSSI_DBM) regimeProxEnterStreak++ else regimeProxEnterStreak = 0
        // Выход PROXIMITY: прямые пакеты < PROXIMITY_EXIT_DBM (−60) подряд.
        if (sFast < PROXIMITY_EXIT_DBM) regimeProxExitStreak++ else regimeProxExitStreak = 0
        // Вход NEAR по уровню: прямые пакеты ≥ REGIME_NEAR_RSSI_ENTER (−60).
        if (sFast >= REGIME_NEAR_RSSI_ENTER) regimeNearRssiStreak++ else regimeNearRssiStreak = 0
    }

    /**
     * v5 P0: пересчитать Regime и применить его правила удержания.
     *
     * Порядок решения — PROXIMITY → NEAR → ZONE → BOOTSTRAP (§4.1).
     * Вход/выход PROXIMITY — по своим счётчикам и FSM-состоянию, которое
     * только ЧИТАЕТСЯ (mode), не пишется.
     *
     * Инвалидация hold (BOOT/NEAR/ZONE): RECEDE ≥ 2 прямых пакетов, смена
     * Regime, завершение ручного скана, [resetForNode]. PROXIMITY-латч этими
     * правилами НЕ инвалидируется — иначе стрелка умрёт у цели.
     */
    private fun updateRegime(nowMs: Long) {
        val prev = regime
        /* v5 P1 (§4.1): решение о режиме — ЧИСТАЯ [RegimeArbiter.decideRegime].
           Раньше здесь была P0-заглушка с двумя состояниями (PROXIMITY /
           BOOTSTRAP): NEAR_ZONE и ZONE_GUIDE недостижимы были в принципе, то
           есть зонный гейт существовал только в чистом слое и в сим-колонках.
           Теперь прод и реплей считают режим ОДНОЙ функцией.

           Входы собираются тем же [arrowInputs], что и для [decideArrow], —
           две реализации сборки снимка неизбежно разъехались бы. */
        /* v5.1 (§3.6): анти-флик hotcold-flip'а — ЕДИНАЯ точка обновления.
           Порядок: observe ПЕРВЫЙ (наблюдение №2 нового направления уже
           разблокировано — [HotColdFlipGate.observe] фиксирует направление
           в этом же вызове), входы ([arrowInputs] → [debugSnapshot]) —
           ВТОРЫЕ: сим-колонка реплея и прод видят ОДИНОКОЕ решение гейта
           (production/replay parity, правка 1). Наблюдение №1 flip'а
           решение закрывает (streak 0→1 < 2) — первая дельта flip'а не
           ведёт стрелку. Это безопасно (правка 2): гейт влияет только на
           hotcold-кандидата стрелки, внутренние счётчики (regimeRecedeStreak,
           prox/near streaks) читают трекер/сырые пакеты напрямую. */
        hotColdFlipGate.observe(hotColdTracker.state)
        val inputs = arrowInputs(nowMs)
        regime = RegimeArbiter.decideRegime(
            inputs = inputs,
            nowMs = nowMs,
            currentRegime = prev,
            proxEnterStreak = regimeProxEnterStreak,
            proxExitStreak = regimeProxExitStreak,
            nearRssiStreak = regimeNearRssiStreak,
        )
        if (regime != prev) {
            regimeSinceMs = nowMs
            /* v5 P1: regime-snap — источник применится немедленно в
               [publishBearing] этого же тика (минуя SOURCE_SWITCH_STREAK).
               НЕ при первичной инициализации (regimeSnapped == null): до
               первого перехода источник у движка ещё не устоялся, и «смена»
               BOOTSTRAP → первый найденный режим обязана пройти обычный
               гистерезис SOURCE_SWITCH_STREAK. */
            if (regimeSnapped != null) {
                regimeJustChanged = true
                // §9: решение о немедленном применении источника принято в тике
                // самой смены режима — независимо от того, сменился ли там
                // источник стрелки (см. KDoc regimeSnapArmedCount).
                regimeSnapArmedCount++
            }
            regimeSnapped = regime
            /* Смена Regime инвалидирует hold — КРОМЕ входа в PROXIMITY:
               латч при входе обязан пережить смену режима (это и есть
               «стрелка не гаснет у цели»). */
            if (regime != Regime.PROXIMITY) invalidateArrowHold("regime-change")
            Log.w(TAG, "regime: $prev→$regime sFast=${inputs.fastS} " +
                "proxEnter=$regimeProxEnterStreak proxExit=$regimeProxExitStreak " +
                "nearRssi=$regimeNearRssiStreak mode=$mode " +
                "zoneDist=${"%.0f".format(inputs.zoneDistM ?: Double.NaN)} м " +
                "zoneSigma=${"%.0f".format(inputs.zoneSigmaM ?: Double.NaN)} м")
        }
    }

    /**
     * v5 P1: собрать [ArrowInputs] для [RegimeArbiter].
     *
     * Отличается от [debugSnapshot] (хук реплея) ровно одним полем:
     * [ArrowInputs.bearing] здесь — ЖИВОЙ азимут этого тика ([liveArrow]), а не
     * уже опубликованный [bearing]. Причина: [RegimeArbiter.proximity] отдаёт
     * `inputs.bearing` как «латч», и если подставить туда опубликованное
     * значение, удержание стало бы самодостаточным — якорь бы продлевался сам
     * собой, что прямо запрещено §3 («таймеры не стекают»). С живым значением
     * decider видит «источника нет» и удержание целиком остаётся движку.
     *
     * Чистое чтение: не мутирует состояние и не вызывает [recompute].
     */
    private fun arrowInputs(nowMs: Long, liveArrow: Double? = null): ArrowInputs {
        val snap = debugSnapshot(nowMs)
        return if (liveArrow == null) snap else snap.copy(bearing = liveArrow)
    }

    /**
     * v5 P0: сбросить hold (BOOT/NEAR/ZONE). PROXIMITY-латч не трогает.
     *
     * @param reason причина — для лога (регресс-диагностика «почему стрелка
     *   пропала»: без причины это неотличимо от «истёк бюджет»).
     */
    private fun invalidateArrowHold(reason: String) {
        if (regime == Regime.PROXIMITY && reason != "link-lost") return
        if (lastValidArrowBearing == null) return
        lastValidArrowBearing = null
        lastValidArrowMs = 0L
        arrowHold = ArrowHold.NONE
        /* v5 P1: бейдж гасим вместе с удержанием — иначе UI продолжал бы
           показывать «удержание» при уже мёртвой стрелке. */
        if (regimeBadge == BADGE_NO_BEARING) regimeBadge = null
        Log.w(TAG, "arrow-hold: инвалидирован ($reason)")
    }

    /**
     * v5 P0: значение стрелки с учётом regime-удержания — ЕДИНСТВЕННАЯ точка,
     * где живёт якорь [lastValidArrowMs].
     *
     * @param live   сырой азимут активного источника этого тика (null — источника нет)
     * @param nowMs  «сейчас» (детерминированно в реплее через [debugTick])
     * @return азимут к публикации; null — стрелки нет (бюджет истёк или латча не было)
     *
     * Правила (§3):
     *  - живой источник есть → якорь обновляется, удержания нет ([ArrowHold.NONE]);
     *  - источника нет → держим [lastValidArrowBearing], пока
     *    `nowMs − lastValidArrowMs ≤ [holdBudgetMs]()`;
     *  - бюджет истёк → якорь обнуляется, [ArrowHold.NONE], стрелки нет.
     *
     * Таймеры НЕ стекают: якорь двигается ТОЛЬКО свежим источником, поэтому
     * возврат hold-азимута сам по себе не продлевает удержание. В PROXIMITY
     * бюджет — [PROXIMITY_LATCH_TTL_MS] (5 мин), поэтому стрелка у цели не
     * гаснет; в BOOT/NEAR/ZONE — [REGIME_HOLD_TTL_MS] (20 с).
     */
    private fun regimeArrow(live: Double?, nowMs: Long): Double? {
        /* v5 P1 (§4.2): выбор ИСТОЧНИКА — чистая [RegimeArbiter.decideArrow].
           Раньше здесь был только учёт якоря: режим влиял на БЮДЖЕТ удержания,
           но не на то, КЕМ ведётся стрелка, то есть ZONE_GUIDE/NEAR_ZONE в
           проде не меняли приоритет источников вовсе. Теперь приоритет тот же,
           что в сим-колонке реплея, иначе метрики описывали бы код, которого
           в проде нет. */
        /* RUNNING (§1): [publishBearing] при Scan360.Phase.RUNNING делает
           early-return, поэтому решение арбитража на поведение RUNNING не
           влияет — но и якорь в этой ветке НЕ мутируем, чтобы
           RunningArrowCharacterizationTest остался зелёным без правок. */
        /* v5 P3: advice режима — значение ТЕКУЩЕГО тика. Сбрасываем до
           early-return RUNNING, иначе в RUNNING-ветке остался бы advice
           прошлого тика и приклеился к adviceText повторно. */
        regimeAdvice = null
        if (scan.phase == Scan360.Phase.RUNNING) {
            /* v5.2 §1: RUNNING-источник пишется явно — publishBearing в RUNNING
               делает early-return, и без этой строки bearingSource осталась бы
               от ДО-RUNNING legacy-источника («nav»/«blind»). */
            regimeSource = bearingSource ?: "scan-running"
            return live
        }
        val decision = RegimeArbiter.decideArrow(arrowInputs(nowMs, live), regime, nowMs)
        regimeBadge = decision.badge
        regimeAdvice = decision.advice
        /* PROXIMITY (§3): стрелка не гаснет никогда. decider в этом режиме
           отдаёт inputs.bearing (живой азимут этого тика), а если источника
           нет — null; тогда держим латч с бюджетом PROXIMITY_LATCH_TTL_MS.
           Любое «источника нет» здесь читается как «держи латч», а не «гаси». */
        /* v5 P1 (§4.2 против §1): в BOOTSTRAP список источников — МИНИМУМ,
           а не исчерпывающий whitelist. §4.2 перечисляет «ручной скан →
           HotCold → градиент» и запрещает лучи/пассив, но legacy-цепочка
           ([computeBearing]/[updateBlind]) дополнительно ведёт стрелку по
           RayFix, по результату скана и по spatialFix — и эти контракты
           закреплены тестами, которые §1 ЗАПРЕЩАЕТ править
           (NavigatorEngineTest.blindFollowsGoodRaysAboveScan,
           blindPrefersScanOverDegenerateRays, sourceSwitchRequiresStreak,
           GoToTest, HotColdGuidanceTest, BlindArbitrationTest,
           LinkLostAndRegionTest). Усечение этих источников обнулило бы
           стрелку в 20 тестах — это регрессия, а не зонный гейт.
           Поэтому decider в BOOTSTRAP задаёт ПРИОРИТЕТ своих источников, а
           когда его мнение отсутствует (null) — остаётся живой азимут
           legacy-цепочки. Конфликт зафиксирован в отчёте §10. */
        /* §3 («таймеры НЕ стекают»): в якорь засчитывается ТОЛЬКО живой
           источник этого тика. Раньше сюда подмешивался lastValidArrowBearing
           во всех режимах — и удержание продлевало САМО СЕБЯ: якорь каждый
           тик двигался на hold-азимут, возраст никогда не рос, бюджет
           удержания не истекал никогда. Именно это ломало
           ContinuousArrowTest (holdAgeMs == 0 при мёртвых источниках).
           Теперь hold целиком остаётся нижней ветке. */
        /* v5 P1: в PROXIMITY [RegimeArbiter.proximity] отдаёт ЖИВЫМ только
           свежий ближний азимут (bestCell в коридоре 5…20 м либо свежий
           ручной скан) и null во всех остальных случаях — поэтому сюда
           подмешивать [live] нельзя: это вернуло бы самодостаточное
           удержание (§3 «таймеры не стекают»). В BOOTSTRAP список источников
           §4.2 — МИНИМУМ, и когда мнение decider'а отсутствует, остаётся
           живой азимут legacy-цепочки (см. KDoc выше). */
        val chosen = if (regime == Regime.BOOTSTRAP && decision.bearing == null) {
            live
        } else {
            decision.bearing
        }
        if (chosen != null) {
            lastValidArrowBearing = chosen
            lastValidArrowMs = nowMs
            arrowHold = ArrowHold.NONE
            /* v5.2 §1: источник решения для publishBearing. В BOOTSTRAP при
               null-мнении decider'а ведёт legacy-живой азимут — там остаётся
               прежнее имя источника (publishBearing выводит его сам). */
            regimeSource = decision.source
            return chosen
        }
        val hold = lastValidArrowBearing
        if (hold == null) {
            arrowHold = ArrowHold.NONE
            regimeSource = decision.source
            return null
        }
        if (nowMs - lastValidArrowMs > holdBudgetMs()) {
            /* Бюджет истёк: bearing = null, arrowHold = NONE, бейдж «НЕТ ПЕЛЕНГА».
               Писатель удержание поверх regime-hold НЕ добавляет. */
            lastValidArrowBearing = null
            lastValidArrowMs = 0L
            arrowHold = ArrowHold.NONE
            regimeBadge = BADGE_NO_BEARING
            Log.w(TAG, "arrow-hold: бюджет истёк (regime=$regime)")
            return null
        }
        arrowHold = ArrowHold.LAST
        /* v5.2 §1: удержание подписывается источником РЕШЕНИЯ (decision.source),
           а не legacy-меткой прошлого живого источника. */
        regimeSource = decision.source
        return hold
    }

    /**
     * v5 P1: бейдж regime-слоя для UI («НЕТ ПЕЛЕНГА» / «НЕТ СВОЕЙ ПОЗИЦИИ» /
     * «МАЯК МОЛЧИТ»). null — бейджа нет. Заполняется в [regimeArrow],
     * читается в [state] (P3: NavState.arrowBadge).
     */
    var regimeBadge: String? = null
        private set

    /** v5 P1: advice regime-слоя (PROXIMITY: «МАЯК В 5–15 М …»); null — нет. */
    var regimeAdvice: String? = null
        private set

    /** v5 P0: момент входа в текущий Regime, мс — тесты regime-snap и диагностика. */
    val regimeSinceDebug: Long get() = regimeSinceMs

    /**
     * Применить bearing ОДИН раз в конце recompute:
     *  - RUNNING («стоп-и-смотри»): стрелка = целевой бин НЕМЕДЛЕННО,
     *    без EMA — пользователь замирает на команде, задержка запрещена;
     *  - иначе: смена источника только после [SOURCE_SWITCH_STREAK] тиков
     *    преимущества (гистерезис против дрожания scan↔градиент) +
     *    круговой EMA α = [BEARING_EMA_ALPHA] c slew-limit ≥30°/с
     *    (разворот не отстаёт >1 с).
     */
    private fun publishBearing(raw: Double?, nowMs: Long, sourceOverride: String? = null) {
        if (scan.phase == Scan360.Phase.RUNNING) {
            /* v5.4 FIX 1.1: явный SCAN_360 — стрелка НЕМЕДЛЕННО ведёт на
               целевой сектор (scanPrompt.targetDeg): команда оператору,
               публикация без EMA/slew и без гистерезиса источника.
               lastValidFoundBearing* НЕ трогаем: сектор — команда оператору,
               а не пеленг на маяк; FOUND-якорь скан не обновляет.
               HOT_COLD/AUTO: прежний early-return ниже — без изменений. */
            if (arrowMode == ArrowMode.SCAN_360) {
                val tgt = scanPrompt?.targetDeg
                if (tgt != null) {
                    val prev = bearing
                    bearing = tgt
                    bearingSmooth = tgt
                    bearingSmoothMs = nowMs
                    bearingSource = "scan-target"
                    sourceStreak = 0
                    traceArrow(nowMs, "scan-target", prev, false)
                }
                return
            }
            /* Hotfix 0.3: скан RUNNING больше НЕ пишет bearing.
               scanPrompt.targetDeg уходит в NavState.scanTargetBearingDeg
               (UI-кольцо секторов), но стрелка ведёт прежним источником.
               Return early — bearing остаётся тем, что вычислил
               computeBearing/updateBlind в этом же тике. */
            return
        }
        if (raw == null) {
            // Immediate hide on FLAT for hotcold source
            if (sourceOverride == "hotcold") {
                bearing = null
                bearingSmooth = null
                bearingSource = null
                sourceStreak = 0
                return
            }
            /* Задача A: при потере связи стрелка не имеет права держать
               старый RF-источник — нет оценки → bearing = null. Стрелка
               ВСЕГДА только на маяк, НИКОГДА на точку контакта/трек. */
            if (linkLost) {
                bearing = null
                bearingSmooth = null
                bearingSource = null
                sourceStreak = 0
            } else if ((bearingSource == "blind" || bearingSource == "hotcold" ||
                    bearingSource?.startsWith("hotcold-") == true) &&
                nowMs - lastRealBlindMs > 45_000L) {
                /* Stale-arrow guard: blind bearing hasn't been real for 45 s —
                   clear so the UI doesn't show a synthetic zig-zag direction.
                   v5.2: hotcold в regime-источниках ведёт под метками
                   "hotcold-approach"/"hotcold-recede". */
                bearing = null
                bearingSmooth = null
                bearingSource = null
                sourceStreak = 0
                if (blindNote.isEmpty() || !blindNote.startsWith("модель круга сброшена")) {
                    blindNote = "идите прямой ногой 25–30 м для замера градиента"
                }
            }
            // Transient raw == null (not linkLost): keep bearingSource and
            // sourceStreak so a one-tick dropout doesn't trigger a false
            // source switch stall (SOURCE_SWITCH_STREAK delay).
            return
        }
        // Источник: v5.2 §1 — единый писатель. В HOT_COLD-ветке и AUTO при
        // включённом ZONED_ARBITER источник СТРОГО из regime-решения
        // (regimeSource); legacy-метки "nav"/"blind" остались только для
        // SCAN_360 и ZONED_ARBITER == false.
        val source = sourceOverride ?: regimeSource
            ?: if (blindArrowActive) "blind" else "nav"
        /* Задача A: при потере связи запрещены ВСЕ живые RF-источники
           (скан, градиент, blind-совет), но РАЗРЕШЕНЫ координатные оценки
           (GPS маяка, RayFix, SpatialLocator). computeBearing уже делает
           всю фильтрацию — если он вернул значение при linkLost, значит
           это координатный источник. */
        val isCoordinateSource = linkLost && (
            (mode == NavMode.GO_TO && beacon.currentFix() != null) || // GPS маяка
            (raySolution != null && own != null) || // RayFix
            (spatialFix != null && own != null) // SpatialLocator
        )
        if (linkLost && !isCoordinateSource) {
            bearing = null
            bearingSmooth = null
            bearingSource = null
            sourceStreak = 0
            return
        }
        val prev = bearingSmooth
        val switching = source != bearingSource
        if (switching) {
            sourceStreak++
            /* v5 P1: regime-snap — при смене Regime источник применяется
               немедленно, минуя SOURCE_SWITCH_STREAK. scanJustFinished — прежний
               bypass после DONE скана; оба флага потребляются ниже. */
            if (sourceStreak < SOURCE_SWITCH_STREAK && !scanJustFinished && !regimeJustChanged) {
                // Преимущество нового источника ещё не подтверждено —
                // держим предыдущий (уже сглаженный) курс.
                bearing = prev
                Log.d(TAG, "BEARING_SRC hold: src=$source prevSrc=$bearingSource streak=$sourceStreak raw=$raw final=$bearing")
                return
            }
            sourceStreak = 0
            bearingSource = source
            // Immediate snap after Scan360 DONE / regime change: consume bypass flags.
            if (scanJustFinished) {
                scanJustFinished = false
            }
            if (regimeJustChanged) {
                regimeJustChanged = false
                // §9: источник применён в тике смены режима — snap засчитан.
                regimeSnapCount++
            }
        } else {
            sourceStreak = 0
            if (scanJustFinished) {
                scanJustFinished = false
            }
            if (regimeJustChanged) {
                regimeJustChanged = false
            }
        }
        val smoothed = if (prev == null) {
            raw
        } else {
            val dtMs = (nowMs - bearingSmoothMs).coerceAtLeast(0L)
            val d = ((raw - prev + 540.0) % 360.0) - 180.0
            /* Фикс 2.1: при |d| > 120° — разворот через 180°: увеличенный
               slew-limit 90°/с вместо штатного 30°/с, чтобы разворот не
               телепортировался за 1 кадр и не растягивался на 10 с. */
            val slewDps = if (abs(d) > 120.0) 90.0 else BEARING_MAX_SLEW_DPS
            val maxStep = slewDps * dtMs / 1000.0
            val step = d * BEARING_EMA_ALPHA
            val applied = if (abs(step) > maxStep) Math.signum(step) * maxStep else step
            (prev + applied + 360.0) % 360.0
        }
        bearingSmooth = smoothed
        bearingSmoothMs = nowMs
        bearing = smoothed
        /* v5.3 Section 6: latch the smoothed bearing whenever it is published
           outside FOUND, so the FOUND chain step (c) always has a recent,
           already-smoothed direction to fall back on. */
        if (mode != NavMode.FOUND) {
            lastValidFoundBearing = smoothed
            lastValidFoundBearingMs = nowMs
        }
        traceArrow(nowMs, source, prev, switching)
    }

    // ── ARROW_TRACE: трейс писателя стрелки (полевая отладка 24.12) ───────

    /** Raw-азимут «nav»-ветки (computeBearing) последнего тика — для трейса. */
    private var lastRawNav: Double? = null

    /** Raw-азимут blind-арбитража (updateBlind) последнего тика — для трейса. */
    private var lastRawBlind: Double? = null

    /**
     * Ключ последней напечатанной строки ARROW_TRACE — дедупликация: печатаем
     * только если изменилось source / final (±2°) / switched, иначе logcat
     * засоряется однотипными тиками.
     */
    private var lastArrowTraceKey: String? = null

    /** Кольцевой буфер последних ARROW_TRACE-строк — для UI без adb. */
    private val arrowTrace = ArrayDeque<String>()

    /** Последние ARROW_TRACE-строки (свежие в конце, ≤ 10) — для UI/диагностики. */
    val arrowTraceDebug: List<String> get() = arrowTrace.toList()

    private fun fmtDeg(v: Double?): String = v?.let { "%.0f".format(it) } ?: "null"

    /**
     * Трейс КАЖДОГО publishBearing: источник, raw-азимуты nav/blind, final,
     * prev, streak, дельта направления и флаг переключения. Ключевой полевой
     * сигнал: switched=YES с delta_deg ≈ ±180° — тот самый «резко назад».
     */
    private fun traceArrow(nowMs: Long, source: String, prev: Double?, switching: Boolean) {
        val final = bearing
        val delta = if (prev != null && final != null) {
            var d = final - prev
            while (d > 180) d -= 360
            while (d < -180) d += 360
            "%.0f".format(d)
        } else "n/a"
        // Дедупликация ±2°: final квантуется до 2°-сетки; switched всегда печатается.
        val gridKey = "$source|${final?.let { (it / 2.0).toInt() }}|$switching"
        if (gridKey == lastArrowTraceKey && !switching) return
        lastArrowTraceKey = gridKey
        val line = buildString {
            append("t=").append(nowMs / 1000)
            append(" src=").append(source)
            append(" raw_nav=").append(fmtDeg(lastRawNav))
            append(" raw_blind=").append(fmtDeg(lastRawBlind))
            append(" final=").append(fmtDeg(final))
            append(" prev=").append(fmtDeg(prev))
            append(" streak=").append(sourceStreak)
            append(" blindActive=").append(blindArrowActive)
            append(" delta_deg=").append(delta)
            append(" switched=").append(if (switching) "YES" else "no")
            append(" axis=").append(lastAxisFlat?.let { if (it) "+Y" else "−Z" } ?: "?")
        }
        arrowTrace.addLast(line)
        while (arrowTrace.size > 10) arrowTrace.removeFirst()
        Log.d(TAG, "ARROW_TRACE: $line")
        // v5.2 §3: строка ARROW_TRACE видна и в полевом .jsonl —
        // все переключения источников и дельты углов.
        arrowTraceSink?.invoke(line)
    }

    /**
     * Пересчитать слепую фазу/азимут/пояснение. Вызывается каждый recompute.
     * В klючённом blindMode GPS-фикс маяка намеренно игнорируется.
     */
    private fun updateBlind(
        mode: NavMode,
        fix: BeaconTracker.BeaconFix?,
        grad: GradientTracker.Gradient?,
        estM: Double?,
        nowMs: Long,
    ): Double? {
        val blindActive = blindMode || (fix == null || fix.sigmaM > 400.0)
        if (!blindActive) {
            blindPhase = null
            blindEstDistanceM = null
            blindNote = ""
            return null
        }
        val o = own

        /* Fix 6: sliding passive window — RE-ANCHOR instead of full reset
           when drift is between driftThresholdM and 150 m (and acc ≤ 35 m).
           Full clear only on drift > 150 m or own.accuracyM > 35.0. */
        if (scan.result?.passive == true && o != null && scan.windowStale(o.lat, o.lon)) {
            val thrM = scan.driftThresholdM
            val driftM = Geo.distance(
                scan.collectAnchorLat, scan.collectAnchorLon, o.lat, o.lon,
            )
            val accM = o.accuracyM
            if (driftM > 150.0 || accM > 35.0f) {
                scan.startCollecting(nowMs, keepResult = false, lat = o.lat, lon = o.lon)
                blindNote = "модель круга сброшена: ушли >${"%.0f".format(thrM)} м — доберите оборотом"
                Log.w(TAG, "passive-reset: drift=${"%.0f".format(driftM)} м — full clear")
            } else {
                val kept = scan.reAnchorWindow(nowMs, o.lat, o.lon)
                blindNote = "модель круга переякорена: ушли >${"%.0f".format(thrM)} м — " +
                    "сохранено $kept замеров (80 м / 120 с)"
                Log.w(TAG, "passive-reanchor: drift=${"%.0f".format(driftM)} м, kept=$kept")
            }
        }

        val scanR = scan.result
        /* Commit 2: рекомендация получает ОБА условия отсечения скана —
           ось тела (явное вето, не только через confidence) и свежесть
           MANUAL-результата. recommend() ниже лучей/градиента по приоритету,
           но его note/фаза видны в UI — несогласованность «стрелка по
           градиенту, а подсказка веди по скану» была бы регрессией. */
        val scanStaleForRec = scanR != null && !scanR.passive && scanManualResultStale(estM)
        val rec = blindLocator.recommend(
            scanBearing = scanR?.takeIf { !it.shadowSuspect && !scanStaleForRec }?.bearingDeg,
            scanConfidence = scanR?.confidence ?: 0.0,
            gradientBearing = grad?.bearingDeg,
            gradientReliable = grad?.reliable == true && !compassUntrusted,
            smoothedRssi = smoothedRssi,
            rssiEstM = estM,
            headingDeg = headingDeg,
            scanShadowSuspect = scanR?.shadowSuspect == true,
        )
        blindPhase = rec.phase
        blindEstDistanceM = rec.estDistanceM
        // Не затираем честный «passive reset» нотис общей фразой recommend.
        if (!blindNote.startsWith("модель круга сброшена")) blindNote = rec.note

        /* Block C: Hot/Cold guidance + ArrowMode branching.
           HOT_COLD: drive arrow from HotColdTracker + headingDeg (only when blindMode is explicitly set).
           SCAN_360: arrow follows scan prompt/result; no HotColdTracker.
           AUTO: bypass HotColdTracker, use multi-source arbitration below. */
        hotColdArrowActive = false
        when (arrowMode) {
            /* v5.3 Section 5: HOT_COLD arrow. Text states (hotColdStateForUi /
               hotColdDeltaForUi / blindNote) are computed in ALL cases; the arrow
               itself is only driven by two GNSS-backed sources, and in every other
               case hotColdArrowActive stays FALSE so publishBearing falls back to
               spatial/scan/gradient (the arrow hides only when ALL are null).
               Field failure 20261226: the old branch claimed hotColdArrowActive=true
               on FLAT/stationary and returned null, which suppressed the arrow even
               at S=-24 dBm. */
            ArrowMode.HOT_COLD -> {
                if (blindActive && mode != NavMode.FOUND && scan.phase != Scan360.Phase.RUNNING) {
                    val best = hotColdTracker.bestCell(nowMs)
                    if (hotColdTracker.deltaDb == null) {
                        // First ~60 s before both windows fill.
                        blindNote = "СБОР БАЗЫ ТЕПЛО/ХОЛОД (пройдите ~40 м) — идите прямо"
                        hotColdArrowActive = false
                        return null
                    }
                    val hcState = hotColdTracker.state
                    val hcDelta = hotColdTracker.deltaDb!!
                    /* v5.1 (§3.6) ПРАВКА 1 (прод-паритет): UI-плашка
                       hotColdStateForUi/hotColdDeltaForUi остаётся МГНОВЕННОЙ,
                       но сам КАНДИДАТ стрелки ниже (when(hcState)) проходит
                       через тот же [HotColdFlipGate.allowed], что и
                       ArrowInputs.hotColdState в сим-колонке реплея:
                       flip APPROACH↔RECEDE не подтверждён — стрелка не
                       разворачивается на ~180° (правка 1: иначе гейт чинил
                       бы только симуляцию, а телефон продолжил бы флипаться).
                       Внутренние счётчики (regimeRecedeStreak и т.п.)
                       гейтом НЕ гейтятся — они читают трекер напрямую. */
                    val hcLeadAllowed = hotColdFlipGate.allowed(hcState)
                    hotColdStateForUi = hcState.name
                    hotColdDeltaForUi = hcDelta

                    /* v5.3 §2: ШУМОВОЙ ПОЛ. Уровень ниже RSSI_EST_FLOOR_DBM
                       (−140 дБм) — данные неинформативны: hotcold-кандидат
                       (обе ветки APPROACH/RECEDE) не ведёт стрелку, градиент
                       и пассив тоже (входы [debugSnapshot] гасятся ниже).
                       ZONE_GUIDE остаётся активен — координатный источник
                       по накопленным точкам журнала не зависит от уровня. */
                    val sm = smoothedRssi                    // локальный val — smart-cast работает
                    val belowNoiseFloor = sm != null && sm < RSSI_EST_FLOOR_DBM
                    if (belowNoiseFloor) {
                        val sFloor = sm!!
                        blindNote = "СИГНАЛ НИЖЕ ШУМОВОГО ПОЛА (${"%.0f".format(sFloor)} дБм): …"
                        hotColdArrowActive = false
                        return null
                    }

                    /* Saturation: the target is within a few metres — the diagram is
                       flat by physics, so the only useful action is to pivot in place
                       and look for the peak. Never advise "РОВНО — смените направление". */
                    val saturated = mode == NavMode.FOUND ||
                        (hotColdTracker.currMedianDb ?: Double.NEGATIVE_INFINITY) >= SATURATION_ADVICE_DBM
                    if (saturated) {
                        blindNote = "МАЯК РЯДОМ (~5-15 м, насыщение) — повернитесь на месте, ищите пик"
                        hotColdArrowActive = false
                        return null
                    }

                    when {
                        !hcLeadAllowed -> {
                            /* v5.1 (§3.6): flip не подтверждён — кандидат
                               заглушён; стрелку держит regime-hold
                               (окно подтверждения ~12 с < REGIME_HOLD_TTL_MS
                               20 с — дырки в стрелке нет). */
                            hotColdArrowActive = false
                            return null
                        }
                        /* v5.3 §1/§3: RECEDE ведёт стрелку на bestCell ТОЛЬКО
                           при подтверждённом развороте — тот же гейт, что в
                           [RegimeArbiter.hotCold] (n ≥ 3, dist ≥ 8 м, клетка
                           не старше 5 мин, surplus ≥ 6 дБ и подтверждение
                           вторым источником: согласованный азимут зоны/лучей/
                           градиента/пассива ЛИБО dist ≥ 30 м + surplus ≥ 10 дБ).
                           Иначе стрелку держит regime-hold (yanтарное
                           удержание), advice честно говорит «НЕ подтверждён». */
                        hcState == HotColdTracker.State.RECEDE -> {
                            val smR = smoothedRssi
                            val ob = o
                            val confirmed = if (ob != null && best != null &&
                                best.n >= RegimeArbiter.RECEDE_CONFIRM_MIN_N &&
                                best.distanceM(ob.lat, ob.lon) >= RegimeArbiter.RECEDE_CONFIRM_MIN_DIST_M &&
                                nowMs - best.lastUpdatedMs <= RegimeArbiter.RECEDE_CONFIRM_MAX_CELL_AGE_MS &&
                                smR != null &&
                                best.medianSdb - smR >= RegimeArbiter.RECEDE_CONFIRM_SURPLUS_DB
                            ) {
                                val cellBrg = Geo.bearing(ob.lat, ob.lon, best.latCenter, best.lonCenter)
                                val cellDist = best.distanceM(ob.lat, ob.lon)
                                val surplus = best.medianSdb - smR
                                val corroborated = listOfNotNull(
                                    spatialFix?.takeIf { spatialFix!!.informative && !spatialFix!!.bimodal }
                                        ?.let { Geo.bearing(ob.lat, ob.lon, it.lat, it.lon) },
                                    raySolution?.takeIf { rayFix.size() >= 3 &&
                                        raySolution!!.sigmaMajorM <= 150.0 &&
                                        raySolution!!.baseSpreadDeg >= 30.0 }?.let {
                                        blindLocator.bearingToFix(ob.lat, ob.lon, it, true)
                                    },
                                    grad?.takeIf { it.reliable && !compassUntrusted }?.bearingDeg,
                                    passiveBearingForArrow(),
                                ).any { Geo.angularDistance(cellBrg, it) <= RegimeArbiter.RECEDE_CONFIRM_AGREE_DEG }
                                val gridConfident = cellDist >= RegimeArbiter.RECEDE_CONFIRM_GRID_DIST_M &&
                                    surplus >= RegimeArbiter.RECEDE_CONFIRM_GRID_SURPLUS_DB
                                if (corroborated || gridConfident) cellBrg else null
                            } else null
                            if (confirmed != null) {
                                val distM = best!!.distanceM(o!!.lat, o!!.lon)
                                blindNote = "РАЗВОРОТ к пику ~${"%.0f".format(distM)} м (подтверждён зоной/градиентом)"
                                blindArrowActive = true
                                hotColdArrowActive = true
                                lastRealBlindMs = nowMs
                                return confirmed
                            }
                            blindNote = "ХОЛОДНЕЕ (${"%.1f".format(hcDelta)} дБ) — разворот НЕ подтверждён: " +
                                "остановитесь, змейка ±2 м или СКАН 360°; стрелка держит последнее направление"
                            hotColdArrowActive = false
                            return null
                        }
                        /* APPROACH while moving with a reliable course: keep the
                           current course — the grid already says we are closing in. */
                        hcState == HotColdTracker.State.APPROACH -> {
                            val spd = own?.speedMps ?: 0f
                            val course = ownCourseDeg
                            if (spd >= 0.6f && course != null && !compassUntrusted) {
                                blindNote = "ТЕПЛЕЕ (+${"%.1f".format(hcDelta)} дБ) — держите направление"
                                blindArrowActive = true
                                hotColdArrowActive = true
                                lastRealBlindMs = nowMs
                                return course
                            }
                            blindNote = "ТЕПЛЕЕ (+${"%.1f".format(hcDelta)} дБ) — держите направление"
                            hotColdArrowActive = false
                            return null
                        }
                        else -> {
                            /* v5.3: never claim the arrow here — let spatial/scan/gradient
                               drive it (no bearing returned). Wording depends on whether
                               both windows are actually populated. */
                            val windowsReady = hotColdTracker.lastModeUsed != "NONE"
                            blindNote = if (windowsReady) {
                                "РОВНО — пройдите 25 м прямо или сделайте СКАН 360°"
                            } else {
                                "СБОР БАЗЫ ТЕПЛО/ХОЛОД (пройдите ~40 м) — идите прямо"
                            }
                            hotColdArrowActive = false
                            return null
                        }
                    }
                } else {
                    hotColdStateForUi = null
                    hotColdDeltaForUi = null
                }
            }
            ArrowMode.SCAN_360 -> {
                hotColdStateForUi = null
                hotColdDeltaForUi = null
                if (scan.phase == Scan360.Phase.RUNNING) {
                    blindArrowActive = false
                    return null
                }
                if (scan.phase == Scan360.Phase.DONE) {
                    val scanRes = scan.result
                    /* v5.5 (ФИКС 2): parity с гейтами computeBearing/updateBlind —
                       явный SCAN_360 не должен публиковать φ, который AUTO-ветка
                       отклонила бы (ось тела / низкая уверенность / уход от точки). */
                    val scanEstM = smoothedRssi?.let {
                        if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
                    }
                    if (scanRes != null && scanRes.gate != Scan360.Gate.LOW && !compassUntrusted &&
                        !scanRes.shadowSuspect &&
                        scanRes.confidence > BlindLocator.SCAN_MIN_CONFIDENCE &&
                        !scanManualResultStale(scanEstM)
                    ) {
                        blindNote = "СКАН 360° завершён — φ=${"%.0f".format(scanRes.bearingDeg)}°"
                        blindArrowActive = true
                        return scanRes.bearingDeg
                    }
                    if (scanRes != null && scanRes.gate != Scan360.Gate.LOW) {
                        val reason = when {
                            scanRes.shadowSuspect -> "ось тела ±180°"
                            scanRes.confidence <= BlindLocator.SCAN_MIN_CONFIDENCE ->
                                "низкая уверенность ${"%.2f".format(scanRes.confidence)}"
                            else -> "ушли от точки скана"
                        }
                        blindNote = "СКАН 360°: φ=${"%.0f".format(scanRes.bearingDeg)}°, но $reason — " +
                            "СТРЕЛКА НЕ ИЗМЕНЕНА, повторите со сдвигом 20–30 м"
                    }
                    blindArrowActive = false
                    return null
                }
                blindArrowActive = false
                return null
            }
            ArrowMode.AUTO -> {
                hotColdStateForUi = null
                hotColdDeltaForUi = null
            }
        }

        // Приоритет слепых направлений: живой пик/модель скана > оценка
        // пересечения лучей > градиент. FOUND (цель рядом) — стрелку не ведём.
        /* Идёт Скан-360°: стрелку держит computeBearing (целевой бин) —
           слепой поиск её сейчас не подменяет, иначе пользователь получал бы
           две конкурирующие команды одновременно. */
        if (mode != NavMode.FOUND && scan.phase != Scan360.Phase.RUNNING) {
            /* Слепой арбитраж (T4). Приоритеты и их обоснование:
               1. ЛУЧИ (RayFix) ведут стрелку ТОЛЬКО при ≥3 лучах, разносе базы
                  ≥30° и σ ≤ 150 м: вырожденный rayFix (2 почти параллельных
                  луча, тонкая база) раньше ПЕРЕБИВАЛ φ скана — стрелка прыгала
                  на десятки градусов после DONE. С σ-гейтом лучи — это уже
                  координатная оценка, и она надёжнее углового φ.
               2. СКАН/пассивная модель (confidence > 0.3) — следующий
                  приоритет; stale passive-результат отсеивается (windowStale, T3).
               3. ГРАДИЕНТ — с cone/wedge-защитами (как в computeBearing):
                  только внутри GRADIENT_CONE_M и не против теневого клина.
                  Раньше в слепом режиме градиент шёл без cone/wedge — мёртвая
                  защита: клин «цель позади движения» игнорировался. */
            val raysOk = raySolution != null && rayFix.size() >= 3 &&
                raySolution!!.sigmaMajorM <= 150.0 && raySolution!!.baseSpreadDeg >= 30.0
            val fixBrg = if (raysOk) {
                o?.let { blindLocator.bearingToFix(it.lat, it.lon, raySolution, true) }
            } else null
            val gradOk = grad != null && grad.reliable && !headingFusionUnreliable && !compassUntrusted &&
                (estM ?: Double.MAX_VALUE) <= GRADIENT_CONE_M &&
                !(wedgeBearing != null && Geo.angularDistance(grad.bearingDeg, wedgeBearing!!) < 90.0)
            val gradBrg = if (gradOk) grad.bearingDeg else null
            /* PHYS-фикс (scan360-postfilter): анти-флик φ скана vs градиент.
               Полевой провал: «Пик 360°: 206°» → «Пик 360°: 20°» — флип на
               ~186°. Модель m(θ)=a+A·cosθ+B·sinθ без тени тела на дистанции,
               где depth ≪ модуляции хвата, лочится на ось тела → φ±180°.
               Устойчивый (streak ≥ SCAN_ANTI_FLIP_STREAK тиков) разнос φ vs
               градиента > 135° → скан-результат отклоняется, стрелка по
               градиенту; честная нота просит повторить скан с другой точки. */
            /* Commit 2: скан участвует в арбитраже ТОЛЬКО если
               а) не ось тела (!shadowSuspect) И уверенность > порога — раньше
                  проверялся только confidence, что косвенно отсекало shadow
                  (conf=0.25 < 0.3), но связь была неявной: при снижении
                  SCAN_MIN_CONFIDENCE отсечение исчезло бы unnoticed;
               б) MANUAL-результат не устарел (уход от заморженного якоря
                  finish() дальше порога ИЛИ возраст > 10 мин) — полевой
                  провал: ошибочный пик + уход 300 м держали стрелку на
                  фантоме вместо живого градиента. */
            val rawScanBrg = scanR?.takeIf {
                !it.shadowSuspect &&
                    it.confidence > BlindLocator.SCAN_MIN_CONFIDENCE &&
                    !(it.passive && o != null && scan.windowStale(o.lat, o.lon)) &&
                    !scanManualResultStale(estM)
            }?.bearingDeg
            /* Commit 2: диагностика staleness в журнал — по ней в полевой
               приёмке сверяют фактический гейт с ожидаемым ( displacment/age). */
            if (scanR != null && !scanR.passive && scanR.shadowSuspect) {
                Log.w(
                    TAG,
                    "arbitration: scan отклонён — ось тела (amp2=${"%.2f".format(scanR.amp2Db)} дБ, " +
                        "depth=${"%.2f".format(scanR.depthDb)} дБ): φ — монета 50/50 с φ+180°",
                )
            }
            if (rawScanBrg != null && gradBrg != null) {
                if (Geo.angularDistance(rawScanBrg, gradBrg) > SCAN_ANTI_FLIP_DEG) {
                    scanAntiFlipStreak++
                } else {
                    scanAntiFlipStreak = 0
                }
            } else {
                // Фикс 2.2: grace-period — не обнуляем мгновенно, а decremente.
                scanAntiFlipStreak = (scanAntiFlipStreak - 1).coerceAtLeast(0)
            }
            if (scanAntiFlipStreak >= SCAN_ANTI_FLIP_STREAK && rawScanBrg != null) {
                Log.w(
                    TAG,
                    "scan-anti-flip: φ скана ${"%.0f".format(rawScanBrg)}° vs градиент ${"%.0f".format(gradBrg)}° — " +
                        "разнос > ${"%.0f".format(SCAN_ANTI_FLIP_DEG)}° устойчиво (streak=$scanAntiFlipStreak): " +
                        "скан отклонён, стрелка по градиенту",
                )
                scanAntiFlipStreak = SCAN_ANTI_FLIP_STREAK // не копим дальше — раз не сошлось
                if (!blindNote.startsWith("модель круга сброшена")) {
                    blindNote = "СКАН 360 отклонён: φ расходится с градиентом на ~180° — " +
                        "повторите скан с другой точки (сдвиг 20–30 м)"
                }
            }
            val scanBrg = if (scanAntiFlipStreak >= SCAN_ANTI_FLIP_STREAK) null else rawScanBrg
            /* 4. ПРОСТРАНСТВЕННЫЙ ОЦЕНЩИК (T8): координаты цели из журнала
               ходьбы (МНК log-distance). Кандидат НИЖЕ лучей и скана: оценка
               строится по той же физике, что и градиент, но на длинной базе —
               надёжна при обходе парка по диагоналям, где RayFix вырожден.
               Гейт качества: σ ≤ 150 м (как у лучей).

               PHYS-фикс (арбитраж): фейковая σ проходила единственный гейт
               (полевой провал: spatial в 30 м при маяке в 1466 м — стрелка
               залипала на фантоме, живое направление градиента перебивалось).
               Три защиты:
               а) кросс-проверка 2×: расстояние own→spatial против estM по RSSI;
                  расхождение > 2× или < ½ → spatial врёт (физика RSSI даёт
                  σ ~20–30 % дистанции; > 2× — один из источников лжёт);
               б) вето bimodal: зеркальная неоднозначность → моно-гипотеза
                  «best» — монета 50/50, лучше градиент/скан;
               в) живой градиент ВЫШЕ spatial: при ходьбе градиент честен и
                  reacts на шаги; spatial — ниже градиента, но выше, когда
                  градиент недостоверен (стоит на месте, малая база). */
            /* Fix 4: spatial sigma gate aligned with drawn region (SPATIAL_REGION_SIGMA_M).
               Cross-check factor: 2.0 for FIELD_FIT, 3.0 otherwise (uncalibrated n
               biases estM — field log shows estM=144–565 m vs true ~150 m). */
            val spatialCrossCheck = if (calibration.calibrationSource == RssiCalibration.Source.FIELD_FIT)
                SPATIAL_CROSS_CHECK_FACTOR else SPATIAL_CROSS_CHECK_FACTOR_UNCAL
            var spatialOk = spatialFix != null && spatialFix!!.sigmaM <= SPATIAL_ARROW_SIGMA_M
            if (spatialOk && o != null && estM != null && estM > 0.0) {
                val dSpatial = Geo.distance(o.lat, o.lon, spatialFix!!.lat, spatialFix!!.lon)
                if (dSpatial > spatialCrossCheck * estM ||
                    dSpatial < estM / spatialCrossCheck
                ) {
                    spatialOk = false
                    Log.w(
                        TAG,
                        "arbitration: spatial ОТКЛОНЁН кросс-проверкой: d=${"%.0f".format(dSpatial)} м " +
                            "vs estM=${"%.0f".format(estM)} м (ratio=${"%.1f".format(dSpatial / estM)}×, порог ${"%.1f".format(spatialCrossCheck)}×)",
                    )
                }
            }
            if (spatialOk && spatialFix!!.bimodal) {
                spatialOk = false
                Log.w(TAG, "arbitration: spatial ОТКЛОНЁН — ЗЕРКАЛО (2 гипотезы), моно-гипотеза — монета 50/50")
            }
            val spatialBrg = if (spatialOk && o != null) {
                Geo.bearing(o.lat, o.lon, spatialFix!!.lat, spatialFix!!.lon)
            } else null
            /* Spatial priority: confirmed spatialBrg wins over live gradient.
               Removed >90° divergence suppression — updateBearingDivergence()
               still surfaces conflicts as a warning badge. */
            /* Priority: confirmed spatial ellipse first, then gradient/scan. */
            val chosen = if (linkLost) {
                fixBrg ?: spatialBrg
            } else if (gradBrg != null && scanR?.passive == true) {
                fixBrg ?: spatialBrg ?: gradBrg ?: scanBrg
            } else if (gradBrg != null && scanR?.passive == false) {
                fixBrg ?: scanBrg ?: spatialBrg ?: gradBrg
            } else if (gradBrg != null) {
                fixBrg ?: spatialBrg ?: gradBrg ?: scanBrg
            } else {
                fixBrg ?: spatialBrg ?: scanBrg
            }
            if (chosen != null) lastRealBlindMs = nowMs
            blindArrowActive = chosen != null
            return chosen
        }
        blindArrowActive = false
        return null
    }

    /**
     * Commit 2: устарел ли РУЧНОЙ результат скана (passive=false) — единая
     * точка для ОБЕИХ писателей стрелки ([updateBlind] и [computeBearing]),
     * чтобы условия не разъехались.
     *
     * Пассивный результат здесь НЕ проверяется: у него своя механика
     * ([Scan360.windowStale] + сброс окна), и смешивать две ветки старения
     * было бы ошибкой — у MANUAL-результата якорь заморожен в finish(),
     * у пассивного тянется за позицией.
     */
    private fun scanManualResultStale(estM: Double?): Boolean {
        val r = scan.result ?: return false
        if (r.passive) return false
        val o = own ?: return false
        return scan.manualResultStale(
            ownLat = o.lat,
            ownLon = o.lon,
            ownAccuracyM = o.accuracyM,
            estM = estM,
            nowMs = lastOwnFixMs,
        )
    }

    // ── v5: хуки офлайн-реплея (SessionReplay.simulate) ──────────────────────
    //
    // Реконструкция полевого JSONL обязана быть ДЕТЕРМИНИРОВАННОЙ: один и тот же
    // файл обязан давать один и тот же отчёт на любой машине. Единственный источник
    // недетерминизма в движке — System.currentTimeMillis() (свежесть own-фикса,
    // watchdog'и курса, старение bestCell). debugTick() переводит движок на «часы
    // лога»; без вызова хуков движок работает ровно как раньше (debugNowMs == null
    // → System.currentTimeMillis()), поэтому прод-поведение не меняется.

    /**
     * v5: снять снимок входов стрелки на моменте [nowMs] — для отчёта реплея.
     *
     * Чистое чтение: не мутирует состояние и НЕ вызывает recompute (иначе вызов
     * из теста поменял бы bearing и сломал бы characterization-гарантии).
     */
    @VisibleForTesting
    fun debugSnapshot(nowMs: Long): ArrowInputs {
        val sm = smoothedRssi
        return ArrowInputs(
            nowMs = nowMs,
            mode = mode,
            fastS = fastSignalDb(),
            smoothedS = sm,
            rawS = rawS,
            ownFresh = ownFresh,
            ownLat = own?.lat,
            ownLon = own?.lon,
            ownSpeedMps = own?.speedMps?.toDouble(),
            ownCourseDeg = ownCourseDeg,
            headingDeg = headingDeg,
            compassUntrusted = compassUntrusted,
            headingSilent = headingSilent,
            spatialFix = spatialFix,
            raySolution = raySolution,
            rayCount = rayFix.size(),
            scanResult = scan.result,
            scanPhase = scan.phase.name,
            /* v5.3 §2: шумовой пол — gradient не ведёт стрелку, если уровень
               ниже RSSI_EST_FLOOR_DBM (данные неинформативны). */
            gradient = gradient.estimate(calibration.sigmaR, nowMs)
                .takeUnless { sm != null && sm < RSSI_EST_FLOOR_DBM },
            bestCell = hotColdTracker.bestCell(nowMs),
            /* v5.1 (§3.6): анти-флик — hotcold-кандидат стрелки глушится
               (hotColdState = null во входах), пока смена направления не
               подтверждена [HotColdFlipGate.CONFIRM_DELTA] подряд дельтами.
               ЧИСТОЕ чтение гейта (allowed): серия двигается только тиком
               ([updateRegime] → observe). UI-плашка (hotColdStateForUi) и
               внутренние счётчики НЕ тронуты (правка 2). */
            hotColdState = hotColdTracker.state.takeIf {
                hotColdFlipGate.allowed(it) &&
                    !(sm != null && sm < RSSI_EST_FLOOR_DBM)
            },
            hotColdDeltaDb = hotColdTracker.deltaDb,
            linkWarn = linkWarn,
            linkLost = linkLost,
            bearing = bearing,
            bearingSource = bearingSource,
            estM = sm?.let {
                if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
            },
        // ── v5 P1: производные кандидаты стрелки для RegimeArbiter.decideArrow ──
        //
        // Гейты применяются ЗДЕСЬ (в движке), а не в decider'е: Δ-тест,
        // staleness ручного скана и shadowSuspect живут в движке, и дублировать
        // их в чистом слое означало бы две реализации, которые разъедутся.
            beaconBearingDeg = beaconBearingForArrow(beacon.currentFix(nowMs), own, nowMs),
            manualScanBearingDeg = manualScanBearingForArrow(nowMs),
            /* v5.3 §2: шумовой пол. Уровень ниже RSSI_EST_FLOOR_DBM (−140 дБм):
               RF-уровневые источники (gradient/passive/hotcold-вход) неинформативны
               и НЕ ведут стрелку; координатные (zone/rays/beacon-gps/manual) —
               живут. ZONE_GUIDE как режим целиком остаётся активен. */
            passiveBearingDeg = passiveBearingForArrow()
                .takeUnless { sm != null && sm < RSSI_EST_FLOOR_DBM },
            rayBearingDeg = raySolution?.takeIf { own != null }?.let {
                Geo.bearing(own!!.lat, own!!.lon, it.lat, it.lon)
            },
            raySigmaM = raySolution?.sigmaMajorM,
            zoneSigmaM = spatialFix?.sigmaM,
            bestCellSurplusDb = sm?.let { s ->
                hotColdTracker.bestCell(nowMs)?.let { it.medianSdb - s }   // попутно чинит NaN → null (Д2)
            },
        )
    }

    /**
     * v5 P1: азимут на GPS маяка для [ArrowInputs.beaconBearingDeg] — только
     * когда фикс валиден: σ ≤ [GO_TO_SIGMA_M] и Δ-тест не заблокирован
     * (deltaFailStreak < [DELTA_FAIL_MAX]). Тот же гейт, что и в GO_TO-ветке
     * [computeBearing], — иначе ZONE_GUIDE вёл бы стрелку на фикс, который
     * движок сам же и отклонил.
     */
    private fun beaconBearingForArrow(
        fix: BeaconTracker.BeaconFix?,
        o: OwnFix?,
        nowMs: Long,
    ): Double? {
        val f = fix ?: return null
        if (f.sigmaM > GO_TO_SIGMA_M) return null
        if (deltaFailStreak >= DELTA_FAIL_MAX) return null
        if (f.ageS > 90.0) return null
        val own2 = o ?: return null
        return Geo.bearing(own2.lat, own2.lon, f.lat, f.lon)
    }

    /**
     * v5 P1: азимут РУЧНОГО результата скана для [ArrowInputs.manualScanBearingDeg].
     *
     * Гейты §4: gate ≥ MEDIUM, coveredSectors ≥ 5, !manualResultStale и возраст
     * ≤ [MANUAL_OVERRIDE_TTL_MS]. Пассивный результат исключён — у него свой
     * гейт ([passiveBearingForArrow]) и своя механика старения.
     */
    private fun manualScanBearingForArrow(nowMs: Long): Double? {
        val r = scan.result ?: return null
        if (r.passive) return null
        if (r.gate == Scan360.Gate.LOW) return null
        if (r.coveredSectors < PASSIVE_MIN_BINS) return null
        if (r.shadowSuspect) return null
        if (compassUntrusted) return null
        val estM = smoothedRssi?.let {
            if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
        }
        if (scanManualResultStale(estM)) return null
        val anchorMs = scan.scanAnchorMs
        if (anchorMs > 0L && nowMs - anchorMs > MANUAL_OVERRIDE_TTL_MS) return null
        return r.bearingDeg
    }

    /**
     * v5 P1: азимут ПАССИВНОЙ «живой модели круга» для
     * [ArrowInputs.passiveBearingDeg] — §5: пассив ведёт стрелку только при
     * coveredSectors ≥ [PASSIVE_MIN_BINS] и gate ≥ MEDIUM.
     */
    private fun passiveBearingForArrow(): Double? {
        val r = scan.result ?: return null
        if (!r.passive) return null
        if (r.gate == Scan360.Gate.LOW) return null
        if (r.coveredSectors < PASSIVE_MIN_BINS) return null
        if (r.shadowSuspect) return null
        val o = own ?: return null
        if (scan.windowStale(o.lat, o.lon)) return null
        return r.bearingDeg
    }

    /**
     * v5: LEGACY-цепочка стрелки (то, что делает прод-движок сейчас) на моменте
     * [nowMs] — базовая колонка отчёта реплея.
     *
     * Вызывает [computeBearing]/[updateBlind] напрямую, БЕЗ [publishBearing]:
     * гистерезис источника и slew-limit — поведение писателя, и в сим-колонках
     * оно обязано быть одинаковым у legacy и v3, иначе метрики сравнивали бы не
     * арбитраж, а сглаживание.
     */
    @VisibleForTesting
    fun debugArrowLegacy(nowMs: Long): ArrowDecision {
        val fix = beacon.currentFix(nowMs)
        val o = if (mode == NavMode.GO_TO) ownDisplay else own
        val dist = if (fix != null && o != null) {
            Geo.distance(o.lat, o.lon, fix.lat, fix.lon)
        } else {
            null
        }
        val estM = smoothedRssi?.let {
            if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
        }
        val grad = gradient.estimate(calibration.sigmaR, nowMs)
        val nav = computeBearing(mode, fix, dist, grad, estM, nowMs)
        val blind = updateBlind(mode, fix, grad, estM, nowMs)
        val chosen = if (hotColdArrowActive) blind else (blind ?: nav)
        return ArrowDecision(
            bearing = chosen,
            source = if (hotColdArrowActive) "hotcold" else if (blind != null) "blind" else "nav",
            regime = Regime.BOOTSTRAP,
        )
    }

    /**
     * v5: детерминированный тик для офлайн-реплея ([SessionReplay.simulate]).
     *
     * Ставит «часы движка» на [nowMs] и прогоняет [tick]. Порядок важен:
     * [setDebugNowMs] ДО [tick] — иначе [ownFresh] внутри тика прочитает
     * реальный wall-clock и прогон перестанет быть воспроизводимым.
     *
     * В проде хук не вызывается: [debugNowMs] остаётся null и движок живёт на
     * [System.currentTimeMillis] ровно как раньше.
     */
    @VisibleForTesting
    fun debugTick(nowMs: Long) {
        setDebugNowMs(nowMs)
        tick(nowMs)
    }

    private fun computeBearing(
        mode: NavMode,
        fix: BeaconTracker.BeaconFix?,
        dist: Double?,
        grad: GradientTracker.Gradient?,
        estM: Double?,
        nowMs: Long = System.currentTimeMillis(),
    ): Double? {
        /* Hotfix 0.3: Scan RUNNING target больше НЕ ведёт стрелку.
           scanPrompt.targetDeg уходит в NavState.scanTargetBearingDeg (UI-кольцо),
           но стрелка ведёт преждним источником (градиент/RayFix/скан-DONE).
           */
        /* G0: ownCoarseUsed — стрелка идёт от грубого own или от хорошего own.
           Показывается в advice (G6/G8) и в NavState. */
        bearingOwnCoarseUsed = own == null && ownCoarse != null
        /* G6: GO_TO достижим при ГРУБОМ собственном фиксе (accuracy > 150 м):
           раньше «val o = own ?: return null» лишало стрелки вообще, даже с
           валидной целью. ownCoarse разрешён ТОЛЬКО для GO_TO; одометрия/
           градиент/RayFix/пассивные бины по-прежнему питаются хорошим фиксом. */
        val oNav = own ?: ownCoarse.takeIf { mode == NavMode.GO_TO } ?: return null
        when {
            /* Section 1 (FOUND latch priority chain):
               a) spatialFix (если own есть и dist ≤ 20 м) → bearing к spatialFix
               b) последний валидный spatial/scan bearing → latch
               c) иначе: null (НИКОГДА не 0°) */
            /* v5.3 Section 6: FOUND chain, strict priority order:
               a) bestCell age <= 10 min && dist(own, bestCell) <= 20 m -> bearing to it
               b) spatialFix sigma <= 120 && !bimodal -> bearing to spatialFix
               c) latch age <= 60 s -> latched bearing
               d) scan.result gate != LOW && !compassUntrusted && !shadowSuspect && !stale
               e) null (NEVER 0 degrees) */
            mode == NavMode.FOUND -> {
                val oFound = own ?: return null
                // a)bestCell — the grid remembers where the signal peaked.
                val bc = hotColdTracker.bestCell(nowMs)
                /* v5 P0: НИЖНЯЯ граница дистанции обязательна. bestCell — это
                   клетка 10 м, где уровень был максимален, и её центр лежит там,
                   где СТОЯЛ ПОЛЬЗОВАТЕЛЬ в пике, а не где маяк. Пока own в этой
                   же клетке, вектор own→bestCell вырожден: Geo.bearing(p, p) = 0°,
                   то есть стрелка «укажет на север» без всякой причины — ровно тот
                   дефект «FOUND никогда не 0°», который сторожит
                   BlindSearchOverhaulTest.foundLatch_bearingIsNullWhenNoDirectionalFix.
                   Порог §3 задан явно: стрелка на bestCell только при dist ≥ 5 м,
                   иначе hold. Константа regime-слоя — FSM-константы не тронуты. */
                val bcDistM = bc?.distanceM(oFound.lat, oFound.lon) ?: Double.NaN
                if (bc != null &&
                    nowMs - bc.lastUpdatedMs <= FOUND_BEST_CELL_MAX_AGE_MS &&
                    bcDistM <= FOUND_BEST_CELL_MAX_DIST_M &&
                    bcDistM >= PROXIMITY_MIN_CELL_DIST_M
                ) {
                    return Geo.bearing(oFound.lat, oFound.lon, bc.latCenter, bc.lonCenter)
                }
                // b) spatialFix — coordinate estimate from the walk log.
                val sf = spatialFix
                if (sf != null && sf.sigmaM <= FOUND_SPATIAL_SIGMA_M && !sf.bimodal) {
                    return Geo.bearing(oFound.lat, oFound.lon, sf.lat, sf.lon)
                }
                // c) Latch: last valid bearing published outside FOUND, max 60 s old.
                val latch = lastValidFoundBearing
                if (latch != null &&
                    nowMs - lastValidFoundBearingMs <= FOUND_LATCH_MAX_AGE_MS
                ) {
                    return latch
                }
                // d) Scan result — last resort, only when trustworthy and fresh.
                val sr = scan.result
                if (sr != null &&
                    sr.gate != Scan360.Gate.LOW &&
                    !compassUntrusted &&
                    !sr.shadowSuspect &&
                    !scanManualResultStale(estM)
                ) {
                    return sr.bearingDeg
                }
                // e) Nothing trustworthy — null, NEVER 0°.
                return null
            }
            /* Addendum v5.2: GO_TO (Beacon GPS Fix) — Priority #2 (после LINK_LOST, перед blind-приоритетами).
               Freshness gate: fix age <= 90s (строже, чем MAX_USABLE_AGE_S=300s в BeaconTracker).
               Δ-test: deltaFailStreak < DELTA_FAIL_MAX (блокировка GO_TO при расхождении GPS ↔ RSSI). */
            mode == NavMode.GO_TO && fix != null && fix.ageS <= 90.0 && deltaFailStreak < DELTA_FAIL_MAX ->
                return Geo.bearing(oNav.lat, oNav.lon, fix.lat, fix.lon)
            // 2. RayFix дал координаты цели (из сканов ИЛИ градиент-лучей) —
            //    идём к точке пересечения. ownCoarse здесь НЕ используется:
            //    лучи строятся по хорошим фиксам (G6).
            raySolution != null && own != null ->
                return Geo.bearing(own!!.lat, own!!.lon, raySolution!!.lat, raySolution!!.lon)
            // 3. Градиент — основной пеленг при движении: стрелка РЕАГИРУЕТ
            //    на ходьбу (полевой провал: застывший scan.result перекрывал
            //    живой градиент). Теневой клин по-прежнему вето.
            grad != null && grad.reliable && !linkLost -> {
                /* v5.3 §2: шумовой пол — градиент не ведёт стрелку при
                   уровне ниже RSSI_EST_FLOOR_DBM (legacy-путь, тот же гейт,
                   что в [debugSnapshot]). */
                val smC = smoothedRssi
                val floorVetoed = smC != null && smC < RSSI_EST_FLOOR_DBM
                val range = estM ?: dist ?: Double.MAX_VALUE
                if (!floorVetoed && range <= GRADIENT_CONE_M) {
                    val w = wedgeBearing
                    if (w != null && Geo.angularDistance(grad.bearingDeg, w) < 90.0) {
                        return null
                    }
                    return grad.bearingDeg
                }
            }
            // 4. Scan.result — ТОЛЬКО fallback, когда ничего другого нет
            //    (gate ≥ MEDIUM, компас достоверен). Пассивный результат
            //    устаревает: ушли от точки привязки окна на > 20 м — φ
            //    больше не отражает текущую позицию, не ведём стрелку.
            //
            // Commit 2: этот писатель ОБЯЗАН нести ОБА условия, что и
            // updateBlind — иначе в не-blind режиме (updateBlind возвращает
            // null при !blindActive) устаревший/manual-результат продолжал бы
            // держать стрелку в одиночку:
            //   а) ось тела (!shadowSuspect) + уверенность > 0.3 — раньше здесь
            //      проверялся ТОЛЬКО gate != LOW, а gateOf() меряет качество
            //      ФИТА, а не физическую правильность: фит на оси тела получает
            //      честный HIGH (большой depth, низкий residual), и стрелка вела
            //      на φ, перевёрнутое на 180°;
            //   б) свежесть MANUAL-результата ([Scan360.manualResultStale]) —
            //      ушёл от точки замера дальше порога, φ относится к другому
            //      месту (полевой провал: ошибочный пик + уход 300 м держали
            //      стрелку на фантоме вместо живого градиента).
            scan.result != null && !linkLost &&
                scan.result!!.gate != Scan360.Gate.LOW && !compassUntrusted &&
                !scan.result!!.shadowSuspect &&
                scan.result!!.confidence > BlindLocator.SCAN_MIN_CONFIDENCE &&
                !(scan.result!!.passive && own != null && scan.windowStale(own!!.lat, own!!.lon)) &&
                !scanManualResultStale(estM) ->
                return scan.result!!.bearingDeg
        }
        return null
    }

    // ── Задача B: область вероятности + «куда идти» ────────────────────────

    /** Задача B: текущая область вероятности маяка (один регион за раз). */
    private var navRegion: NavRegion? = null

    /** Задача B: азимут «куда идти» = текущий bearing (единый писатель). */
    private var walkBearingDeg: Double? = null

    /** Задача B: длина шага «куда идти», м. */
    private var walkDistM: Double? = null

    /** Задача B: текущая область вероятности — тесты/диагностика. */
    val navRegionDebug: NavRegion? get() = navRegion

    /** Задача B: шаг «куда идти», м — тесты/диагностика. */
    val walkDistDebug: Double? get() = walkDistM

    /**
     * Задача B: область вероятности маяка — ОДИН источник по приоритету:
     *  1. свежий GPS маяка (σ ≤ [GO_TO_SIGMA_M]) — круг σ;
     *  2. RayFix (σ ≤ [RAY_REGION_SIGMA_M], разнос базы ≥ [RAY_REGION_BASE_DEG]°);
     *  3. SpatialLocator (informative, σ ≤ [SPATIAL_REGION_SIGMA_M]) — эллипс облака.
     *
     * PHYS-фикс (region-fix): gps-регион строится ТОЛЬКО от отфильтрованного
     * фикса. Вилка Δ-suppressed: [state] гасит targetLat при
     * deltaFailStreak ≥ DELTA_FAIL_MAX && FIELD_FIT (пин/красная линия
     * исчезают), но updateRegion строил gps-регион от сырого
     * beacon.currentFix() — зона рисовалась, стрелка уходила в blind-арбитраж
     * и перехватывалась фантомным spatial. Теперь одно условие для обоих.
     *
     * «Куда идти»: азимут = текущий bearing (единый писатель [publishBearing]);
     * дистанция — по источнику региона: GO_TO → distanceM; spatial → совет
     * вдоль большой оси (adviceM); ray → дистанция до пересечения лучей;
     * иначе clamp([WALK_DIST_MIN_M]..[WALK_DIST_MAX_M]).
     */
    private fun updateRegion(
        fix: BeaconTracker.BeaconFix?,
        dist: Double?,
        estM: Double?,
        nowMs: Long,
    ) {
        // PHYS-фикс: то же условие deltaSuppressed, что и в state().
        val deltaSuppressedRegion = deltaFailStreak >= DELTA_FAIL_MAX &&
            calibration.calibrationSource == RssiCalibration.Source.FIELD_FIT
        navRegion = when {
            fix != null && fix.sigmaM <= GO_TO_SIGMA_M && !deltaSuppressedRegion -> NavRegion(
                source = "gps",
                lat = fix.lat,
                lon = fix.lon,
                semiMajorM = fix.sigmaM,
                semiMinorM = fix.sigmaM,
                azimuthDeg = Double.NaN,
                sigmaM = fix.sigmaM,
                mirror = false,
                usedPoints = 0,
                ageS = fix.ageS,
            )
            raySolution != null &&
                raySolution!!.sigmaMajorM <= RAY_REGION_SIGMA_M &&
                raySolution!!.baseSpreadDeg >= RAY_REGION_BASE_DEG -> NavRegion(
                source = "ray",
                lat = raySolution!!.lat,
                lon = raySolution!!.lon,
                semiMajorM = raySolution!!.sigmaMajorM,
                semiMinorM = raySolution!!.sigmaMinorM,
                // У σ-эллипса RayFix ориентация осей не вычисляется.
                azimuthDeg = Double.NaN,
                sigmaM = raySolution!!.sigmaMajorM,
                mirror = false,
                usedPoints = rayFix.size(),
                ageS = null,
            )
            spatialFix != null && spatialFix!!.informative &&
                spatialFix!!.sigmaM <= SPATIAL_REGION_SIGMA_M -> NavRegion(
                source = "spatial",
                lat = spatialFix!!.lat,
                lon = spatialFix!!.lon,
                semiMajorM = spatialFix!!.majorAxisM,
                semiMinorM = spatialFix!!.minorAxisM,
                azimuthDeg = spatialFix!!.majorAxisBearingDeg,
                sigmaM = spatialFix!!.sigmaM,
                mirror = spatialFix!!.bimodal,
                usedPoints = spatialFix!!.usedPoints,
                ageS = if (lastSpatialFixMs > 0) (nowMs - lastSpatialFixMs) / 1000.0 else null,
            )
            else -> null
        }
        /* Spatial uninformative note: when spatialFix exists but is not
           informative, navRegion is null (handled by when-block above).
           Surface the reason in blindNote so the UI can explain why. */
        if (spatialFix != null && !spatialFix!!.informative) {
            if (blindNote.isEmpty() || !blindNote.startsWith("модель круга сброшена")) {
                blindNote = "НЕДОСТАТОЧНО ДАННЫХ — идите прямой ногой 20–30 м"
            }
        }
        walkBearingDeg = bearing
        /* Block C: когда стрелкой правит Hot/Cold — шаг ЖЁСТКО 25 м (ширина
           окна трекера): adviseM пространственной оценки здесь был бы чужим
           масштабом, а пользователь получает «ИДИТЕ ~25 м» ровно на столько,
           сколько нужно, чтобы следующий сдвиг окна стал измеримым. */
        walkDistM = when {
            bearingSource == "hotcold" || hotColdArrowActive -> 25.0
            mode == NavMode.GO_TO -> dist
            navRegion != null && navRegion!!.source == "spatial" ->
                spatialFix?.adviceM?.takeIf { it > 0.0 }
            navRegion != null && navRegion!!.source == "ray" ->
                own?.let { Geo.distance(it.lat, it.lon, raySolution!!.lat, raySolution!!.lon) }
            else -> (dist ?: estM)?.coerceIn(WALK_DIST_MIN_M, WALK_DIST_MAX_M)
        }
    }

    private fun buildAdvice(
        mode: NavMode,
        prev: NavMode,
        fix: BeaconTracker.BeaconFix?,
        dist: Double?,
        estM: Double?,
        sm: Double?,
        grad: GradientTracker.Gradient?,
    ): String {
        if (selectedNode == null) return "Выберите узел-маяк (панель 02)"
        /* Задача A: потеря связи — «вернитесь по треку» главная инструкция
           (выше любого режима: живые RF-источники при lost уже запрещены). */
        if (linkLost) {
            val ageS = if (rawSAtMs > 0) (System.currentTimeMillis() - rawSAtMs) / 1000 else 0
            return "НЕТ СВЯЗИ С МАЯКОМ $ageS с — ВЕРНИТЕСЬ ПО ТРЕКУ НА КАРТЕ"
        }
        /* G2: проверку sm == null ПЕРЕНЕСЛИ ниже GO_TO — «ОЖИДАНИЕ ПАКЕТОВ…»
           больше не гасит advice режима GO_TO (валидный фикс + пакет без
           rx_rssi через ретранслятор — штатный сценарий на дистанции). */
        /* Приоритет 0: abort скана (насыщение/пропали пакеты) показываем всегда —
           это действие пользователя, а не фоновая деталь. Чистится при старте
           скана и при смене узла. */
        val abortNote = scanAbortReason?.let { " СКАН ПРЕРВАН: $it" } ?: ""
        // Честный статус собственной позиции: в помещении телефон рисует
        // «какие-то координаты» по сотам — GNSS-фиксации не было.
        // Полный отказ GPS (ни одного фикса) тоже показываем: раньше провал
        // подписки выглядел как «поиск просто не определся».
        val ownNote = when {
            own == null && ownCoarse == null && lastOwnFixMs > 0 ->
                " [СВОЯ ПОЗИЦИЯ НЕОПРЕДЕЛЕНА: фикс устарел ${
                    (System.currentTimeMillis() - lastOwnFixMs) / 1000
                } с — проверьте, что геолокация телефона включена]"
            own == null && ownCoarse == null ->
                " [СВОЕЙ ПОЗИЦИИ НЕТ: ждём первый GNSS-фикс — включите геолокацию " +
                    "и выйдите на открытое место; без координат живая модель круга не копится]"
            // D: COARSE-only («Приблизительное») — фикс есть, но точность ~км:
            // он уходит в ownCoarse и в одометрию НЕ идёт, точки журнала не
            // копятся, стрелка прыгает. Причина должна быть названа явно —
            // иначе выглядит как баг алгоритма, а не как разрешение.
            ownCoarse != null && own == null ->
                " [СВОЯ ПОЗИЦИЯ ГРУБАЯ (±${"%.0f".format(ownCoarse!!.accuracyM)} м): нет GNSS-фиксации — " +
                    "включите ТОЧНОЕ местоположение (не «Приблизительное»); " +
                    "точки для вычисления направления не копятся]"
            /* v5.3 Section 3: the fix exists but is older than OWN_FIX_MAX_AGE_MS —
               it is treated as ABSENT for all geometry, and the user must know why
               the point counter stopped growing. */
            own != null && !ownFresh ->
                " [ФИКС УСТАРЕЛ ${(System.currentTimeMillis() - lastOwnFixMs) / 1000} с: " +
                    "подписка жива, но координаты не обновляются — выйдите на открытое место; " +
                    "точки для вычисления направления не копятся]"
            else -> ""
        }
        /* Компас: раньше о недостоверном курсе пользователь не узнавал вообще —
           «повернул на запад, стрелка показывает восток» выглядело как баг
           навигации, а не как проблема датчика. Теперь причина и действие
           показаны явно, по убыванию серьёзности. */
        val compassNote = when {
            headingFusionUnreliable ->
                " [КОМПАС БЕЗ МАГНИТОМЕТРА: курс не привязан к северу — пеленг ведёт нельзя, " +
                    "ориентируйтесь по бинам живого круга и по росту сигнала]"
            matrixFrozen ->
                " [КУРС ЗАЛИП (сенсор отдаёт кэш): помахайте телефоном; " +
                    "пеленг по градиенту ЗАПРЕЩЁН — " +
                    "ориентируйтесь по бинам живого круга и по росту сигнала]"
            magneticUnreliable ->
                " [МАГНИТОМЕТР НЕДОСТОВЕРЕН: норма поля отклоняется от модели — отойдите от металла, авто и радио, " +
                    "восьмёрка 30 секунд; пеленг по градиенту ЗАПРЕЩЁН — " +
                    "ориентируйтесь по бинам живого круга и по росту сигнала; " +
                    " точность ведомого СКАНА будет хуже]"
            axisUntrusted ->
                " [ТЕЛЕФОН НЕ ГОРИЗОНТАЛЬНО: держите телефон перед собой горизонтально (верхним торцом по направлению движения), антенна вертикально; хват не менять]"
            compassUntrusted ->
                " [КОМПАС НЕОТКАЛИБРОВАН (точность ${headingAccuracy ?: "—"}): " +
                    "сделайте «восьмёрку» 30 секунд, отойдите от металла, авто и радио; " +
                    "пеленг по градиенту при этом ЗАПРЕЩЁН — " +
                    "ориентируйтесь по бинам живого круга и по росту сигнала; " +
                    "точность ведомого СКАНА будет хуже]"
            headingSilent ->
                " [ПОТОК КОМПАСА ОСТАНОВИЛСЯ: курс не поступал — вернитесь в приложение]"
            headingStale ->
                " [КУРС ЗАЛИП: азимут не меняется — проверьте калибровку компаса]"
            else -> ""
        }
        /* T3.3: расхождение источников — highest priority после abort скана.
           Действие пользователя важнее прочего advice: идти по стрелке сейчас
           нельзя, ни один из разошедшихся каналов не проверен. */
        val divergenceNote = bearingDivergenceNote?.let { " [$it]" } ?: ""
        /* T3.3.4: расшатанное крепление — тоже действие пользователя, но мягче:
           пеленг может быть верен, просто уровень больше не связан с расстоянием. */
        val mountNoteUi = mountNote?.let { " [$it]" } ?: ""
        /* G8: σ > GO_TO_SIGMA_M — причина, почему стрелка НЕ ведёт на GPS-точку
           маяка. Считается ОДИН РАЗ и ДО всех ранних return, а не внутри ветки
           GO_TO (там строка была недостижима: GO_TO требует sigmaM ≤ порога).

           Матрица достижимости (режим выбирается в recompute()):
             fix.sigmaM ∈ (GO_TO_SIGMA_M, 400]  → NavMode.GRADIENT → advice ниже, в when(mode)
             fix.sigmaM >  400                  → blindActive()    → advice в blindAdviceText()
             blindMode = true (любая σ)         → blindActive()    → advice в blindAdviceText()
           Ранние return (FOUND / GO_TO / CLOSE / blind) обрывают функцию ДО when(mode),
           поэтому единственное место, где объяснение достижимо во всех ветках, — здесь.

           Ветка GO_TO сюда не попадает: при σ ≤ GO_TO_SIGMA_M условие false. Это не
           регрессия, а устранение мёртвого кода — σ > 400 уходит в blind-ветку ниже. */
        val sigmaNote = fix?.takeIf { it.sigmaM > GO_TO_SIGMA_M }?.let {
            " [GPS-точка маяка недостоверна: σ≈${"%.0f".format(it.sigmaM)} м > " +
                "${"%.0f".format(GO_TO_SIGMA_M)} м — мало спутников/маскировка приватности; " +
                "стрелка ведёт по сигналу, не по координатам]"
        } ?: ""
        /* ownFrozen: GNSS coordinates frozen — surface in advice. */
        val frozenNote = if (ownFrozen) {
            " [GNSS ЗАМОРОЖЕН — координаты не обновляются, идите по ТЕПЛО/ХОЛОД]"
        } else ""
        /* v5.3 Section 6: FOUND/CLOSE with no bearing published — tell the user
           exactly what to do, instead of leaving a blank arrow. */
        val noArrowNote = if ((mode == NavMode.FOUND || mode == NavMode.CLOSE) && bearing == null) {
            " — СТРЕЛКИ НЕТ: сделайте СКАН 360° НА МЕСТЕ или шаг-и-сравнение ±2 м"
        } else ""
        if (mode == NavMode.FOUND) {
            val sf = fastSignalDb()
            return "ЦЕЛЬ РЯДОМ (S≈${sf?.let { "%.0f".format(it) } ?: "—"} дБм) — осматривайтесь визуально$noArrowNote$divergenceNote$mountNoteUi$ownNote$frozenNote"
        }
        /* G8: приоритет advice FOUND → GO_TO → abort скана → blind → CLOSE/GRADIENT/COLD.
           GO_TO вынесен выше CLOSE и blind: валидный фикс важнее ближней зоны
           по RSSI и слепых советов. */
        if (mode == NavMode.GO_TO) {
            // Явная причина блокировки GO_TO (G4): Δ-серия + протухшая позиция.
            goToBlockedReason()?.let { reason ->
                return "GO_TO ЗАБЛОКИРОВАН: $reason — ориентируйтесь по градиенту; $abortNote$divergenceNote"
            }
            // G8: маяк на другом канале/PSK — координаты не расшифровать.
            if (encryptedFromTarget > 0 && fix == null) {
                return "Маяк на другом канале/PSK: координаты не расшифровать " +
                    "($encryptedFromTarget пакетов без decoded). $abortNote"
            }
            val sig = fix?.sigmaM?.let { " ±%.0f м".format(it) } ?: ""
            val distNote = dist?.let { " Дистанция ~%.0f м.".format(it) } ?: ""
            val ageNote = fix?.ageS?.let { " Позиция ${"%.0f".format(it)} с назад (LOCAL)." } ?: ""
            /* G6: собственная позиция грубая — стрелка всё равно ведёт
               (bearing по ownCoarse), но честно предупреждаем о точности. */
            val coarseNote = ownCoarse?.takeIf { own == null }
                ?.let { " [СВОЯ ПОЗИЦИЯ ГРУБАЯ — точность ±${"%.0f".format(it.accuracyM)} м]" } ?: ""
            /* G8: sigmaNote вынесен НАПЕРЁД buildAdvice (до всех ранних return) —
               при σ ≤ GO_TO_SIGMA_M, которое всегда супутствует GO_TO, он пуст. */
            return "ИДИТЕ К ТОЧКЕ GPS маяка (сигма$sig).$distNote$ageNote RSSI — валидатор." +
                "$coarseNote$abortNote$ownNote$frozenNote"
        }
        if (mode == NavMode.CLOSE) {
            val sb = when (scan.phase) {
                // Честная инструкция добора: RSSI идёт только с пакетом
                // (раз в 12 с), свободный оборот — нормальный темп набора.
                Scan360.Phase.RUNNING ->
                    " СКАН 360°: бины ${scan.filledBins()}/${scan.binCount}, " +
                        "целевой угол ${scanPrompt?.targetDeg?.let { "%.0f".format(it) } ?: "—"}°. " +
                        (scanPrompt?.note ?: "Сделайте свободный оборот.")
                else -> ""
            }
            return "БЛИЖНЯЯ ЗОНА — змейка ±2 м, «шаг-и-сравнение».$sb$abortNote$divergenceNote$mountNoteUi$sigmaNote$ownNote$frozenNote"
        }
        // Слепой поиск по сигналу — главный сценарий, когда координат маяка нет.
        // Пошаговый совет важнее прочего: говорим пользователю, ЧТО ДЕЛАТЬ СЕЙЧАС.
        if (blindActive() && mode != NavMode.FOUND) {
            /* sigmaNote — до ownNote: ownNote заканчивается на ']', хвост в квадратных
               скобках должен читаться как отдельная сноска, а не слипаться с ней. */
            return blindAdviceText(ownNote) + sigmaNote + abortNote + compassNote + divergenceNote + mountNoteUi + frozenNote
        }
        /* G2: «ОЖИДАНИЕ ПАКЕТОВ…» — только когда пакетов нет И РЕЖИМА нет.
           Выше GO_TO: валидный фикс при пакете без rx_rssi больше не глушится. */
        if (sm == null) return "ОЖИДАНИЕ ПАКЕТОВ ОТ МАЯКА…"
        when (mode) {
            NavMode.GRADIENT -> {
                // Физика: критерий |∇|·база ≥ 2σ требует пройти ≈ 0.92·d при σ=6 дБ
                val needM = (estM ?: dist)?.let { d -> "%.0f".format(0.92 * d) }
                val baseHint = needM?.let { " (нужно пройти ~$it м)" } ?: ""
                val g = if (grad?.reliable == true)
                    "градиент достоверен (Δ${"%.1f".format(grad.deltaDb)} дБ / ${grad.baseM.toInt()} м)"
                else "копите путь: нужно ≥25 м выборки для градиента$baseHint"
                return "ГРАДИЕНТ: $g. Двигайтесь по прямой 50–100 м. " +
                    "Держите телефон перед собой горизонтально (верхним торцом по направлению движения), антенна вертикально; хват не менять." +
                    "$sigmaNote$abortNote$divergenceNote$mountNoteUi$ownNote"
            }
            else -> {
                // RayFix: «приблизительные координаты по одному сигналу»
                rayFix.lastRejectReason?.let { return "COLD: скан $it$divergenceNote$mountNoteUi$sigmaNote$ownNote" }
                beacon.lastRejectReason?.let { return "COLD: $it. Пеленг по градиенту — только внутри ~250 м.$divergenceNote$mountNoteUi$sigmaNote$ownNote" }
                return "COLD: координат маяка нет. Сделайте 2–3 скана 360° с разных точек (разнос ≥20° по азимуту) — оценка по пересечению лучей.$abortNote$divergenceNote$mountNoteUi$sigmaNote$ownNote"
            }
        }
    }

    /** Активен ли слепой поиск (кнопка или отсутствие GPS-фикса маяка). */
    private fun blindActive(): Boolean =
        blindMode || (beacon.currentFix()?.sigmaM ?: Double.POSITIVE_INFINITY) > 400.0

    /**
     * Пошаговая инструкция слепого поиска: одна конкретная команда на текущий
     * момент (скан → змейка → ближняя зона), с прогрессом скана и темпом.
     */
    private fun blindAdviceText(ownNote: String): String {
        /* Идёт скан: базовая фраза «направление ещё не определено» НЕ
           печатается — она мерцала во время RUNNING (blindPhase lagged за
           scan.start). Подсказка скана — единый источник команд. */
        val base = if (scan.phase == Scan360.Phase.RUNNING) {
            "СКАН 360° ИДЁТ — выполните подсказку под компасом. " +
                "Держите телефон перед собой горизонтально (верхним торцом по направлению движения), антенна вертикально; хват не менять. " +
                "поворот всем корпусом; между замерами сместитесь на 20–30 см вбок."
        } else when (blindPhase) {
            /* v5.3 §3: при ЖИВОЙ стрелке (bearing != null — живой источник,
               не удержание: [lastRealBlindMs] свеж) фраза «направление
               ещё не определено» противоречит картинке на экране и не
               печатается: blindPhase мог отстать от реального источника. */
            BlindLocator.Phase.NEEDS_SCAN -> {
                val liveArrow = bearing != null && !linkLost &&
                    (nowMs() - lastRealBlindMs) <= 45_000L
                if (liveArrow) {
                    "ПОИСК ПО СИГНАЛУ: стрелка ведёт — держите направление по ней, " +
                        "между замерами сместитесь на 20–30 см вбок. " +
                        "Держите телефон перед собой горизонтально (верхним торцом по направлению движения), антенна вертикально; хват не менять."
                } else {
                    "ПОИСК ПО СИГНАЛУ: направление ещё не определено. " +
                        "Нажмите СКАН 360° — ведомый обход по секторам: замирайте на команде стрелки, " +
                        "между замерами сместитесь на 20–30 см вбок. " +
                        "Держите телефон перед собой горизонтально (верхним торцом по направлению движения), антенна вертикально; хват не менять."
                }
            }
            BlindLocator.Phase.FOLLOW_BEARING ->
                "ПОИСК ПО СИГНАЛУ: " + blindNote +
                    " Идите змейкой ±2 м по стрелке, сравнивая уровень после каждого шага. " +
                    "Сигнал растёт — продолжайте; упал — вернитесь и ищите сбоку."
            BlindLocator.Phase.GO_TO_FIX ->
                "ПОИСК ПО СИГНАЛУ: оценка цели по пересечению лучей. " +
                    "Идите к метке на карте;接近目标 — переключитесь на скан/змейку."
            BlindLocator.Phase.CLOSE ->
                "ЦЕЛЬ РЯДОМ — сигнал насыщает приёмник. Осматривайтесь визуально, " +
                    "поворачивайтесь на месте и смотрите максимум уровня."
            null -> "ПОИСК ПО СИГНАЛУ: выберите маяк и дождитесь пакетов."
        }
        val scanHint = when (scan.phase) {
            Scan360.Phase.RUNNING ->
                " [СКАН 360°: бины ${scan.filledBins()}/${scan.binCount}, " +
                    "целевой угол ${scanPrompt?.targetDeg?.let { "%.0f".format(it) } ?: "—"}°" +
                    (scanPrompt?.note?.let { " — $it" } ?: "")
            Scan360.Phase.DONE -> scan.result?.let { r -> gateHint(r) } ?: ""
            else -> ""
        }
        /* C8: тень тела делает φ неоднозначным (монета 50/50 с φ+180°) —
           пользователь обязан знать, что ось тела не определена, иначе
           идёт в другую сторону от цели с одинаковой уверенностью. */
        val shadowHint = if (scan.result?.shadowSuspect == true) {
            " [ось тела: пеленг неоднозначен ±180°]"
        } else ""
        /* Пассивная «живая модель круга»: статус накопления бинов виден
           всегда (и при NEEDS_SCAN, и при FOLLOW_BEARING) — пользователь
           понимает, что сбор идёт сам, без СКАН 360. */
        val passiveHint = if (scan.collecting && scan.phase != Scan360.Phase.RUNNING) {
            if (own == null) {
                " [ПАССИВНЫЙ СБОР ОСТАНОВЛЕН: нет GNSS-фикса телефона — " +
                    "выйдите на открытое место и дождитесь спутников; " +
                    "без координат бины не копятся]"
            } else {
                " [ЖИВАЯ МОДЕЛЬ КРУГА: бины ${scan.filledBins()}/${scan.binCount} — " +
                    "направление уточняется по мере прохода; СКАН 360° не обязателен]"
            }
        } else ""
        /* v5.5 (ФИКС 3): честный исход DONE — при явно отклонённом φ (gate
           пройден, но провален гейт явного SCAN_360) печатаем причину
           вместо gateHint: «стрелка ведёт» при отклонённом φ было бы неправдой. */
        val doneHint = if (scan.phase == Scan360.Phase.DONE) {
            val r3 = scan.result
            val sm3 = smoothedRssi
            val estM = sm3?.let {
                if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
            }
            if (r3 != null && r3.gate != Scan360.Gate.LOW &&
                (r3.coveredSectors >= PASSIVE_MIN_BINS) &&
                (r3.shadowSuspect || r3.confidence <= BlindLocator.SCAN_MIN_CONFIDENCE ||
                    scanManualResultStale(estM))
            ) {
                val reason = when {
                    r3.shadowSuspect -> "ось тела ±180°"
                    r3.confidence <= BlindLocator.SCAN_MIN_CONFIDENCE ->
                        "низкая уверенность ${"%.2f".format(r3.confidence)}"
                    else -> "ушли от точки"
                }
                " [СКАН 360°: φ=${"%.0f".format(r3.bearingDeg)}°, но $reason — " +
                    "СТРЕЛКА НЕ ИЗМЕНЕНА, повторите со сдвигом 20–30 м]"
            } else ""
        } else ""
        return base + scanHint + doneHint + shadowHint + passiveHint + ownNote
    }

    /** Пояснение ворота уверенности для advice (стрелка при gate ≥ MEDIUM). */
    private fun gateHint(r: Scan360.Result): String = when (r.gate) {
        Scan360.Gate.HIGH -> " [ПЕЛЕНГ УВЕРЕННЫЙ: φ=${"%.0f".format(r.bearingDeg)}°, контраст ${"%.0f".format(2 * r.depthDb)} дБ, σ≈${"%.0f".format(r.sigmaDeg)}°]"
        Scan360.Gate.MEDIUM -> " [ПЕЛЕНГ СЛАБЫЙ: φ=${"%.0f".format(r.bearingDeg)}° — доберите бока/тыл или повторите с другой точки]"
        Scan360.Gate.LOW -> " [УВЕРЕННОСТЬ НИЗКАЯ: доберите бока/тыл или повторите скан с другой точки]"
    }

    fun state(): NavState {
        /* R3 (H1-фикс, D3/D4): Δ-серия ≥ DELTA_FAIL_MAX при FIELD_FIT
           НЕДИСтруктивно гасит цель для UI — targetLat=null (пин/красная
           линия исчезают), при ЛЮБОМ age. Fix в трекере НЕ трогаем: серия
           копится и читается здесь (деструктивный rejectCurrent в
           recompute() обнулил бы dist и сбросил бы счётчик в 0 до
           DELTA_FAIL_MAX — серия никогда бы не завершилась). */
        val deltaSuppressed = deltaFailStreak >= DELTA_FAIL_MAX &&
            calibration.calibrationSource == RssiCalibration.Source.FIELD_FIT
        val fix = if (deltaSuppressed) null else beacon.currentFix()
        /* G6: distanceM для GO_TO — от ownDisplay (включая грубый own). */
        val o = if (mode == NavMode.GO_TO) ownDisplay else own
        val sm = smoothedRssi
        val dist = if (fix != null && o != null) Geo.distance(o.lat, o.lon, fix.lat, fix.lon) else null
        val estM = sm?.let { if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it) }
        val grad = gradient.estimate(calibration.sigmaR, System.currentTimeMillis())
        /* v5.3 Section 7: gradient trend uses the same 3.0 dB significance floor as
           rssiTrend(); below it the label is meaningless noise. */
        val gradDelta = grad?.deltaDb
        val trend = when {
            grad == null || grad.baseM < 10.0 -> "STEADY"
            gradDelta!! >= TREND_MIN_DELTA_DB -> "APPROACH"
            gradDelta <= -TREND_MIN_DELTA_DB -> "RECEDE"
            else -> "STEADY"
        }
        val qs = sm?.let { ((it + 120.0) / 70.0).coerceIn(0.0, 1.0) } ?: 0.0
        val qd = (dist ?: estM)?.let { d ->
            (1.0 - kotlin.math.log10(max(d, 6.0)) / kotlin.math.log10(250.0)).coerceIn(0.0, 1.0)
        } ?: qs
        /* T3.3: расхождение источников ПОНЖАЕТ уверенность: если независимые
           каналы пеленга разошлись > 45° устойчиво, хотя бы один из них врёт,
           и полоска качества не имеет права показывать «всё хорошо». */
        val divergencePenalty = if (bearingDivergent) 0.5 else 1.0
        /* Задача A: при потере связи шкала нулевая — уровня и оценок нет,
           в UI остаётся только «НЕТ СВЯЗИ» и «вернитесь по треку». */
        val quality = if (linkLost) 0.0
        else if (mode == NavMode.FOUND) 1.0 else (qs + qd) / 2.0 * divergencePenalty
        // Тренд: если градиента нет, но есть хотя бы два замера — сравниваем их между собой
        val trend2 = if (grad == null || grad.baseM < 10.0) rssiTrend() else trend
        /* v5.3 Section 7: when the window is full but |Δ| stayed below the 3 dB
           significance floor, say so explicitly instead of implying a direction. */
        val trendFinal = when {
            linkLost -> "STEADY"
            trend2 == "STEADY" && trendWindowFull &&
                (trendRawDeltaDb?.let { abs(it) } ?: 0.0) < TREND_MIN_DELTA_DB ->
                "НЕЗНАЧИМО (|Δ| < ${"%.0f".format(TREND_MIN_DELTA_DB)} дБ)"
            else -> trend2
        }
        /* v5.3 Section 7: clamp the RSSI distance estimate. Under the noise floor
           (< -140 dBm) or beyond 3 km the log-distance model is pure extrapolation —
           a 3000 m+ figure reads as "the beacon is hopeless" and destroys trust. */
        val estMClamped = if (sm == null || sm < RSSI_EST_FLOOR_DBM) {
            null
        } else {
            estM?.takeIf { it <= RSSI_EST_MAX_M }
        }

        return NavState(
            mode = mode,
            targetLat = fix?.lat,
            targetLon = fix?.lon,
            distanceM = dist,
            rssiEstM = if (linkLost) null else estMClamped,
            bearingDeg = bearing,
            rssiDb = if (linkLost) null else sm,
            snr = if (linkLost) null else lastSnr,
            quality = quality,
            trend = trendFinal,
            deltaDb = deltaDb,
            gradientReliable = grad?.reliable == true,
            beaconSigmaM = fix?.sigmaM,
            beaconAgeS = fix?.ageS,
            wedgeBearing = wedgeBearing,
            scanPhase = scan.phase.name,
            scanBearing = scan.result?.bearingDeg,
            scanFilledBins = scan.filledBins(),
            rayFixLat = raySolution?.lat,
            rayFixLon = raySolution?.lon,
            rayFixSigmaM = raySolution?.sigmaMajorM,
            advice = adviceText,
            blindPhase = blindPhase?.name,
            blindMode = blindMode,
            blindEstDistanceM = blindEstDistanceM,
            scanPaceHint = scanPrompt?.note?.ifEmpty { null },
            /* «Стоп-и-смотри»: целевой азимут текущего сектора — WebView ведёт
               на него стрелку компаса вместо пеленга на маяк. */
            scanTargetBearingDeg = scanPrompt?.targetDeg,
            /* Диагностика в UI: бины, сектор добора, gate/σ/depth результата. */
            scanDiag = if (scan.phase == Scan360.Phase.RUNNING) {
                val p = scanPrompt
                val tgt = p?.targetDeg
                val binsStr = scan.filledBins().toString() + "/" + scan.binCount
                val topupStr = if (tgt != null) " добор=" + "%.0f".format(tgt) + "° (" + p!!.sectorSamples + "/" + p.sectorTarget + ")" else ""
                binsStr + topupStr + " (" + "%.0f".format(scan.cfg.sectorDeg) + "°/бин)"
            } else scan.result?.let { r ->
                "gate=${r.gate} φ=${"%.0f".format(r.bearingDeg)}° σ≈${"%.0f".format(r.sigmaDeg)}° " +
                    "depth=${"%.1f".format(r.depthDb)} дБ бины=${r.coveredSectors}/${r.totalSectors}"
            },
            scanAbortReason = scanAbortReason,
            scanBinsTotal = scan.binCount,
            // P6: ведомый обход (MOVE→ALIGN→HOLD) — «PACED», не «FREE».
            scanRunPhase = if (scan.phase == Scan360.Phase.RUNNING) "PACED" else null,
            /* Пассивное «живое» окно (ПОИСК БЕЗ КООРДИНАТ): диагностика
               накопления бинов; null — сбор выключен. */
            passiveBins = if (scan.collecting) scan.filledBins() else null,
            /* Сырой S и его давность: UI показывает рядом со сглаженным —
               сглаженное живёт минуты, пользователю нужны данные в моменте. */
            rawS = rawS,
            rawSAgeMs = if (rawSAtMs > 0) System.currentTimeMillis() - rawSAtMs else null,
            /* Относительный сектор: ответ на «повернулся на 90° — маяк всё
               ещё сзади». Считается как φ − курс, без ожидания пакета. */
            relativeBearingDeg = relativeBearingDeg,
            relativeSector = relativeSector,
            /* Компас: честный статус. Раньше о LOW-точности и залипании
               пользователь не узнавал вообще. */
            compassUntrusted = compassUntrusted,
            compassNote = compassNoteForUi(),
            /* Счётчики источников направления отдельно — чтобы «нав.бины 3/8»
               не читалось как «всего 8 точек навигации». */
            gradientSamples = gradient.sampleCount,
            gradientBaseM = grad?.baseM ?: 0.0,
            rayCount = rayFix.size(),
            /* T7: честный статус компаса по точности и источник стрелки —
               UI показывает, КЕМ сейчас ведётся пеленг. */
            headingAccuracyUnreliable =
                headingAccuracy != null && headingAccuracy!! < SENSOR_ACCURACY_MIN,
            bearingSource = bearingSource,
            raySpreadDeg = raySolution?.baseSpreadDeg ?: 0.0,
            /* P6: прозрачность ведомого скана — ETA, режим стрелки, доворот. */
            scanEtaMs = scanPrompt?.etaMs ?: 0,
            scanMoving = scanPrompt?.moving ?: false,
            scanAlignErrDeg = scanPrompt?.alignErrDeg,
            // ── G0: диагностика GO_TO ──
            beaconRejectReason = beacon.lastRejectReason,
            deltaFailStreak = deltaFailStreak,
            goToBlockedReason = goToBlockedReason(),
            positionAgeS = fix?.ageS,
            positionSats = fix?.sats,
            positionSource = beacon.lastPositionSource,
            lastPositionRxMs = lastPositionRxMs,
            ownCoarseUsed = bearingOwnCoarseUsed,
            // ── T3.3: расхождение источников пеленга ──
            bearingSpreadDeg = bearingSpreadDeg,
            bearingDivergent = bearingDivergent,
            bearingDivergenceNote = bearingDivergenceNote,
            // ── T3.3.4: watchdog крепления ──
            mountSuspect = mountSuspect,
            mountNote = mountNote,
            // ── Задача A: потеря связи ──
            rssiAgeMs = rssiAgeMs,
            linkWarn = linkWarn,
            linkLost = linkLost,
            // ── Задача B: область вероятности и «куда идти» ──
            region = navRegion,
            walkBearingDeg = walkBearingDeg,
            walkDistM = walkDistM,
            rssiFastDb = fastSignalDb(),
            // ── Block C: hot/cold guidance ──
            hotColdState = hotColdStateForUi,
            hotColdDeltaDb = hotColdDeltaForUi,
            rayFixRays = rayFixRays,
            // ── ARROW_TRACE: полевая отладка писателя стрелки ──
            arrowTrace = arrowTrace.toList(),

            // ── Explicit arrow mode and GNSS frozen state ──
            arrowMode = arrowMode.name,
            ownFrozen = ownFrozen,

            // ── v5 P3: зонный арбитраж стрелки (Regime поверх FSM NavMode) ──
            //
            // Три поля контракта UI: режим, чем удерживается стрелка и возраст
            // удержания. Чтение ЧИСТОЕ: [currentRegime]/[currentArrowHold] —
            // геттеры над состоянием, которое записал [recompute]; [holdAgeMs]
            // меряется от якоря [lastValidArrowMs] (момент последнего СВЕЖЕГО
            // азимута), поэтому сам факт показа «удержания» его не продлевает.
            regime = regime.name,
            arrowHold = arrowHold.name,
            holdAgeMs = holdAgeMs,

            /* v5 P3: ownFresh — четвёртое поле контракта UI. Формально в §6
               перечислены три поля, но правило бейджа «НЕТ СВОЕЙ ПОЗИЦИИ»
               (§6.3) требует знать свежесть своей позиции в WebView, а
               [ownFresh] — только публичное свойство движка. Проброс
               односторонний и не меняет поведение: движок продолжает мерить
               свежесть сам, UI лишь читает результат. */
            ownFresh = ownFresh,
        )
    }

    companion object {
        private const val TAG = "NavigatorEngine"

        /** T2.1: периоды пинга (мс): 8 с ускоренный (во время скана), 12 с базовый. */
        const val SCAN_FAST_PING_PERIOD_MS = 8_000L
        const val SCAN_SLOW_PING_PERIOD_MS = 12_000L

        /** Receive-delivery compensation for BLE and USB serial transports. */
        const val RX_LATENCY_BLE_MS = 550L
        const val RX_LATENCY_USB_MS = 300L

        /** Пакеты не выбранного узла — для редкой диагностики. */
        /** Радиус, внутри которого градиент на всенаправленных ещё что-то знает. */
        const val GRADIENT_CONE_M = 250.0

        /** Сколько сглаженных замеров в окне «приближаюсь/удаляюсь» без градиента. */
        const val TREND_WINDOW = 6

        /** Окно медианы перед EMA (нечётное). */
        const val RAW_WINDOW = 3

        /** Точность собственного фикса для навигации, м; выше — «грубый» (cell/Wi-Fi). */
        const val MAX_OWN_ACCURACY_M = 150.0

        /** Гистерезис порога CLOSE, дБ (защита от дёргания режимов на шумящем RSSI). */
        const val CLOSE_HYSTERESIS_DB = 4.0

        /** Block B: dwell против выброса из CLOSE, пакетов подряд. */
        const val CLOSE_EXIT_STREAK = 3

        /** Block B: порог «blind FOUND» (убрать GPS), дБм. */
        const val FOUND_RSSI_DBM = -45.0

        /** Block B: серия пакетов ≥ FOUND_RSSI_DBM для blind FOUND. */
        const val FOUND_RSSI_STREAK = 3

        /**
         * Section 1 (Mode Hysteresis): минимальное время (мс) в FOUND/CLOSE
         * перед допустимым понижением. Предотвращает мгновенный downgrading
         * при одиночном всплеске /падения RSSI.
         */
        const val MODE_DOWNGRADE_DWELL_MS = 15_000L

        /**
         * Section 1: серия DIRECT (hops==0) пакетов ниже exit-порога
         * для подтверждения понижения из FOUND/CLOSE.
         */
        const val MODE_DOWNGRADE_STREAK = 6

        /** G2: порог σ координат маяка для GO_TO, м. */
        const val GO_TO_SIGMA_M = 100.0

        /** Задача A: маяк молчит столько — warn («маяк молчит»), мс. */
        const val LINK_WARN_MS = 90_000L

        /** Задача A: маяк молчит столько — связь потеряна, мс. */
        const val LINK_LOST_MS = 120_000L

        /** Задача B: гейты региона RayFix: σ-эллипс и разнос базы. */
        const val RAY_REGION_SIGMA_M = 150.0
        const val RAY_REGION_BASE_DEG = 30.0

        /** Задача B: гейт региона SpatialLocator (только informative). */
        const val SPATIAL_REGION_SIGMA_M = 300.0

        /** Spatial arrow gate: arrow drives only when σ ≤ 120 m. Region on map still uses SPATIAL_REGION_SIGMA_M (300 m). */
        const val SPATIAL_ARROW_SIGMA_M = 120.0

        /** Задача B: clamp дистанции «куда идти», м. */
        const val WALK_DIST_MIN_M = 50.0
        const val WALK_DIST_MAX_M = 100.0

        /**
         * G5: физический потолок кросс-валидации координат ↔ сигнал, м.
         * Дальше при любом правдоподобном S связь невозможна — фикс
         * stale/manual (фантомный Монблан 2582 км при −94 дБм). 25 км:
         * допуск G5 distanceFrom(−94)·20+1000 ≈ 103 км сам по себе фантома
         * в тысячи километров не отсекает — потолок и есть та защита.
         */
        const val CROSS_CHECK_MAX_M = 25_000.0

        /** G4: допуск |Δ| (дБ) Δ-теста на некалиброванной... по калиброванной модели. */
        const val DELTA_TOL_DB = 15.0

        /** G4: сколько отказов Δ-теста подряд блокируют GO_TO (при age > 60 с). */
        const val DELTA_FAIL_MAX = 3

        /** Рейт-лимит добавления градиент-луча в rayFix, мс. */
        const val GRADIENT_RAY_INTERVAL_MS = 30_000L

        /** T2.3: clamp честного веса градиент-луча (gain·base/(2σ_r)). */
        const val GRADIENT_RAY_CONF_MIN = 0.2
        const val GRADIENT_RAY_CONF_MAX = 0.6

        /** Рейт-лимит пересчёта пространственной оценки (T8), мс. */
        const val SPATIAL_FIX_INTERVAL_MS = 30_000L

        /**
         * PHYS-фикс (арбитраж): жёсткий порог кросс-проверки spatial против
         * оценки дистанции RSSI. Физика RSSI-локации даёт σ ~20–30 % от
         * дистанции при хорошей калибровке — расхождение > 2× (или < ½)
         * означает, что один из источников врёт. Порог согласован с Qwen
         * (вместо мягкого 4×, который пропускал бы estM=120/spatial=30 и
         * наоборот отсёк бы согласованные случаи).
         */
        const val SPATIAL_CROSS_CHECK_FACTOR = 2.0

        /** Fix 4: cross-check factor for uncalibrated n (DEFAULT/ONE_TAP). */
        const val SPATIAL_CROSS_CHECK_FACTOR_UNCAL = 3.0

        /** Азимут считается «изменившимся» при сдвиге больше этого порога, градусы. */
        const val HEADING_CHANGE_DEG = 2.0

        /**
         * Азимут не менялся дольше — «залип» (поток идёт, значение стоит).
         * 8 с: при 15 Гц и шуме ±0.5° честный поворот на месте всегда даёт
         * серию изменений, а стоп сенсора — нет.
         */
        const val HEADING_STALE_MS = 8_000L

        /** Азимут не поступал дольше — поток сенсора остановился. */
        const val HEADING_SILENT_MS = 3_000L

        /**
         * Точность SENSOR_STATUS ниже этого — курсу не верим (LOW = 1).
         *
         * G: порог НАМЕРЕННО строгий и НЕ снижается. SENSOR_STATUS_ACCURATE(3)
         * — единственный уровень, на котором fusion-азимут привязан к магнитному
         * северу с точностью, годной для пеленга; MEDIUM(2) на Poco/MIUI
         * типично означает «магнитометр не откалиброван / рядом железо», и
         * ослабление порога вернуло бы ровно тот баг, который чинил T1.5:
         * «повернул на запад — стрелка на востоке». Правильное действие
         * пользователя — калибровка (бейдж #cmpbadge + инструкция в advice),
         * а не доверие сырому курсу.
         *
         * A7: Android onAccuracyChanged — шкала 0..3 (не 10/20/30)!
         */
        const val SENSOR_ACCURACY_MIN = 2

        /** Рейт-лимит строки лога курса в logcat, мс. */
        const val HEADING_LOG_INTERVAL_MS = 2_000L

        /**
         * Минимум заполненных бинов модели круга, чтобы показывать относительный
         * сектор. 3 — порог фита quickFit (бинов < 3 система вырождена); ниже
         * φ не имеет смысла и «СЗАДИ» было бы угадыванием.
         */
        const val MIN_BINS_FOR_SECTOR = 3

        /** Половина сектора «СПЕРЕДИ»/«СЗАДИ», градусы (±45 вокруг оси). */
        const val SECTOR_HALF_DEG = 45.0

        // ── T5: единый писатель стрелки ───────────────────────────────────

        /**
         * Гистерезис источника: новый источник (scan ↔ blind ↔ градиент)
         * übernimmt стрелку только после N тиков преимущества подряд —
         * одиночные всплески «лучше» больше не дёргают bearing.
         *
         * PHYS-фикс (нестабильная стрелка 24.12): поднято с 2 до 5 — при
         * 1 Гц это 5 с гистерезиса. Конкурирующие RF-источники (пассивная
         * модель круга, градиент, spatial) на мультипате расходятся на
         * ~180° и дёргают друг друга быстрее, чем 2 тика успевали погасить
         * всплеск: полевой симптом — «стрелка вперёд → резко назад → вбок».
         * 5 тиков отсекают дребезг; смена после РЕАЛЬНОГО преимущества
         * всё равно происходит за 5 с — инертность в пределах нормы.
         */
        const val SOURCE_SWITCH_STREAK = 5

        /** Круговой EMA сглаживания bearing: α = 0.35 за тик. */
        const val BEARING_EMA_ALPHA = 0.35

        /**
         * T3.3: порог попарного расхождения источников пеленга, градусы.
         * 45° — один бин «стоп-и-смотри»: пеленги из независимых каналов,
         * сходящиеся в пределах одного бина, согласованы по построению;
         * больший разнос означает, что хотя бы один канал врёт.
         */
        const val SOURCE_DIVERGENCE_DEG = 45.0

        /**
         * T3.3: сколько тиков подряд расхождение должно держаться, чтобы
         * флаг поднялся. Одиночный мультипатный выброс флага не даёт.
         */
        const val SOURCE_DIVERGENCE_STREAK = 3

        /**
         * PHYS-фикс (scan360-postfilter): анти-флик φ скана vs градиент.
         * Разнос > 135° устойчиво (streak ≥ 3 тиков) → скан-результат
         * отклоняется (φ±180° — переворот на оси тела, полевой провал
         * «Пик 360°: 206°» → «20°»). Streak 3 — как у divergence-гейта.
         */
        const val SCAN_ANTI_FLIP_DEG = 135.0
        const val SCAN_ANTI_FLIP_STREAK = 3

        // ── T3.3.4: watchdog крепления ───────────────────────────────────────

        /**
         * T3.3.4: окно медианы watchdog, замеров. 5 сырых S ≈ минута при пакете
         * раз в 12 с: короче — шум одного мультипата выглядит как скачок;
         * дольше — реакция на расшатанное крепление запаздывает.
         */
        const val MOUNT_WINDOW = 5

        /**
         * T3.3.4: скачок медианы уровня, дБ, после которого подозрение включается.
         * 6 дБ ≈ вдвое по мощности: столько уровень меняется при переходе
         * антенны «в себя / в сторону» — то есть при смене хвата, а не при ходьбе.
         */
        const val MOUNT_JUMP_DB = 6.0

        /** T3.3.4: сдвиг позиции, при котором скачок объясняется ходьбой, м. */
        const val MOUNT_STILL_M = 2.0

        /** T3.3.4: разворот курса, при котором скачок объясняется тенью тела, °. */
        const val MOUNT_STILL_HEADING_DEG = 10.0

        /** T3.3.4: замеров подряд со скачком — подтверждение подозрения. */
        const val MOUNT_JUMP_STREAK = 2

        /**
         * Slew-limit сглаживания: ≥30°/с — разворот на 90° completes за ≤3 с
         * даже при медленном потоке тиков; стрелка не отстаёт >1 с на
         * типичной скорости поворота пользователя.
         */
        const val BEARING_MAX_SLEW_DPS = 30.0

        /** v5.3: Own-fix expiry threshold — fixes older than 45s are treated as ABSENT. */
        const val OWN_FIX_MAX_AGE_MS = 45_000L

        /**
         * v5.3 Section 5: current-cell median at/above this level means the receiver
         * is saturating (target ~5–15 m). The advice becomes "pivot in place, look for
         * the peak" — never "РОВНО — смените направление".
         */
        const val SATURATION_ADVICE_DBM = -35.0

        /**
         * v5.3 Section 5: minimum own→bestCell distance for the RECEDE arrow to be
         * worth drawing (closer than this the target is effectively at your feet).
         */
        const val BEST_CELL_MIN_DIST_M = 15.0

        /** v5.3 Section 6: FOUND latch — spatialFix sigma gate for chain step (b). */
        const val FOUND_SPATIAL_SIGMA_M = 120.0

        /** v5.3 Section 6: FOUND latch — own→bestCell radius for chain step (a). */
        const val FOUND_BEST_CELL_MAX_DIST_M = 20.0

        /** v5.3 Section 6: FOUND latch — bestCell hard age (10 min). */
        const val FOUND_BEST_CELL_MAX_AGE_MS = 600_000L

        /** v5.3 Section 6: FOUND latch — latched bearing freshness (60 s). */
        const val FOUND_LATCH_MAX_AGE_MS = 60_000L

        /**
         * v5.3 Section 7: minimum |Δ| (dB) for a trend to be reported. Below it the
         * change is inside measurement noise, and the UI shows "НЕЗНАЧИМО".
         */
        const val TREND_MIN_DELTA_DB = 3.0

        /** v5.3 Section 7: RSSI below this is under the noise floor — estM is meaningless. */
        const val RSSI_EST_FLOOR_DBM = -140.0

        /** v5.3 Section 7: clamp for rssiEstM — anything beyond is a calibration artifact. */
        const val RSSI_EST_MAX_M = 3000.0

        /** v5.3 Section 8: rate limit for the compass-block diagnostics log. */
        const val COMPASS_DIAG_INTERVAL_MS = 30_000L

        // ── v5: Regime-слой (зонный арбитраж стрелки поверх FSM NavMode) ─────
        //
        // Инвариант §1: FSM NavMode — READ-ONLY. Ни одна константа выше
        // (CLOSE_DBM, CLOSE_HYSTERESIS_DB, CLOSE_EXIT_STREAK, FOUND_RSSI_DBM,
        // FOUND_RSSI_STREAK, MODE_DOWNGRADE_*, FOUND_LATCH_MAX_AGE_MS,
        // FOUND_SPATIAL_SIGMA_M, FOUND_BEST_CELL_*, SOURCE_SWITCH_STREAK,
        // BEARING_EMA_ALPHA, BEARING_MAX_SLEW_DPS) regime-слоем НЕ меняется.
        // Regime читает mode/fastS/счётчики, но не пишет их.

        /**
         * v5 §7: прод-дефолт зонного арбитража. Новый арбитраж включён в ветке
         * HOT_COLD; [ArrowMode] и семантика AUTO/SCAN_360 не меняются.
         * Runtime-переключение для симуляции — параметром
         * `SessionReplay.simulate(..., zonedArbiter)`, НЕ этой константой.
         */
        const val ZONED_ARBITER = true

        /** v5 §7: минимальная дистанция входа в ZONE_GUIDE, м (2σ-гейт). */
        const val REGIME_FAR_ENTER_MIN_M = 60.0

        /** v5 §7: минимальная дистанция входа в NEAR_ZONE, м (1.5σ-гейт). */
        const val REGIME_NEAR_ENTER_MIN_M = 30.0

        /** v5 §7: вход NEAR по уровню, дБм (нужно 2 прямых пакета подряд). */
        const val REGIME_NEAR_RSSI_ENTER = -60.0

        /**
         * v5.1: эластичное вето геометрии NEAR — GEOMETRIC-вход в NEAR_ZONE
         * (dist ≤ max(1.5σ, 30 м)) разрешён только при fastS == null ИЛИ
         * fastS ≥ −75 дБм. Уровень слабее veto цели в 1.5σ зоны быть не
         * может: значит spatialFix устарел («пустой центр», session-20261228),
         * и держаться за его геометрию нельзя.
         */
        const val REGIME_NEAR_RSSI_VETO_DBM = -75.0

        /** v5 §7: выход NEAR→ZONE по уровню, дБм (гистерезис к входу). */
        const val REGIME_NEAR_EXIT_DBM = -65.0

        /** v5 §7: вход PROXIMITY по уровню в CLOSE, дБм. */
        const val PROXIMITY_CLOSE_DBM = -50.0

        /** v5 §7: выход PROXIMITY по уровню (прямые пакеты), дБм. */
        const val PROXIMITY_EXIT_DBM = -60.0

        /** v5 §7: own→bestCell радиус, м — «маяк под ногами». */
        const val PROXIMITY_MIN_CELL_DIST_M = 5.0

        /** v5 §7: прямых пакетов ≥ −45 дБм подряд для входа PROXIMITY. */
        const val REGIME_PROX_ENTER_STREAK = 3

        /** v5 §7: прямых пакетов < −60 дБм подряд для выхода из PROXIMITY. */
        const val REGIME_PROX_EXIT_STREAK = 3

        /**
         * v5 §7: TTL латча PROXIMITY, мс (5 мин). Намеренно НЕ [FOUND_LATCH_MAX_AGE_MS]
         * (60 с): у цели стрелка обязана жить, иначе она умрёт в 5–15 м от маяка —
         * ровно тот дефект, который чинит этот этап.
         */
        const val PROXIMITY_LATCH_TTL_MS = 300_000L

        /**
         * v5 §7: бюджет удержания (hold) для BOOT/NEAR/ZONE, мс.
         * Якорь — [lastValidArrowMs] (момент последнего СВЕЖЕГО, не-hold азимута).
         * PROXIMITY использует [PROXIMITY_LATCH_TTL_MS] вместо этого значения.
         */
        const val REGIME_HOLD_TTL_MS = 20_000L

        /**
         * v5 §7: под-лимит транзиентного null АКТИВНОГО источника, мс.
         * Применяется только в [publishBearing] и НЕ стекается с regime-hold:
         * когда regime вернул null/hold-истёк — писатель не продлевает удержание.
         */
        const val NULL_HOLD_MAX_MS = 10_000L

        /** v5 §7: TIME-фолбэк HotCold при голодании DIST, мс (20 с). */
        const val HC_TIME_FALLBACK_MS = 20_000L

        /** v5 §7: точность own-фикса, выше которой добавка в одометр пропускается, м. */
        const val HC_MAX_ACC_M = 35.0

        /**
         * v5.1 (§3.2) «пустой центр»: радиус OWN→центр spatialFix, внутри
         * которого own считается стоящим у центра, м.
         */
        const val ZONE_EMPTY_CENTER_RADIUS_M = 35.0

        /** v5.1 (§3.2): уровень цели, слабее которого центром быть не может, дБм. */
        const val ZONE_EMPTY_CENTER_SFAST_DBM = -72.0

        /** v5.1 (§3.2): подряд сларых пакетов у центра, чтобы разрешить обрезку. */
        const val ZONE_EMPTY_CENTER_STREAK = 2

        /** v5.1 (§3.2): COOLDOWN между обрезками spatialLog, мс. */
        const val ZONE_REEXPAND_COOLDOWN_MS = 60_000L

        /** v5 §7: заполненных бинов, чтобы пассив вёл стрелку. */
        const val PASSIVE_MIN_BINS = 5

        /** v5 §7: TTL свежего ручного скана, мс (3 мин). */
        const val MANUAL_OVERRIDE_TTL_MS = 180_000L

        /**
         * v5 §3: прямых пакетов RECEDE подряд, после которых hold
         * инвалидируется (BOOT/NEAR/ZONE). PROXIMITY-латч не инвалидируется.
         */
        const val REGIME_RECEDE_INVALIDATE_STREAK = 2

        /**
         * v5 §3: бейдж «НЕТ ПЕЛЕНГА» — бюджет удержания истёк, стрелки нет.
         * Ровно это состояние и есть чинимый полевой дефект: раньше оно
         * выглядело как «приложение сломалось», а не как «данных нет».
         */
        const val BADGE_NO_BEARING = "НЕТ ПЕЛЕНГА"
    }
}

