package com.example.loranav.core

/** Источник координат в Position маяка (маппинг LocSource из mesh.proto). */
enum class LocSource { UNSET, MANUAL, LOCAL, REMOTE, OTHER }

/** Позиция, извлечённая из POSITION_APP-пакета узла (протокол-независимая). */
data class MeshPosition(
    val lat: Double,
    val lon: Double,
    val altM: Int,
    /** Epoch-секунды фиксации GPS; 0 — фиксации не было. */
    val timeSec: Long,
    val source: LocSource,
    val sats: Int,
    /**_bits точности из Position.precision_bits (0 — не передавалось). */
    val precisionBits: Int,
)

/** Один принятый меш-пакет, пригодный для навигации. */
data class MeshSample(
    val nodeNum: Long,
    /** rx_rssi из MeshPacket (не Data!); null если поле не заполнено. */
    val rssiDb: Int?,
    val snr: Double?,
    /** hop_start - hop_limit; 0 — прямое измерение. */
    val hops: Int,
    val viaMqtt: Boolean,
    val portNum: Int,
    val position: MeshPosition?,
    val rxTimeSec: Long,
    /**
     * id меш-пакета (MeshPacket.id): дедуп burst-повторов в скане — один пакет
     * не должен давать несколько сэмплов в бин (position+routing-ack+nodeinfo
     * в одну секунду). 0 — не передан (дедуп отключён).
     */
    val packetId: Int = 0,
)

/**
 * Узел из node-db (для панели «Модули в эфире»).
 *
 * @property lastHeardSec last_heard из node-db — epoch-секунды, когда узел был услышан
 *   ЛЮБОЙ станцией сети (не обязательно нашим радио). Именно по нему приложение
 *   Meshtastic рисует «online» и поэтому не нужно ничего ждать после подключения.
 * @property hopsAway hops_away из node-db — ретрансляции до узла (0 = прямой сосед);
 *   null — неизвестно.
 * @property liveRssiDb rx_rssi последнего пакета, принятого НАШИМ приёмником в этой сессии;
 *   null — в этой сессии его не слышали (узел известен только из node-db).
 * @property live true — пакет узла принят нашим радио в этой сессии (годен для пеленга).
 * @property liveHops ретрансляции последнего живого пакета (0 — прямой приём, пеленгуем).
 * @property liveAgeMs давность последнего живого приёма, мс.
 */
data class MeshNode(
    val id: Long,
    val longName: String?,
    val shortName: String?,
    val lat: Double?,
    val lon: Double?,
    val lastHeardSec: Long,
    /** SNR последнего пакета из node-db (сеть целиком); для пеленга не используется. */
    val lastSnr: Double? = null,
    val hopsAway: Int? = null,
    val viaMqtt: Boolean = false,
    /** RSSI последнего пакета, принятого НАШИМ радио (для пеленга и шкалы сигнала). */
    val liveRssiDb: Int? = null,
    val liveSnr: Double? = null,
    val liveHops: Int? = null,
    val liveAgeMs: Long? = null,
    /** Пеленгуем: пакет принят нашим радио напрямую (hops == 0), не через MQTT. */
    val live: Boolean = false,
) {
    /** Человекочитаемый идентификатор: !a1b2c3d4. */
    val hexId: String get() = "!%08x".format(id)

    /** Отображаемое имя: длинное → короткое → hex-id. */
    val displayName: String get() = longName ?: shortName ?: hexId

    /** Давность, с которой узел вообще был услышан сетью (сек), null — никогда. */
    fun networkAgeSec(nowSec: Long = System.currentTimeMillis() / 1000L): Long? =
        lastHeardSec.takeIf { it > 0 }?.let { (nowSec - it).coerceAtLeast(0L) }
}

/** Fix собственной позиции телефона. */
data class OwnFix(
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val speedMps: Float,
    val tsMs: Long,
    val courseDeg: Float? = null,
)

/** Режимы машины состояний пеленга (по TZ: COLD → GO_TO → GRADIENT → CLOSE → FOUND). */
enum class NavMode { COLD, GO_TO, GRADIENT, CLOSE, FOUND }

/**
 * Область вероятности местонахождения маяка для карты (задача B).
 *
 * Один регион за раз; источник подписан ([source]). Полуоси эллипса
 * ([semiMajorM]/[semiMinorM]) и азимут большой оси ([azimuthDeg]) берутся
 * из СУЩЕСТВУЮЩИХ оценок: [SpatialLocator.Fix] (эллипс облака),
 * [RayFix.Solution] (σ-эллипс) или GPS-фикса маяка (круг σ).
 */
data class NavRegion(
    /** Источник оценки: "gps" (GPS маяка) / "ray" (RayFix) / "spatial" (SpatialLocator). */
    val source: String,
    val lat: Double,
    val lon: Double,
    /** Большая полуось эллипса (для gps — σ), метры. */
    val semiMajorM: Double,
    /** Малая полуось эллипса, метры. */
    val semiMinorM: Double,
    /** Азимут БОЛЬШОЙ оси, градусы (0 = север); NaN — ориентация оси не определена. */
    val azimuthDeg: Double,
    /** Неопределённость σ, метры (для UI-подписи «±N м»). */
    val sigmaM: Double,
    /** Зеркальная неоднозначность (2 гипотезы) — SpatialLocator.bimodal. */
    val mirror: Boolean = false,
    /** Число точек/лучей, вошедших в оценку. */
    val usedPoints: Int = 0,
    /** Возраст оценки, с (null — неизвестен, напр. у RayFix). */
    val ageS: Double? = null,
)

/** Снимок состояния навигатора для UI. */
data class NavState(
    val mode: NavMode,
    val targetLat: Double?,
    val targetLon: Double?,
    /** Дистанция до GPS-точки маяка (если фикс валиден). */
    val distanceM: Double?,
    /** Оценка дистанции по RSSI (null при насыщении приёмника). */
    val rssiEstM: Double?,
    /** Рекомендованный пеленг, градусы (0 = север). */
    val bearingDeg: Double?,
    val rssiDb: Double?,
    val snr: Double?,
    /** Полоска качества 0..1. */
    val quality: Double,
    /** "APPROACH" / "RECEDE" / "STEADY". */
    val trend: String,
    /** Δ = измеренный RSSI − предсказанный, дБ (тест непротиворечивости GPS/RSSI). */
    val deltaDb: Double?,
    val gradientReliable: Boolean,
    val beaconSigmaM: Double?,
    val beaconAgeS: Double?,
    /**
     * Направление, В КОТОРОМ ДВИГАЛИСЬ, когда сигнал упал ≥3 дБ (теневой клин).
     * Цель точно НЕ в этой полуплоскости; обратное направление (−180°) — на цель.
     */
    val wedgeBearing: Double?,
    val scanPhase: String,
    val scanBearing: Double?,
    /** Покрытие скана: заполненные бины из Scan360.MIN_FILLED_BINS. */
    val scanFilledBins: Int = 0,
    /** Оценка координат цели пересечением лучей (RayFix), null — вырожденные лучи. */
    val rayFixLat: Double? = null,
    val rayFixLon: Double? = null,
    /** Эллипс неопределённости оценки по лучам: большая полуось, метры. */
    val rayFixSigmaM: Double? = null,
    val advice: String,
    /**
     * Слепой поиск по сигналу (без GPS маяка): фаза для UI/подсказок.
     * null — слепой режим не активен (есть достоверный GPS маяка и кнопка выкл).
     */
    val blindPhase: String? = null,
    /** true — «ПОИСК БЕЗ КООРДИНАТ» включён принудительно пользователем. */
    val blindMode: Boolean = false,
    /** Оценка дистанции слепым поиском, м (null — не оценивается). */
    val blindEstDistanceM: Double? = null,
    /** Подсказка темпа Скан-360° («крутитесь медленно», «ЗАМИРАЙТЕ…»). */
    val scanPaceHint: String? = null,
    /**
     * Целевой азимут «стоп-и-смотри» для Скан-360°: центр ближайшего незаполненного
     * бина. Стрелка компаса ведёт пользователя на этот угол; null — скан не идёт.
     */
    val scanTargetBearingDeg: Double? = null,
    /**
     * Диагностика Скан-360° для UI: «почему бины не копятся» — принято сэмплов,
     * в текущем секторе, азимут компаса. Показываем пользователю вместо гадания
     * по logcat (на MIUI/LineageOS debug-логи режутся прошивкой).
     */
    val scanDiag: String? = null,
    /** Причина abort скана (насыщение/пропали пакеты) — для advice; null — скан цел. */
    val scanAbortReason: String? = null,
    /** Число бинов текущего прогона (8 бинов × 45°). */
    val scanBinsTotal: Int = 0,
    /** Текущая фаза прогона скана (см. scanRunPhase в Engine; null — скан не идёт). */
    val scanRunPhase: String? = null,
    /**
     * Заполненные бины пассивного «живого» окна (ПОИСК БЕЗ КООРДИНАТ без
     * СКАН 360). null — пассивный сбор выключен.
     */
    val passiveBins: Int? = null,
    /**
     * Сырой уровень S (дБм) последнего пакета — БЕЗ медианы и EMA.
     * UI показывает его рядом со сглаженным: сглаженное живёт минуты
     * (EMA по времени), а нужно «данные в моменте».
     */
    val rawS: Double? = null,
    /** Давность [rawS], мс; null — пакета ещё не было. */
    val rawSAgeMs: Long? = null,
    /**
     * Относительное положение цели от курса: φ модели − курс, градусы
     * (0 = спереди, 90 = справа, 180 = сзади). null — модели нет.
     */
    val relativeBearingDeg: Double? = null,
    /** Сектор цели: «СПЕРЕДИ»/«СПРАВА»/«СЗАДИ»/«СЛЕВА»; null — нет модели. */
    val relativeSector: String? = null,
    /**
     * Курс компаса недостоверен (нет магнитометра или точность LOW/UNRELIABLE):
     * UI подписывает это явно, иначе «повернул на запад — стрелка на востоке»
     * выглядит как баг навигации, а не как проблема датчика.
     */
    val compassUntrusted: Boolean = false,
    /** Причина недостоверности курса для UI; null — компас достоверен. */
    val compassNote: String? = null,
    /** Счётчик сэмплов градиента (для строки «градиент: N сэмплов / база M м»). */
    val gradientSamples: Int = 0,
    /** База градиента, м (0 — базы нет). */
    val gradientBaseM: Double = 0.0,
    /** Число лучей в RayFix — «лучи: K/6». */
    val rayCount: Int = 0,
    /**
     * Точность fusion-датчика ниже порога (SENSOR_STATUS LOW/UNRELIABLE):
     * отдельный флаг от compassUntrusted (там ещё «нет магнитометра») —
     * UI подписывает именно причину «курс недостоверен».
     */
    val headingAccuracyUnreliable: Boolean = false,
    /**
     * Источник текущей стрелки: «scan-target» (стоп-и-смотри), «nav»
     * (computeBearing: GPS/RayFix/градиент/φ) или «blind» (слепой арбитраж);
     * null — стрелки нет. Прозрачность: видно, КЕМ сейчас ведётся пеленг.
     */
    val bearingSource: String? = null,
    /**
     * Угловой разнос базы лучей RayFix, градусы (0 — лучей <2): для строки
     * «лучи K/6 (разнос D°)» — почему оценка вырождена или достоверна.
     */
    val raySpreadDeg: Double = 0.0,
    // ── P6: прозрачность ведомого скана ─────────────────────────────────────
    /** Расчётное время до финиша ведомого обхода, мс (0 — скан не идёт). */
    val scanEtaMs: Long = 0,
    /** Стрелка ведомого скана ещё ползёт к центру бина (MOVE). */
    val scanMoving: Boolean = false,
    /** Несовмещение курса со центром бина при ALIGN, градусы (null — не ALIGN). */
    val scanAlignErrDeg: Double? = null,

    // ── G0: диагностика GO_TO — почему режим не включается ────────────────────
    /** Причина последнего отказа beacon.accept принять позицию (null — позиция принята/нет пакетов). */
    val beaconRejectReason: String? = null,
    /** Серия отказов Δ-теста подряд (расхождение координат и сигнала). */
    val deltaFailStreak: Int = 0,
    /** Явная причина блокировки GO_TO (null — GO_TO разрешён). */
    val goToBlockedReason: String? = null,
    /** Возраст принятой позиции маяка, с (null — позиции не было). */
    val positionAgeS: Double? = null,
    /** Спутников в фиксе маяка (null — позиции не было). */
    val positionSats: Int? = null,
    /** Источник координат маяка (LOCAL и т.п.). */
    val positionSource: String? = null,
    /** Момент приёма позиции маяка, мс (0 — не принималась). */
    val lastPositionRxMs: Long = 0L,
    /** true — стрелка в GO_TO ведётся по грубому собственному фиксу (cell/Wi-Fi). */
    val ownCoarseUsed: Boolean = false,

    // ── T3.3: расхождение независимых источников пеленга ─────────────────────
    /**
     * Максимум попарной разницы достоверных источников пеленга, градусы
     * (0.0 — расхождения нет или источников меньше двух).
     * Источники: результат скана φ, пространственная оценка, RayFix-лучи,
     * градиент. Большое значение означает, что хотя бы один из них врёт
     * (мультипат в скане, ошибка калибровки, разворот корпуса).
     */
    val bearingSpreadDeg: Double = 0.0,
    /**
     * Расхождение подтверждено: разрозненность держится
     * [NavigatorEngine.SOURCE_DIVERGENCE_STREAK] тиков подряд.
     * UI понижает уверенность и просит повторить скан с другой точки.
     */
    val bearingDivergent: Boolean = false,
    /** Явная причина расхождения для advice; null — расхождения нет. */
    val bearingDivergenceNote: String? = null,

    // ── T3.3.4: watchdog крепления пеленгатора ───────────────────────────
    /**
     * Уровень скакнул > 6 дБ БЕЗ смены позиции (< 2 м) и курса (< 10°):
     * при едином хвате такое изменение физически невозможно объяснить
     * ни расстоянием, ни тенью тела — пеленгатор расшатался (крючок, антенна легла
     * на тело, рука закрыла штырь). Подтверждено [NavigatorEngine.MOUNT_JUMP_STREAK]
     * замеров подряд.
     */
    val mountSuspect: Boolean = false,
    /** Подсказка «проверьте крепление пеленгатора»; null — подозрений нет. */
    val mountNote: String? = null,

    // --- Задача A: потеря связи с маяком ---
    /**
     * Давность последнего ПРЯМОГО пакета маяка, мс; null — прямого пакета
     * ещё не было (watchdog молчит, чтобы не кричать «связи нет» до первого
     * кадра). Считается от rawSAtMs.
     */
    val rssiAgeMs: Long? = null,
    /** маяк молчит дольше LINK_WARN_MS (90 с) — жёлтое предупреждение UI. */
    val linkWarn: Boolean = false,
    /**
     * маяк молчит дольше LINK_LOST_MS (120 с): RF-состояние очищено,
     * rssiDb/rssiEstM = null, quality = 0, trend = STEADY; живые RF-источники
     * стрелки запрещены, остаются координатные оценки (GPS маяка / RayFix /
     * SpatialLocator). advice: «вернитесь по треку».
     */
    val linkLost: Boolean = false,

    // --- Задача B: область вероятности и «куда идти» ---
    /**
     * Область вероятности местонахождения маяка (один регион за раз,
     * с подписью источника); null — ни один источник не прошёл свой гейт.
     */
    val region: NavRegion? = null,
    /** Азимут линии «куда идти» = текущий bearing (единый писатель). */
    val walkBearingDeg: Double? = null,
    /** Длина шага «куда идти», м; null — оценки нет. */
    val walkDistM: Double? = null,

    /** Block B: быстрый уровень S (медиана 5 пакетов, дБм); null — окна нет. */
    val rssiFastDb: Double? = null,

    /** Block C: состояние Hot/Cold (APPROACH/RECEDE/FLAT); null — не активен. */
    val hotColdState: String? = null,
    /** Block C: Δ уровня Hot/Cold (curr−prev медиана), дБ; null — нет. */
    val hotColdDeltaDb: Double? = null,
    /** Block C: лучи RayFix для слоя карты «Лучи» (пусто — лучей нет). */
    val rayFixRays: List<RayFix.Ray> = emptyList(),

    // ── ARROW_TRACE: полевая отладка писателя стрелки (24.12) ────────────────
    /**
     * Последние строки ARROW_TRACE (≤ 10, свежие в конце): кто вёл стрелку
     * в последние тики — источник, raw-азимуты nav/blind, дельта, switched.
     * Показываются в UI по долгому тапу на компас — без adb в поле.
     */
    val arrowTrace: List<String> = emptyList(),

    /** Explicit arrow mode selector. */
    val arrowMode: String = "HOT_COLD",

    /** True if GNSS is frozen and coordinates are not updating. */
    val ownFrozen: Boolean = false,

    // ── v5 P3: зонный арбитраж стрелки (Regime поверх FSM NavMode) ────────────
    /**
     * Текущий режим зонного арбитража: "BOOTSTRAP" / "ZONE_GUIDE" /
     * "NEAR_ZONE" / "PROXIMITY" (см. [Regime]). Режим ЧИТАЕТ NavMode и
     * счётчики, но НЕ пишет их — FSM остаётся единственным владельцем
     * COLD/GO_TO/GRADIENT/CLOSE/FOUND. UI подписывает режим и выбирает
     * строку advice; смена режима запускает regime-snap (источник
     * применяется немедленно, минуя [NavigatorEngine.SOURCE_SWITCH_STREAK]).
     */
    val regime: String = "BOOTSTRAP",

    /**
     * Чем сейчас УДЕРЖИВАЕТСЯ азимут, когда живого источника нет:
     * "NONE" (живой источник или стрелки нет) / "LAST" (последний
     * валидный азимут в бюджете удержания) / "COURSE" (по курсу) /
     * "PEAK" (по последнему максимуму). UI рисует удержание янтарным/
     * пунктиром, чтобы пользователь видел: стрелка есть, но это не
     * измерение, а память.
     */
    val arrowHold: String = "NONE",

    /**
     * Возраст удержания, мс — от [NavigatorEngine.lastValidArrowMs]
     * (момент последнего СВЕЖЕГО, не-hold азимута). UI показывает
     * «УДЕРЖАНИЕ Ns». Бюджет зависит от режима: 20 с в
     * BOOTSTRAP/NEAR_ZONE/ZONE_GUIDE, 300 с в PROXIMITY.
     */
    val holdAgeMs: Long = 0L,

    /**
     * Собственная позиция СВЕЖА (фикс новее
     * [NavigatorEngine.OWN_FIX_MAX_AGE_MS]). Без неё ZONE_GUIDE
     * принципиально недоступен ([RegimeArbiter.decideRegime] возвращает
     * BOOTSTRAP), а направление на зону не имеет смысла — UI подписывает
     * это бейджем «НЕТ СВОЕЙ ПОЗИЦИИ» вместо молчания.
     *
     * Значение по умолчанию true: до первого own-фикса движок ещё не
     * успел ничего «потерять», и кричать «нет своей позиции» на старте
     * навигации было бы ложной тревогой.
     */
    val ownFresh: Boolean = true,
)