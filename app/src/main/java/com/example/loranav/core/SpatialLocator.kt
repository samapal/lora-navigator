package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Пространственный оценщик координат цели из ЖУРНАЛА ХОДЬБЫ (T8, Фаза 2 → v2 по T3.2).
 *
 * ## Модель (T3.2)
 *
 * Для ГИПОТЕЗЫ цели (x, y) в локальной плоскости ENU и каждой записи журнала
 * строится своя строка наблюдения:
 *
 * ```
 * d_i = max(hypot(e_i − x, n_i − y), 5)          // 5 м — «ближняя зона»:
 *                                                //   внутри неё log10(d) ещё
 *                                                //   монотонна, но градиент
 *                                                //   уже шумной (ср. CLOSE_DBM)
 * x_i = −10·log10(d_i)                           // регрессор
 * φ_i = atan2(x − e_i, y − n_i)                  // азимут с точки i НА гипотезу
 * c_i = cos(θ_i − φ_i)                           // θ_i — курс хвата (уже с
 *                                                //   rx-компенсацией)
 * ```
 *
 * строка дизайна `[1, x_i, c_i]` → взвешенный МНК 3×3 → `[a, n, b]`, где
 * `a` — свёрнутый уровень на 1 м, `n` — ПОКАЗАТЕЛЬ ЗАТУХАНИЯ СРЕДЫ (лес ≈ 3.8
 * против поля ≈ 2.2 — разница в остатке десятки дБ), `b` — теневой член
 * хвата, дБ. Остаток `R = Σ w_i (S_i − pred_i)² / Σ w_i`, дБ².
 *
 * ## Что лечит v2 (ср. v1)
 *
 * 1. **`n` подгоняется из данных.** В v1 показатель задавался снаружи
 *    (`estimate(n = calibration.n)`); ошибочная `n` (лес с n=3.0 при
 *    истинных 3.8) сдвигала цель на 100–200 м и поправить было нечем.
 *    Теперь `n` — свободный параметр того же хвата, с предохранителем по
 *    геометрическому разнообразию дистанций (см. [MIN_DYN_RANGE]).
 * 2. **Теневой член хвата.** Тело/рука заслоняют штырь пеленгатора: уровень
 *    падает на 8–12 дБ в зависимости от курса. v1 этой модуляции не видела
 *    и трактовала её как расстояние — систематический сдвиг цели. v2
 *    включает `b` ВСЕГДА (хват один, гейта по хвату нет — ТЗ).
 * 3. **Эллипс вместо точки.** Один минимум остатка на карте врёт: вдоль
 *    перпендикуляра к базе остаток плоский, ответ обязан быть эллипсом.
 *    v2 строит облако гипотез и берёт полуоси по ковариации.
 * 4. **Двухпроходная сетка.** 1600 клеток × полный пересчёт v1 (шаг 20 м /
 *    радиус 400 м) заменяются на грубые 50 м → top-3 → уточнение 10 м
 *    вокруг каждой: быстрее и точнее.
 *
 * ## Что НЕ вводится (запрещено ТЗ)
 *
 * * **Гейт по хвату.** Хват один (пеленгатор держат горизонтально, верхним
 *   торцом вперёд, антенна вертикально) → `b` включён всегда, отдельного
 *   «калиброванного» хвата для оценок нет.
 * * **Свободный угол δ.** Дизайн `[1, x, c]` линеен по параметрам при
 *   фиксированной гипотезе; δ сделал бы МНК неустойчивым без итераций, а
 *   информации не добавляет — она уже в `φ_i` через `θ_i`.
 *
 * Чистая математика — тестируется без Android.
 */
object SpatialLocator {

    /**
     * Оценка цели.
     *
     * Поля `lat/lon/sigmaM/usedPoints/baseSpreadM` — контракт v1/T8: НЕ
     * переименованы и не удалены, их читает [NavigatorEngine] (лог-строка
     * `spatial-fix`, слепой арбитраж, гейт `sigmaM ≤ 150`). Всё новое в T3.2
     * добавлено полями со значениями по умолчанию.
     *
     * @property sigmaM неопределённость, м = большая полуось эллипса облака;
     *   при [informative] = false оценка неинформативна (σ = [UNINFORMATIVE_SIGMA_M])
     *   и стрелку по ней вести нельзя.
     * @property usedPoints число записей, вошедших в МНК.
     * @property baseSpreadM разнос базы точек журнала, м.
     * @property n T3.2: оценка показателя затухания среды.
     * @property shadowDb T3.2: теневой член хвата `b` (дБ, ≥ 0).
     * @property majorAxisM T3.2: большая полуось эллипса облака, м.
     * @property minorAxisM T3.2: малая полуось эллипса облака, м.
     * @property majorAxisBearingDeg T3.2: азимут БОЛЬШОЙ оси, градусы (0 = север).
     * @property cloudSize T3.2: число гипотез в облаке (см. [R_THRESH_K]).
     * @property bimodal T3.2: зеркальная неоднозначность.
     * @property adviceM T3.2: длина шага совета вдоль большой оси, м (0 — совета нет).
     * @property adviceBearingDeg T3.2: азимут совета, градусы.
     * @property adviceText T3.2: формулировка совета для UI (null — совета нет).
     * @property informative T3.2: эллипс сузился, оценке можно верить.
     */
    data class Fix(
        val lat: Double,
        val lon: Double,
        /** Оценка неопределённости (большая полуось), метры. */
        val sigmaM: Double,
        /** Число точек, вошедших в МНК. */
        val usedPoints: Int,
        /** Пространственный разнос базы точек, метры. */
        val baseSpreadM: Double,
        /** T3.2: оценка показателя затухания среды. */
        val n: Double = DEFAULT_N,
        /** T3.2: теневой член хвата `b`, дБ. */
        val shadowDb: Double = 0.0,
        /** T3.2: большая полуось эллипса облака, м. */
        val majorAxisM: Double = sigmaM,
        /** T3.2: малая полуось эллипса облака, м. */
        val minorAxisM: Double = sigmaM,
        /** T3.2: азимут большой оси эллипса, градусы. */
        val majorAxisBearingDeg: Double = Double.NaN,
        /** T3.2: число гипотез в облаке. */
        val cloudSize: Int = 0,
        /** T3.2: зеркальная неоднозначность (см. [bimodalThresholdRatio]). */
        val bimodal: Boolean = false,
        /** T3.2: длина шага совета, м. */
        val adviceM: Double = 0.0,
        /** T3.2: азимут совета, градусы. */
        val adviceBearingDeg: Double = Double.NaN,
        /** T3.2: формулировка совета; null — совета нет. */
        val adviceText: String? = null,
        /** T3.2: оценка информативна (большая полуось < радиуса поиска). */
        val informative: Boolean = true,
        /**
         * PHYS-фикс: физическая неопределённость дистанции σ_физ = d·ln10·σ_r/(10·n), м.
         * NaN — оценка дистанции по RSSI (`rssiEstM`) не передана; σ-пол выключен.
         */
        val sigmaPhysM: Double = Double.NaN,
        /**
         * Commit 3: СОБСТВЕННАЯ дистанция фита `d_best` = расстояние от
         * centroid журнала до лучшей гипотезы, м.
         *
         * Это вход параллаксного гейта локализации (`baseSpread <
         * PARALLAX_MIN_RATIO · d_best`) и множитель σ_физ. Принципиальное
         * отличие от `estM`/`rssiEstM`: `d_best` выведен ИЗ ДАННЫХ журнала
         * (МНК) и НЕ зависит от `calibration.n` — некалиброванный наклон
         * (n=3 против реальных 4.2) завышал `estM` в разы и блокировал честную
         * ближнюю оценку (self-blocking). NaN — до вычисления облака.
         */
        val dBestM: Double = Double.NaN,
    )

    /** Минимум точек журнала для оценки. */
    /**
     * Honest suffix for stale-fix diagnostics: explains why spatial points
     * are not accumulating when the beacon is selected but accuracy is poor.
     */
    fun staleFixSuffix(selected: Boolean, accM: Float?, points: Int): String {
        if (!selected) return " (маяк не выбран)"
        if (points == 0 && accM != null && accM > 35) {
            return " (точки не копятся: acc=${"%.0f".format(accM)} м)"
        }
        return ""
    }

    /** Independent GPS watchdog: restart only after a stale fix and cooldown. */
    fun shouldReregisterGps(
        gpsStarted: Boolean,
        lastFixMs: Long,
        nowMs: Long,
        lastReregMs: Long,
    ): Boolean = gpsStarted && lastFixMs > 0 &&
        nowMs - lastFixMs > 90_000L && nowMs - lastReregMs > 60_000L

    /** Минимум точок журнала для оценки. */
    const val MIN_POINTS = 20

    /** Минимальный разнос базы, м: меньше — оценка вырождена. */
    const val MIN_BASE_M = 50.0

    /** Показатель затухания по умолчанию (лес/застройка), как в RssiCalibration. */
    const val DEFAULT_N = 3.0

    /** Минимальная дистанция, м: ближе градиент уровня уже шумной. */
    const val MIN_D_M = 5.0

    // ── T3.2: сетка ─────────────────────────────────────────────────────────

    /**
     * Грубый шаг сетки, м. 50 м ≈ 1/5 типичной базы обхода парка (150–300 м):
     * мельче смысла нет (на такой базе остаток плоский), крупнее — можно
     * проскочить истинный минимум между клетками.
     */
    const val COARSE_STEP_M = 50.0

    /** Уточняющий шаг, м: 10 м — разрешение, при котором совет «N м» осмыслен. */
    const val FINE_STEP_M = 10.0

    /** Радиус уточнения вокруг каждой из top-3 грубых гипотез, м. */
    const val FINE_RADIUS_M = 60.0

    // ── T3.2: Предохранители параметров ─────────────────────────────────────

    /**
     * Порог геометрического разнообразия дистанций: `max(d)/min(d) ≥ 1.5`
     * — только тогда регрессор `x_i = −10·log10(d_i)` имеет размах ≥ 1.76 дБ
     * и `n` вообще идентифицируем. Меньше — `n` держим на [DEFAULT_N]
     * (двухпараметрический хват `[1, x]`).
     */
    const val MIN_DYN_RANGE = 1.5

    /** Диапазон физически осмысленного `n` (открытое поле 2.0 … плотная застройка). */
    const val N_MIN = 1.5
    const val N_MAX = 6.0

    /**
     * Ridge-жёсткость к `n = [DEFAULT_N]`: СЛАБАЯ (λ ≈ 1 при N=30 даёт вклад
     * в диагональ ~1 против ~10³ у данных) — то есть по ТЗ «ridge к n = 3.0»
     * это НЕ гейт: когда геометрия позволяет, данные перебивают априор
     * полностью, когда нет — априор удерживает `n` от разлёта.
     *
     * Калибровка: `λ = N_RIDGE_PER_POINT · N`. При N=30 и Σx² ≈ 3·10³
     * смещение оценки `Δn ≈ λ·n₀/(N·Σx²) ≈ 0.008` — на фоне шума 0.5 дБ
     * это ничтожно; при вырожденной геометрии Σx² мало и λ уже доминирует.
     */
    const val N_RIDGE_PER_POINT = 0.03

    /**
     * Теневой член `b`, дБ: `[0, 6]`. 6 дБ — реалистичный максимум тени тела
     * (рука/голова заслоняют штырь); раньше стояло 15 дБ, но на практике
     * b > 6 дБ почти всегда артефакт мультипата, а не физическая тень.
     */
    const val B_MAX_DB = 6.0

    /**
     * Ridge-жёсткость к `b = 0`, на ОДИН сэмпл (`λ_b = B_RIDGE_PER_POINT · N`).
     *
     * Физика: при узком разнообразии курса `cos(θ_i−φ_i)` почти постоянна
     * вдоль базы и коллинеарна интерцепту — безridge такой член проглотил бы
     * разброс шума и увёл цель. Ridge не «запрещает» `b`, а честно уводит
     * его к 0, когда данных под него нет (ТЗ: «идентифицируем только при
     * разнообразии курса ≥ 60°, иначе ridge доводит b→0 честно»). При
     * 0.3 дБ на сэмпл и N=30 вклад в диагональ ~9 против ~10³ у данных —
     * т.е. когда тень ЕСТЬ, `b` восстанавливается практически без смещения.
     */
    const val B_RIDGE_PER_POINT = 0.3

    /**
     * Во сколько раз ridge к `b` жёстче, когда курсового разнообразия нет
     * (< [MIN_HEADING_SPREAD_DEG]). 10⁴ — усилено с 10³ для надёжного
     * увода b→0 при монолитном хвате: 10³ оставляло остаточный b ≈ 0.5–1 дБ
     * на шумных журналах; 10⁴ гарантирует b < 0.1 дБ при spread < 60°.
     */
    const val B_RIDGE_NODIVERSITY_K = 1.0e4

    /** Разнос курса, °, ниже которого `b` считаем неидентифицируемым. */
    const val MIN_HEADING_SPREAD_DEG = 60.0

    // ── T3.2: облако гипотез ────────────────────────────────────────────────

    /**
     * Порог облака: `R ≤ max(R_min · [R_THRESH_K], R_min + Δ²)`.
     *
     * 1.15 по остатку ≈ 1.5 дБ по уровню — «статистически неотличимо от
     * лучшего». Жёстче (1.0) облако схлопывается в 1–2 точки и ковариация
     * вырождена; мягче (1.5) — в облако попадают заведомо плохие гипотезы.
     *
     * ## Абсолютная добавка Δ² и почему она ОБЯЗАТЕЛЬНА
     *
     * Чистый множитель ломается на тихой синтетике и на РАЗНОСТИДАННОЙ
     * геометрии. Если `R_min` ≈ 0.05 дБ², порог `1.15·R_min` = 0.06 дБ² —
     * а в плоском направлении остаток почти НЕ растёт (там нет информации о
     * цели в принципе), и облако проглатывает ВСЮ уточняющую сетку:
     * ковариация вырождается в габарит сетки, ratio полуосей падает до ~1.4
     * вместо реальных десятков, и guard [UNINFORMATIVE_RATIO] срабатывает
     * там, где оценка как раз хорошая.
     *
     * Физически: «отличимость» гипотез ограничена ШУМОМ ЗАМЕРОВ, а не
     * нулём. Δ = [CLOUD_DELTA_DB] дБ — нижняя граница различимости при
     * σ_r ≈ 6 дБ (два уровня, отличающиеся меньше 2 дБ, неразличимы на
     * мультипатном журнале). При заданном [sigmaR] порог масштабируется
     * как `1 − exp(−Δ²/(2σ_r²))` — на шумном журнале облако шире.
     */
    const val R_THRESH_K = 1.15

    /** Нижняя граница различимости гипотез по остатку, дБ (см. [R_THRESH_K]). */
    const val CLOUD_DELTA_DB = 2.0

    /** Минимум гипотез в облаке: меньше — эллипс не построить, берём top-N. */
    const val MIN_CLOUD = 15

    /** Максимум гипотез в облаке (журнал вмещает [SpatialLog.MAX_POINTS]=500). */
    const val MAX_CLOUD = 300

    /**
     * Guard: большая полуось ≥ этой доли радиуса поиска — остаток плоский
     * во все стороны (короткая база, все точки «видят» цель под одним
     * углом). Оценка неинформативна: σ = [UNINFORMATIVE_SIGMA_M], стрелку
     * по ней не ведём.
     */
    const val UNINFORMATIVE_RATIO = 0.75

    /** σ «оценки нет», м — для неинформативного [Fix] (как «нет данных» в лучах). */
    const val UNINFORMATIVE_SIGMA_M = 300.0

    /**
     * Множитель ковариации → метры. Подбор: 1σ-эллипс на базе 150–250 м
     * должен дать ДЕСЯТКИ метров (20–60 м), а не сотни — журнал ходьбы
     * содержит мультипат, который в ковариацию отдельно не моделируется.
     *
     * 2.0 (а не 3.0) — калибровка по guard'у [UNINFORMATIVE_RATIO]: при 3.0
     * полуось на короткой базе раздувалась свыше радиуса поиска, и guard
     * срабатывал там, где оценка как раз была хорошей.
     */
    const val COVARIANCE_SCALE = 2.0

    /**
     * Порог зеркальной неоднозначности: разнос центроидов 2-means'а
     * > `bimodalThresholdRatio`·minor И обе массы ≥ [bimodalMinMass].
     * Физика: цель в проходе между деревьями даёт ДВЕ зеркальные области
     * с одинаково тихим остатком; схлопывание их в одну точку привело бы
     * пользователя в пустое место между ними.
     */
    const val bimodalThresholdRatio = 2.0

    /** Минимальная доля массы кластера, чтобы кластер считался «настоящим». */
    const val bimodalMinMass = 0.25

    // ── PHYS-фикс: физический гейт информативности (ложная уверенность на длинной дистанции) ──

    /**
     * PHYS-фикс: минимальная дистанция, на которой σ-пол и параллаксный гейт
     * включаются. Ниже — неопределённость log-distance модели мала и локализация
     * возможна (σ-пол не мешает честной оценке на близких дистанциях).
     * 100 м: на d=150 м σ_физ ≈ 65 м — физически достижимая точность, а не
     * фантомные «±24 м» (полевой провал). Ниже 100 м гейт выключен (цель рядом,
     * CLOSE-зона, spatial там и так не главный источник).
     */
    const val PHYS_MIN_D_M = 100.0

    /**
     * PHYS-фикс: порог параллаксной локализации — база журнала ≥ этой доли
     * дистанции до цели. Меньше — параллаксный сдвиг углового положения цели
     * между точками журнала мал, и изменение RSSI по базе может не дойти до
     * порога различимости [CLOUD_DELTA_DB]: данные физически не локализуют
     * цель, и узкий эллипс внутри коробки — артефакт, а не оценка.
     */
    const val PARALLAX_MIN_RATIO = 0.15

    /** ln(10) — множитель σ-пола PHYS-фикса. */
    private val LN10 = ln(10.0)

    // ── T3.2: совет маршрута ────────────────────────────────────────────────

    /**
     * Дистанция совета = `clamp(0.5·major, [ADVICE_MIN_M], [ADVICE_MAX_M])`.
     * 30 м — минимум, на который пользователь реально сместится между двумя
     * пакетами маяка (~12 с ходьбы); 100 м — максимум, за которым совет
     * перестаёт проверяться уровнем на следующем пакете.
     */
    const val ADVICE_MIN_M = 30.0
    const val ADVICE_MAX_M = 100.0

    /**
     * Оценить координаты цели по журналу. null — гейт не пройден
     * (< [MIN_POINTS] точек или база < [MIN_BASE_M] м).
     *
     * @param entries    записи журнала (t/lat/lon/heading/S/качество)
     * @param n          показатель затухания: СТАРТ для итерации, если
     *   [estimateN] = true (T3.2: `n` — свободный параметр хвата), и
     *   фиксация `n`, если [estimateN] = false.
     * @param searchRadiusM радиус грубого поиска вокруг centroid точек, м.
     * @param sigmaR     эталонный разброс σ_r (дБ) для весов `(σ_r/σ_i)²`
     *   (T2.2); ≤ 0 — взвешивание выключено (все веса 1).
     * @param estimateN  T3.2: подгонять ли `n` из данных.
     * @param gridStepM  LEGACY-параметр v1 (шаг сетки). Оставлен только для
     *   совместимости старых вызовов/тестов; v2 использует [COARSE_STEP_M].
     * @param rssiEstM PHYS-фикс: оценка дистанции до цели по RSSI (м), от
     *   движка. null — физический гейт выключен (legacy-путь тестов).
     */
    @JvmOverloads
    fun estimate(
        entries: List<SpatialLog.Entry>,
        n: Double = DEFAULT_N,
        searchRadiusM: Double = 400.0,
        sigmaR: Double = 0.0,
        estimateN: Boolean = true,
        @Suppress("UNUSED_PARAMETER") gridStepM: Double = 20.0,
        rssiEstM: Double? = null,
    ): Fix? {
        if (entries.size < MIN_POINTS) return null

        // База и система ENU: origin = centroid записей журнала. Все
        // гипотезы живут в тех же метрах ENU — геодезию в lat/lon
        // переводим ОДИН раз в конце (и только для публикации Fix).
        val cLat = entries.map { it.lat }.average()
        val cLon = entries.map { it.lon }.average()
        val enu = entries.map { Geo.toENU(cLat, cLon, it.lat, it.lon) }
        var baseSpread = 0.0
        for (i in enu.indices) {
            for (j in i + 1 until enu.size) {
                val d = Geo.hypot(enu[i].first - enu[j].first, enu[i].second - enu[j].second)
                if (d > baseSpread) baseSpread = d
            }
        }
        if (baseSpread < MIN_BASE_M) return null

        /* Field test Dec 25 (Novocherkassk) fix: строгий гейт 2D-геометрии трассы.
           На одномерном прямолинейном трассе (даже > 100 м) log-distance модель
           не может отличить "маяк впереди" от "маяка позади" из-за зеркальной
           симметрии. Предыдущий `OR baseSpreadM >= 100.0` bypass допускал L-образные
           трассы с большим baseSpread, но недостаточным 2D-покрытием.
           */
        val eRange = enu.maxOf { it.first } - enu.minOf { it.first }
        val nRange = enu.maxOf { it.second } - enu.minOf { it.second }
        val trackLinearRatio = minOf(eRange, nRange) / maxOf(eRange, nRange, 1.0)
        if (trackLinearRatio < 0.2) return null

        val usable = ArrayList<Pair<SpatialLog.Entry, Pair<Double, Double>>>()
        for (i in entries.indices) {
            val e = entries[i]
            if (e.headingDeg != null || e.sDb > -130.0) usable += e to enu[i]
        }
        if (usable.size < MIN_POINTS) return null

        /* Field test Dec 25 (Novocherkassk) fix: требование динамического диапазона сигнала.
           На монотонном участке (оператор идёт ОТ маяка, RSSI падает от -95 до -118)
           SpatialLocator подгонял ложный минимум внутри изгиба трассы до того, как
           увидел rising signal. Без хотя бы 12 дБ пространственного контраста (≈2σ_r)
           локализация по distance-attenuation статистически недоопределена.
           */
        val sValues = usable.map { it.first.sDb }
        val sMax = sValues.maxOrNull() ?: Double.NEGATIVE_INFINITY
        val sMin = sValues.minOrNull() ?: Double.POSITIVE_INFINITY
        val dynamicRangeDb = sMax - sMin
        if (dynamicRangeDb < 12.0) return null

        // Курсовое разнообразие — ГЛОБАЛЬНО: от него зависит жёсткость
        // ridge к `b` и потому не может считаться по одной гипотезе.
        val headingSpread = headingSpreadDeg(usable.map { it.first.headingDeg })

        // ── Проход 1: грубая сетка [COARSE_STEP_M] / радиус [searchRadiusM] → top-3 ──
        val coarse = ArrayList<Hypothesis>()
        val steps = (searchRadiusM / COARSE_STEP_M).toInt().coerceAtLeast(1)
        for (iy in -steps..steps) {
            // Целые клетки сетки, а не while с дробным шагом: накопление
            // ошибки float в while с дробным шагом и был StackOverflow в v1.
            for (ix in -steps..steps) {
                evaluate(ix * COARSE_STEP_M, iy * COARSE_STEP_M, usable, headingSpread, n, n, sigmaR, estimateN)
                    ?.let { coarse += it }
            }
        }
        if (coarse.isEmpty()) return null
        val top3 = coarse.sortedBy { it.r }.take(3)

        // ── Проход 2: уточнение [FINE_STEP_M] / радиус [FINE_RADIUS_M] вокруг каждой top-3 ──
        // Эллипс строим по УТОЧНЁННОЙ сетке (ТЗ): ковариация грубых точек
        // была бы квантована шагом 50 м и «распухла» бы артефактно.
        val fine = ArrayList<Hypothesis>()
        val k = (FINE_RADIUS_M / FINE_STEP_M).toInt()
        for (h in top3) {
            for (iy in -k..k) {
                for (ix in -k..k) {
                    evaluate(h.e + ix * FINE_STEP_M, h.n + iy * FINE_STEP_M, usable, headingSpread, n, n, sigmaR, estimateN)
                        ?.let { fine += it }
                }
            }
        }
        if (fine.isEmpty()) return null

        // ── Облако (T3.2): R ≤ R_min·R_THRESH_K, затем top-MIN_CLOUD..MAX_CLOUD ──
        val rMin = fine.minOf { it.r }
        if (rMin <= 0.0 || rMin.isNaN()) return null
        // Δ² — «нечувствительность» к шуму: при σ_r ≤ 0 (взвешивание
        // выключено) берём эталонные 6 дБ, как в SpatialLog.QUALITY_SIGMA_R.
        val sigmaEff = if (sigmaR > 0.0) sigmaR else SpatialLog.QUALITY_SIGMA_R
        val deltaDb2 = CLOUD_DELTA_DB * CLOUD_DELTA_DB
        val thresh = max(rMin * R_THRESH_K, rMin + deltaDb2 * (1.0 - exp(-deltaDb2 / (2.0 * sigmaEff * sigmaEff))))
        var cloud = fine.filter { it.r <= thresh }
        if (cloud.size < MIN_CLOUD) cloud = fine.sortedBy { it.r }.take(MIN_CLOUD)
        if (cloud.size > MAX_CLOUD) cloud = cloud.sortedBy { it.r }.take(MAX_CLOUD)

        // Центр оценки — гипотеза с минимальным остатком; эллипс — по облаку.
        val best = cloud.minBy { it.r }
        val lat = cLat + best.n / 110540.0
        val lon = cLon + best.e / (111320.0 * cos(Math.toRadians(cLat)))

        // ── Ковариация облака → собственные векторы → полуоси + азимут оси ──
        val ellipse = ellipseOf(cloud)

        // ── PHYS-фикс: физический гейт информативности ──
        //
        // Ложная уверенность на длинной дистанции (полевой провал: маяк в
        // 1466 м, зона «±24 м» у ног): эллипс ковариации меряет только форму
        // остатка ВНУТРИ коробки поиска. Если цель дальше, чем база журнала
        // позволяет разрешить, параллаксный сдвиг углового положения цели
        // между точками журнала мал, и изменение RSSI по базе не доходит до
        // порога различимости [CLOUD_DELTA_DB] — узкий минимум внутри коробки
        // (n и теневой член `b` «всасывают» тренд) — артефакт, а не оценка.
        //
        // Физика: σ_физ = d·ln10·σ_r/(10·n) — стандартная неопределённость
        // дистанции log-distance модели. Если σ_физ ≥ радиус поиска — данные
        // не могут локализовать цель точнее, чем на половину коробки: такой
        // Fix стрелку и регион не ведёт.
        /* ── Commit 3: гейты информативности от СОБСТВЕННЫХ параметров фита ──
           (не от rssiEstM/estM)

           Дефект, который чинится: прежний параллаксный гейт был
             baseSpread < PARALLAX_MIN_RATIO · rssiEstM
           где `rssiEstM` из движка = `calibration.distanceFrom(smoothedRssi)` —
           ТОТ ЖЕ некалиброванный `estM` (тот же `calibration.n`, default 3.0).
           Различие имён, а не физики. При реальном n ≈ 4.2 против 3.0
           `distanceFrom` завышает дистанцию (при Δrssi = 20 дБ — в ~6.8×),
           порог растёт вместе с ней и ОБЛОМИВАЕТ честную ближнюю оценку
           (self-blocking): «цель 350 м, база 60 м» отклонялась, хотя данные
           её локализуют. Усугублялось рассогласованием: гейт считался по
           внешнему `n`, а σ_физ — по fit-нутому `best.fit.n`.

           Решение: и σ_физ, и гейт считаются от `d_best` — собственной
           дистанции фита (расстояние centroid → лучшая гипотеза). `d_best`
           выведен из данных МНК и НЕ зависит от `calibration.n`.

           Проверка на обоих арбитрах (замер):
             1500 м / база 150 м → d_best ≈ 1500, 0.15·1500 = 225 > 150
                                  → parallaxFails → informative=false ✔
             350 м / база 60 м   → d_best ≈ 350, 0.15·350 = 52.5 < 60
                                  → проходит → informative=true, σ ≥ σ_физ ✔

           `rssiEstM` остаётся в подписи (legacy-вызовы/тесты), но в гейтах
           НЕ участвует — только в `searchRadiusM`, который считает движок. */
        val dBest = Geo.hypot(best.e, best.n)
        var sigmaPhys = Double.NaN
        var informative = ellipse.major < searchRadiusM * UNINFORMATIVE_RATIO
        if (dBest > PHYS_MIN_D_M) {
            // sigmaEff: при некалиброванном sigmaR = 0 весовой эталон не задан —
            // берём QUALITY_SIGMA_R (6.0). Иначе σ_физ обнулился бы и
            // условие σ ≥ σ_физ стало быvacuous (всегда истинно).
            val sigmaEffPhys = if (sigmaR > 0.0) sigmaR else SpatialLog.QUALITY_SIGMA_R
            val nFit = best.fit.n.coerceIn(N_MIN, N_MAX)
            sigmaPhys = dBest * LN10 * sigmaEffPhys / (10.0 * nFit)
            // Параллаксный гейт — от d_best, НЕ от rssiEstM (см. выше).
            val parallaxFails = baseSpread < PARALLAX_MIN_RATIO * dBest
            // Физический гейт: σ_физ ≥ доля радиуса поиска — цель не
            // локализуема данными в принципе (cap производительности).
            val physFails = sigmaPhys >= searchRadiusM * UNINFORMATIVE_RATIO
            if (parallaxFails || physFails) informative = false
        }

        /* Physical consistency check (fix-search §5.3): у победившего
           кандидата сравниваем среднюю дистанцию до top-20% САМЫХ СИЛЬНЫХ
           замеров (d_strong) и до bottom-20% САМЫХ СЛАБЫХ (d_weak).
           Физика log-distance модели: сильный сигнал — от БЛИЖАЙШИХ точек.
           d_strong ≥ d_weak — сигнал инвертирован (кандидат «притянут»
           мультипатом/шумом) → оценка неинформативна. */
        if (informative && usable.size >= 10) {
            val sorted = usable.sortedByDescending { it.first.sDb }
            val top20 = max(1, usable.size / 5)
            val strongSlice = sorted.take(top20)
            val weakSlice = sorted.takeLast(top20)
            var dStrongSum = 0.0
            var dWeakSum = 0.0
            for ((_, pos) in strongSlice) {
                dStrongSum += max(Geo.hypot(pos.first - best.e, pos.second - best.n), MIN_D_M)
            }
            for ((_, pos) in weakSlice) {
                dWeakSum += max(Geo.hypot(pos.first - best.e, pos.second - best.n), MIN_D_M)
            }
            val dStrong = dStrongSum / strongSlice.size
            val dWeak = dWeakSum / weakSlice.size
            if (dStrong >= dWeak) {
                informative = false
            }
        }

        val sigma = if (informative) {
            ellipse.major.coerceAtLeast(MIN_D_M).let { cov ->
                // PHYS-фикс: σ-пол — оценка не может быть точнее физической
                // неопределённости дистанции.
                if (!sigmaPhys.isNaN()) max(cov, sigmaPhys) else cov
            }
        } else {
            UNINFORMATIVE_SIGMA_M
        }

        val bimod = isBimodal(cloud, ellipse.minor)
        val advice = adviceFor(ellipse, best.e, best.n, informative)

        return Fix(
            lat = lat,
            lon = lon,
            sigmaM = sigma,
            usedPoints = usable.size,
            baseSpreadM = baseSpread,
            n = best.fit.n,
            shadowDb = best.fit.b,
            majorAxisM = ellipse.major,
            minorAxisM = ellipse.minor,
            majorAxisBearingDeg = ellipse.bearingDeg,
            cloudSize = cloud.size,
            bimodal = bimod,
            adviceM = advice.distM,
            adviceBearingDeg = advice.bearingDeg,
            adviceText = advice.text,
            informative = informative,
            sigmaPhysM = sigmaPhys,
            dBestM = dBest,
        )
    }

    /** Гипотеза цели в метрах ENU с её остатком и результатом МНК. */
    internal data class Hypothesis(val e: Double, val n: Double, val r: Double, val fit: Fit3)

    /** Результат МНК 3×3 по одной гипотезе: `[a, n, b]`. */
    internal data class Fit3(val a: Double, val n: Double, val b: Double)

    /** Эллипс облака гипотез: полуоси + азимут большой оси. */
    internal data class Ellipse(val major: Double, val minor: Double, val bearingDeg: Double)

    /** Машиночитаемый совет + формулировка. */
    internal data class Advice(val distM: Double, val bearingDeg: Double, val text: String?)

    /**
     * МНК по ОДНОЙ гипотезе (x, y) в метрах ENU + её остаток.
     * null — система вырождена (pivot ≈ 0).
     */
    private fun evaluate(
        x: Double,
        y: Double,
        usable: List<Pair<SpatialLog.Entry, Pair<Double, Double>>>,
        /** Глобальный разнос курсов θ_i по журналу, ° (гейт ridge к `b`). */
        headingSpread: Double,
        /** Значение `n` ОТ ВЫЗЫВАЮЩЕГО — априор и фиксация при estimateN=false. */
        nCaller: Double,
        /** Стартовое `n` для итерации (при estimateN=true). */
        n0: Double,
        sigmaR: Double,
        estimateN: Boolean,
    ): Hypothesis? {
        val m = usable.size
        val ds = DoubleArray(m)
        val cs = DoubleArray(m)
        var dMin = Double.MAX_VALUE
        var dMax = 0.0
        for (i in 0 until m) {
            val (e, pos) = usable[i]
            val d = max(Geo.hypot(pos.first - x, pos.second - y), MIN_D_M)
            ds[i] = d
            if (d < dMin) dMin = d
            if (d > dMax) dMax = d
            val hd = e.headingDeg
            // φ_i — азимут с точки i НА гипотезу (0 = север): atan2(Δвосток, Δсевер).
            val phi = Math.toDegrees(atan2(x - pos.first, y - pos.second))
            cs[i] = if (hd == null) 0.0 else cos(Math.toRadians(hd - phi))
        }
        if (dMin <= 0.0) return null

        val k = 3
        val A = Array(k) { DoubleArray(k) }
        val rhs = DoubleArray(k)
        var sw = 0.0
        for (i in 0 until m) {
            val e = usable[i].first
            val w = weightOf(e, sigmaR)
            sw += w
            val xi = -10.0 * kotlin.math.log10(ds[i])
            val row0 = 1.0
            val row1 = xi
            val row2 = cs[i]
            rhs[0] += w * row0 * e.sDb
            rhs[1] += w * row1 * e.sDb
            rhs[2] += w * row2 * e.sDb
            A[0][0] += w * row0 * row0
            A[0][1] += w * row0 * row1; A[1][0] = A[0][1]
            A[0][2] += w * row0 * row2; A[2][0] = A[0][2]
            A[1][1] += w * row1 * row1
            A[1][2] += w * row1 * row2; A[2][1] = A[1][2]
            A[2][2] += w * row2 * row2
        }
        if (sw <= 0.0) return null

        /* Предохранитель `n` (ТЗ): свободен только при max_d/min_d ≥ 1.5.
           Меньше — `n` вообще НЕ оценивается (фиксация на DEFAULT_N с
           жёсткостью 1e12): без размаха по log10(d) коэффициент при нём не
           отделить от интерцепта. При достаточной геометрии ridge остаётся
           СЛАБЫМ (ТЗ: «ridge к n = 3.0», а не гейт) — данные решают. */
        val nFree = estimateN && dMax / dMin >= MIN_DYN_RANGE
        // Априор: при estimateN=false — ЗНАЧЕНИЕ от вызывающего (старый путь
        // v1, когда показатель приходил из калибровки), иначе — n0 для итерации.
        val pN = if (nFree) n0.coerceIn(N_MIN, N_MAX) else nCaller.coerceIn(N_MIN, N_MAX)
        val lambdaN = if (nFree) N_RIDGE_PER_POINT * m else 1.0e12
        addRidge(A, rhs, 1, lambdaN, pN)
        // Теневой член b — ВСЕГДА в дизайне (хват один, гейта по хвату нет).
        // Жёсткость ridge: b свободен только при ГЛОБАЛЬНОМ разнообразии
        // курсов θ_i ≥ 60° (headingSpread от estimate()); при монолитном
        // хвате cos(θ−φ) почти постоянна вдоль базы, коллинеарна интерцепту,
        // и сильный ridge (×B_RIDGE_NODIVERSITY_K) честно уводит b→0.
        val lambdaB = if (headingSpread >= MIN_HEADING_SPREAD_DEG) {
            B_RIDGE_PER_POINT * m
        } else {
            B_RIDGE_PER_POINT * m * B_RIDGE_NODIVERSITY_K
        }
        addRidge(A, rhs, 2, lambdaB, 0.0)

        val sol = solveGeneral(A, rhs) ?: return null
        val fit = Fit3(sol[0], sol[1].coerceIn(N_MIN, N_MAX), sol[2].coerceIn(0.0, B_MAX_DB))

        // Остаток R = Σ w (S − pred)² / Σ w (взвешенный, дБ²).
        var acc = 0.0
        for (i in 0 until m) {
            val e = usable[i].first
            val pred = fit.a + fit.n * (-10.0 * kotlin.math.log10(ds[i])) + fit.b * cs[i]
            val r = e.sDb - pred
            acc += weightOf(e, sigmaR) * r * r
        }
        return Hypothesis(x, y, acc / sw, fit)
    }

    /**
     * Ridge-строка по параметру [p] с жёсткостью [lambda] и априором [p0]:
     * добавка `λ(p−p₀)²` к невязке эквивалентна `A[p][p] += λ`,
     * `rhs[p] += λ·p₀` (типовые нормальные уравнения байесовского МНК).
     */
    private fun addRidge(A: Array<DoubleArray>, rhs: DoubleArray, p: Int, lambda: Double, p0: Double) {
        if (lambda <= 0.0) return
        A[p][p] += lambda
        rhs[p] += lambda * p0
    }

    /**
     * Нормированный вес `(σ_r/σ_i)²` — конвенция T2.2, единая со
     * [Scan360.binWeight] и `GradientTracker.Sample.weightNorm`.
     * Считается через [SpatialLog.Entry.sigmaEstimate] — единый источник
     * правды по σ_i, чтобы веса не разъехались между фитами.
     * σ_r ≤ 0 (взвешивание выключено) → 1.0; идеальный сэмпл → ровно 1.0.
     */
    private fun weightOf(e: SpatialLog.Entry, sigmaR: Double): Double {
        if (sigmaR <= 0.0) return 1.0
        val sigmaI = e.sigmaEstimate(sigmaR)
        if (sigmaI <= 0.0) return 1.0
        val ratio = sigmaR / sigmaI
        return ratio * ratio
    }

    /**
     * Разнос курса списка, градусы: максимум попарной угловой дистанции
     * (та же формула, что `GradientTracker.headingSpreadDeg`, T2.4;
     * там гейт 45° для плоского тренда, здесь 60° — для `b` единого хвата).
     */
    private fun headingSpreadDeg(headings: List<Double?>): Double {
        val list = headings.filterNotNull()
        if (list.size < 2) return 0.0
        var m = 0.0
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                var d = abs(list[i] - list[j]) % 360.0
                if (d > 180.0) d = 360.0 - d
                if (d > m) m = d
            }
        }
        return m
    }

    /**
     * Ковариация облака → собственные числа симметричной 2×2 (АНАЛИТИЧЕСКИ)
     * → полуоси `√λ · [COVARIANCE_SCALE]` и азимут большой оси.
     *
     * Физика: `λ_i` — «жёсткость» остатка вдоль собственного вектора.
     * Вдоль базы (радиально к цели) остаток растёт быстро → λ большая →
     * полуось мала; перпендикулярно базе остаток плоский → λ мала →
     * полуось длинная. Поэтому эллипс вытянут ПОПЕРЁК базы — это и есть
     * полевой «сектор неопределённости», а не круг.
     *
     * Формулы для `[[a, c], [c, b]]`: `λ± = (a+b)/2 ± sqrt(((a−b)/2)² + c²)`;
     * собственный вектор при λ₊ — `(c, λ₊−a)` (или `(λ₊−b, c)`, если c≈0).
     */
    private fun ellipseOf(cloud: List<Hypothesis>): Ellipse {
        val m = cloud.size
        if (m < 2) return Ellipse(MIN_D_M, MIN_D_M, Double.NaN)
        var mx = 0.0
        var my = 0.0
        for (h in cloud) { mx += h.e; my += h.n }
        mx /= m; my /= m
        var see = 0.0
        var ssn = 0.0
        var sen = 0.0
        for (h in cloud) {
            val de = h.e - mx
            val dn = h.n - my
            see += de * de
            ssn += dn * dn
            sen += de * dn
        }
        see /= m; ssn /= m; sen /= m
        val tr = see + ssn
        val half = (see - ssn) / 2.0
        val disc = sqrt(max(0.0, half * half + sen * sen))
        val l1 = tr / 2.0 + disc
        val l2 = max(0.0, tr / 2.0 - disc)
        // Собственный вектор при λ₊; при sen≈0 матрица диагональна.
        val v1e: Double
        val v1n: Double
        if (abs(sen) > 1.0e-9) {
            v1e = sen
            v1n = l1 - see
        } else if (see >= ssn) {
            v1e = 1.0; v1n = 0.0
        } else {
            v1e = 0.0; v1n = 1.0
        }
        val nv = Geo.hypot(v1e, v1n)
        if (nv <= 1.0e-9) return Ellipse(MIN_D_M, MIN_D_M, Double.NaN)
        // Азимут большой оси, 0 = север: atan2(восток, север). В 0..180 не
        // нормируем: ось симметрична, а знак выбирает совет.
        val bearing = (Math.toDegrees(atan2(v1e / nv, v1n / nv)) + 360.0) % 360.0
        return Ellipse(
            major = COVARIANCE_SCALE * sqrt(l1),
            minor = COVARIANCE_SCALE * sqrt(l2),
            bearingDeg = bearing,
        )
    }

    /**
     * Зеркальная неоднозначность (T3.2): 2-means по облаку.
     *
     * Флаг ставим, если разнос центроидов > [bimodalThresholdRatio]·minor
     * И обе массы ≥ [bimodalMinMass] облака: иначе «два конца вытянутого
     * эллипса» (нормальная ситуация) ложно сработали бы как неоднозначность.
     */
    private fun isBimodal(cloud: List<Hypothesis>, minor: Double): Boolean {
        // На облаке < 2·MIN_CLOUD различить две массы осмысленно нечем.
        if (cloud.size < 2 * MIN_CLOUD) return false
        val res = twoMeans(cloud) ?: return false
        val (c1, c2) = res.centroids
        val sep = Geo.hypot(c1.first - c2.first, c1.second - c2.second)
        val total = res.m1 + res.m2
        if (total <= 0.0) return false
        return sep > bimodalThresholdRatio * minor &&
            res.m1 / total >= bimodalMinMass && res.m2 / total >= bimodalMinMass
    }

    /** Итог 2-means: два центроида (ENU) и две массы. */
    private data class TwoMeans(val centroids: Pair<Pair<Double, Double>, Pair<Double, Double>>, val m1: Double, val m2: Double)

    /**
     * 2-means по облаку, 3 итерации. Инициализация — две точки облака с
     * максимальным ВЗАИМНЫМ разносом (экстремумы вдоль главной оси — это
     * и есть «два конца эллипса»). Пустой кластер → null (деградация в
     * «одномодален»), а не бесконечный цикл с переносом центроида.
     */
    private fun twoMeans(cloud: List<Hypothesis>): TwoMeans? {
        var iA = 0
        var iB = 0
        var bestSep = -1.0
        for (i in cloud.indices) {
            val a = cloud[i]
            for (j in i + 1 until cloud.size) {
                val b = cloud[j]
                val s = Geo.hypot(a.e - b.e, a.n - b.n)
                if (s > bestSep) { bestSep = s; iA = i; iB = j }
            }
        }
        var c1e = cloud[iA].e; var c1n = cloud[iA].n
        var c2e = cloud[iB].e; var c2n = cloud[iB].n
        var m1 = 0.0
        var m2 = 0.0
        repeat(3) {
            var s1e = 0.0; var s1n = 0.0; var n1 = 0
            var s2e = 0.0; var s2n = 0.0; var n2 = 0
            for (h in cloud) {
                val d1 = Geo.hypot(h.e - c1e, h.n - c1n)
                val d2 = Geo.hypot(h.e - c2e, h.n - c2n)
                if (d1 <= d2) { s1e += h.e; s1n += h.n; n1++ } else { s2e += h.e; s2n += h.n; n2++ }
            }
            if (n1 == 0 || n2 == 0) return null
            m1 = n1.toDouble(); m2 = n2.toDouble()
            c1e = s1e / n1; c1n = s1n / n1
            c2e = s2e / n2; c2n = s2n / n2
        }
        return TwoMeans((c1e to c1n) to (c2e to c2n), m1, m2)
    }

    /**
     * Совет маршрута (T3.2): идти ВДОЛЬ большой оси.
     *
     * Физика: перпендикулярно базе остаток плоский → там информации нет;
     * вдоль эллипса (там, где он узкий) остаток меняется быстро → шаг вдоль
     * большой оси сразу проверится уровнем на следующем пакете маяка.
     * Знак выбирается от ТЕКУЩЕЙ позиции (centroid журнала): берём то из
     * двух направлений, что УВОДИТ наружу — шаг «наружу» из плоской зоны
     * сразу меняет базу, шаг «внутрь» её ухудшает.
     *
     * Дистанция: `clamp(0.5·major, [ADVICE_MIN_M], [ADVICE_MAX_M])`.
     */
    private fun adviceFor(ellipse: Ellipse, cx: Double, cy: Double, informative: Boolean): Advice {
        if (!informative || ellipse.bearingDeg.isNaN()) return Advice(0.0, Double.NaN, null)
        val dist = (0.5 * ellipse.major).coerceIn(ADVICE_MIN_M, ADVICE_MAX_M)
        val aDeg = ellipse.bearingDeg
        val bDeg = (ellipse.bearingDeg + 180.0) % 360.0
        fun vec(deg: Double): Pair<Double, Double> =
            dist * sin(Math.toRadians(deg)) to dist * cos(Math.toRadians(deg))
        val (aE, aN) = vec(aDeg)
        val (bE, bN) = vec(bDeg)
        val bearing = if (Geo.hypot(cx + aE, cy + aN) >= Geo.hypot(cx + bE, cy + bN)) aDeg else bDeg
        val text = "пройдите %.0f м курсом %.0f° (поперёк прежнего маршрута)".format(dist, bearing)
        return Advice(dist, bearing, text)
    }

    /**
     * Решение общего M·x = rhs (Гаусс с partial pivoting), k×k.
     * Копия `GradientTracker.solveGeneral`: кросс-классовых зависимостей в
     * core нет сознательно — ядро остаётся плоским и тестируемым поодиночке.
     * Обусловленность: pivot < 1e-9·maxPivot → null.
     */
    private fun solveGeneral(m0: Array<DoubleArray>, rhs0: DoubleArray): DoubleArray? {
        val k = rhs0.size
        val m = Array(k) { i -> DoubleArray(k + 1) { j -> if (j < k) m0[i][j] else rhs0[i] } }
        for (col in 0 until k) {
            var piv = col
            for (r in col + 1 until k) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
            val maxPiv = (0 until k).maxOf { abs(m[it][col]) }
            if (abs(m[piv][col]) < 1e-9 * maxOf(maxPiv, 1.0)) return null
            val t = m[col]; m[col] = m[piv]; m[piv] = t
            for (r in 0 until k) {
                if (r == col) continue
                val f = m[r][col] / m[col][col]
                for (j in col..k) m[r][j] -= f * m[col][j]
            }
        }
        return DoubleArray(k) { m[it][k] / m[it][it] }
    }
}