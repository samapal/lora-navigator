package com.example.loranav.core

/**
 * T3.3.3 «Сонификация + wake-lock» — ЧИСТАЯ логика выбора звучания.
 *
 * Полевой контекст из ТЗ: «экран на груди не виден на ходу» — единственный
 * канал обратной связи на дистанции это слух/вибро. Здесь только чистый Kotlin
 * (тестируется на JVM, без Android): маппинг нормированного S в частоту тона
 * и выбор паттерна по состоянию. Android-слой (NavigatorService) только
 * исполняет выданные [SonifierPattern] через ToneGenerator/Vibrator.
 *
 * Вход нормируется по S (дБм, сглаженный уровень — см. NavState.rssiDb)
 * в диапазон −120…−40 дБм (та же шкала, что и quality в движке):
 *  - −40 дБм = RssiCalibration.SATURATION_DBM (верх): SX1262 насыщается —
 *    цель ближе пары десятков метров, «цель рядом»;
 *  - −120 дБм — шумовой пол (предел SX1262): «далеко/нет сигнала».
 */
object Sonifier {

    /** Верх диапазона нормировки, дБм = насыщение приёмника (цель рядом). */
    const val TOP_DBM: Double = RssiCalibration.SATURATION_DBM // −40.0

    /** Низ диапазона нормировки, дБм — шумовой пол приёмника («нет сигнала»). */
    const val BOTTOM_DBM: Double = -120.0

    /**
     * Диапазон частот: 200…2000 Гц. Почему именно так:
     *  - нижняя граница 200 Гц: динамики телефона режут всё ниже ~300 Гц,
     *    а на улице в ветере/шуме низкий тон маскируется — тон ниже слышно плохо;
     *  - верхняя 2000 Гц: слух человека чувствителен к 1–4 кГц (максимум
     *    слышимости на улице), при этом тон не режется телефонными
     *    полосовыми фильтрами и не воспринимается как писк дефекта;
     *  - 1 octave span (200→400→800→1600) даёт восприятие высоты логарифмическим,
     *    а не линейным — приближение с 200 до 400 Гц слышно так же, как с 800 до 1600.
     */
    const val MIN_HZ: Int = 200
    const val MAX_HZ: Int = 2000

    /**
     * Частота тона, монотонно растущая к цели.
     *
     * @param sDb сглаженный уровень сигнала, дБм (NavState.rssiDb).
     *   Для сонификации сглаженное уместно (плавность тона) и безопасно:
     *   ТЗ запрещает smoothedRssi в градиенте/Δ-тесте/кросс-валидации —
     *   сонификация туда не входит.
     * @return частота в [MIN_HZ]..[MAX_HZ] Гц с клампом по границам нормировки.
     */
    fun frequencyHz(sDb: Double): Int {
        val norm = normalize(sDb)
        // Логарифмический маппинг (см. KDoc MIN_HZ): восприятие высоты логарифмическое.
        val hz = MIN_HZ * Math.pow(10.0, norm * Math.log10(MAX_HZ.toDouble() / MIN_HZ.toDouble()))
        return hz.toInt().coerceIn(MIN_HZ, MAX_HZ)
    }

    /**
     * Нормировка S в 0.0…1.0 с клампом: 0.0 при худшем (≤ BOTTOM_DBM),
     * 1.0 при лучшем (≥ TOP_DBM, насыщение = цель рядом).
     */
    fun normalize(sDb: Double): Double =
        ((sDb - BOTTOM_DBM) / (TOP_DBM - BOTTOM_DBM)).coerceIn(0.0, 1.0)

    /**
     * Паттерн звучания: машиночитаемое описание для Android-слоя.
     *
     * @property intervalMs пауза между «подходами» паттерна; Int.MAX_VALUE —
     *   паттерн одноразовый (исполнить и молчать).
     * @property durationMs длительность одного гудка, мс.
     * @property repeats сколько раз повторить серию (0 — молчание, никогда не звучать).
     * @property vibrate дублировать ли серию вибро (телефон на груди: вибро
     *   сквозь одежду слышно хуже, чем чувствуется).
     */
    data class SonifierPattern(
        val intervalMs: Long,
        val durationMs: Long,
        val repeats: Int,
        val vibrate: Boolean,
    ) {
        companion object {
            /**
             * A: «связь потеряна» — серия из 2 гудков на цикл (слышится как
             * двойной) с вибро; одинокое «цель молчит» (1 гудок/10 с) и
             * потеря связи обязаны звучать РАЗНО.
             */
            const val LOST_REPEATS = 2
        }
    }

    /**
     * Выбор паттерна по простым входам — БЕЗ зависимостей от Android и от
     * NavigatorEngine (тестируется на JVM).
     *
     * @param mode режим пеленга (NavMode); null — маяк не выбран → IDLE.
     * @param sDb сглаженный S, дБм; null — уровня нет.
     * @param scanRunning идёт ли Скан 360° (движок: scan.phase == RUNNING).
     * @param binsFilled бины dobora; [binsTotal] — всего бинов прогона.
     *   Добраны — при coverage ≥ bootstrapMinBins (5/8 для 45°/бин).
     *
     * Приоритеты: нет маяка → нет уровня → ближняя зона → добор скана → треккинг.
     * Ближняя зона (S ≥ CLOSE_DBM) важнее добора скана: в ней замеры
     * насыщаются (движок абортирует скан при S ≥ SATURATION−5), добирать
     * бины бессмысленно — звук должен звать осматриваться.
     */
    fun patternFor(
        mode: NavMode?,
        sDb: Double?,
        scanRunning: Boolean,
        binsFilled: Int,
        binsTotal: Int,
        linkLost: Boolean = false,
    ): SonifierPattern = when {
        mode == null -> SonifierPattern(SILENT, SILENT, 0, vibrate = false)

        // A: связь потеряна — паттерн «нет сигнала» ВАЖНЕЕ всех остальных:
        // экран на груди не виден, пользователь обязан услышать «связи нет,
        // вернитесь по треку» — иначе треккинг молчал бы, а sDb == null
        // звучал бы как «линк жив, но цель молчит» (1 гудок/10 с).
        linkLost -> SonifierPattern(
            NO_SIGNAL_INTERVAL_MS,
            NO_SIGNAL_DURATION_MS,
            SonifierPattern.LOST_REPEATS,
            vibrate = true,
        )

        sDb == null -> // «нет сигнала»: редкий одиночный гудок раз в 10 с —
            // «линк жив, но цель молчит», не тревога.
            SonifierPattern(NO_SIGNAL_INTERVAL_MS, NO_SIGNAL_DURATION_MS, 1, vibrate = false)

        sDb >= RssiCalibration.CLOSE_DBM ->
            // «цель рядом» (ближняя зона): частый двукороткий трель раз в 2 с —
            // на ближних дистанциях пользователь идёт шагом, чаще — суета.
            // Добор скана здесь НЕ играется: в ближней зоне замеры насыщаются
            // и бины не копятся.
            SonifierPattern(TARGET_NEAR_INTERVAL_MS, TARGET_NEAR_DURATION_MS, 2, vibrate = true)

        scanRunning && binsFilled < binsTotal ->
            // «доберите сектор» (дальняя зона): пульс раз в 4 с — скан длится
            // ~минуты, чаще будет раздражать при повороте.
            SonifierPattern(TOPUP_INTERVAL_MS, TOPUP_DURATION_MS, 2, vibrate = true)

        else -> // треккинг: непрерывный тон, частота из frequencyHz(sDb);
            // интервал = длительность → слитная гамма без пауз.
            SonifierPattern(TRACK_INTERVAL_MS, TRACK_DURATION_MS, 0, vibrate = false)
    }

    /**
     * Идентификатор состояния для «не перездачивать зря»: строится Android-слоем
     * из режима + кванта S (3 дБ ≈ одна ступень на слух — мельче не различимы).
     * Совпал с прошлым — паттерн не перезапускать, тон плавно «живой».
     */
    fun stateKey(mode: NavMode?, sDb: Double?, scanRunning: Boolean, binsFilled: Int, binsTotal: Int, linkLost: Boolean = false): String {
        val filled = binsFilled >= binsTotal
        val p = patternFor(mode, sDb, scanRunning, binsFilled, binsTotal, linkLost)
        val quantum = sDb?.let { (it / 3.0).toInt() }
        return "${mode ?: "IDLE"}/${p.intervalMs}/${quantum ?: "null"}/${scanRunning && !filled}/lost=$linkLost"
    }

    // ── Тайминги паттернов (мс) ────────────────────────────────────────────────

    /** Заглушка для паттернов без звучания (muted): интервал и длительность = 1. */
    const val SILENT = 1L

    /** «Нет сигнала»: один гудок 150 мс раз в 10 с. */
    const val NO_SIGNAL_INTERVAL_MS = 10_000L
    const val NO_SIGNAL_DURATION_MS = 150L

    /** «Доберите сектор»: две пульсации 200 мс с паузой 250 мс, цикл раз в 4 с. */
    const val TOPUP_INTERVAL_MS = 4_000L
    const val TOPUP_DURATION_MS = 200L

    /** «Цель рядом»: две пульсации 120 мс с паузой 180 мс, цикл раз в 2 с. */
    const val TARGET_NEAR_INTERVAL_MS = 2_000L
    const val TARGET_NEAR_DURATION_MS = 120L

    /** Треккинг: непрерывный тон 900 мс (интервал == длительность — без паузы). */
    const val TRACK_INTERVAL_MS = 900L
    const val TRACK_DURATION_MS = 900L
}