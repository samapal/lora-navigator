package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Модель пути «лог-дистанция»:  RSSI(d) = rssi1m − 10·n·log10(d).
 *
 * Константы calibrуются полевой калибровкой (тест-план: 10/30/100/300/800 м,
 * по 5 пакетов на точке, регрессия RSSI vs log d). До калибровки — значения по умолчанию
 * для пары «Gizont 2.5 dBi (маяк) + штатный штырь (пеленгатор)», rssi1m ≈ −30 дБм.
 */
data class RssiCalibration(
    /** Уровень на 1 метре, дБм (в себя свёрнуты мощности передатчика и усила антенн). */
    var rssi1m: Double = -30.0,
    /** Показатель затухания: 2.0 — открытое поле, 3.2 — смешанный лес, 4.0 — застройка. */
    var n: Double = 3.0,
    /** Реальный разброс измерений, дБ (σ_r). */
    var sigmaR: Double = 6.0,
    /**
     * G4: модель откалибрована полевой калибровкой (ручной setCalibration или
     * мастер). До калибровки Δ-тест не блокирует GO_TO: пороги дБ на
     * некалиброванной модели систематически смещены.
     *
     * T3.3: этот флаг больше НЕ является достаточным условием блокировки —
     * решение принимает [calibrationSource] (нужен именно FIELD_FIT). Флаг
     * оставлен как индикатор «калибровку вообще делали» для UI и логов.
     */
    var isCalibrated: Boolean = false,
    /**
     * T3.3: ОТКУДА взята калибровка. Разные источники имеют разную
     * достоверность, и Δ-тест обязан это учитывать:
     *
     *  - [Source.DEFAULT] — значения из документа (rssi1m = −30 — заглушка);
     *  - [Source.ONE_TAP] — один тап «Я в 10 м от маяка, лицом к нему»:
     *    rssi1m правдоподобен, но наклон `n` НЕ измерен (остался прежним);
     *  - [Source.FIELD_FIT] — мастер по точкам 10/30/100 м: измерены и
     *    rssi1m, и n, и σ_r — единственный источник, которому Δ-тест имеет
     *    право блокировать GO_TO.
     *
     * Физика: однотап сдвигает кривую по вертикали, но не даёт наклона.
     * Ошибочный `n` (лес 3.8 при принятых 3.0) даёт систематический уклон
     * Δ на всех дистанциях дальше точки калибровки. Блокировать GO_TO по
     * такой модели — выбрасывать пользователя из рабочего режима из-за
     * собственного незнания наклона, а не из-за реального противоречия
     * GPS ↔ сигнал.
     */
    var calibrationSource: Source = Source.DEFAULT,
) {
    /** T3.3: источник калибровки модели пути. */
    enum class Source { DEFAULT, ONE_TAP, FIELD_FIT }
    fun predict(distM: Double): Double = rssi1m - 10.0 * n * log10(max(distM, 1.0))

    fun distanceFrom(rssiDb: Double): Double =
        10.0.pow((rssi1m - rssiDb) / (10.0 * n))

    companion object {
        /** Выше этого уровня отчёт RSSI (SX1262) насыщается — дистанция по нему не считается. */
        const val SATURATION_DBM = -40.0

        /** Порог ближней зоны: градиент становится шумным, переходим к «шаг-и-сравнение». */
        const val CLOSE_DBM = -55.0
    }
}

/**
 * Экспоненциальный сглаживатель RSSI (EMA).
 *
 * Раньше α была ПОШТУЧНОЙ (константа 0.35): «память» считалась в пакетах,
 * а не во времени. Пакет маяка приходит раз в ~12 с, поэтому хвост EMA
 * (6–9 пакетов) давал 70–110 с заметного отставания — полевой симптом
 * «нет ощущения, что данные в моменте используются».
 *
 * Теперь α = 1 − exp(−Δt/τ): сглаживание идёт по ВРЕМЕНИ. При τ=15 с и
 * пакете раз в 12 с α≈0.55 — отставание спадает в разы, а одиночный
 * всплеск по-прежнему режется.
 *
 * @param alpha     запасная поштучная α, если время не передаётся (тесты)
 * @param tauMs     постоянная времени, мс; 0 → Timeless-режим (alpha)
 * @param maxAlpha  потолок α: защита от «сырого» прохода при длинном Δt
 */
class RssiSmoother(
    private val alpha: Double = 0.35,
    private val tauMs: Double = TIME_BASED_TAU_MS,
    private val maxAlpha: Double = 0.8,
) {
    private var value: Double? = null
    private var lastMs: Long = 0L

    /**
     * @param x     новый замер, дБм
     * @param tsMs  момент замера; 0 — поштучный режим (обратная совместимость)
     */
    fun step(x: Double, tsMs: Long = 0L): Double {
        val prev = value
        if (prev == null) {
            value = x
            lastMs = tsMs
            return x
        }
        val a = if (tauMs > 0.0 && tsMs > 0L && lastMs > 0L && tsMs > lastMs) {
            // α = 1 − exp(−Δt/τ), ограниченная сверху: при разрыве потока
            // (Δt = минута) α → 1 и сглаживание выключилось бы само.
            (1.0 - exp(-(tsMs - lastMs) / tauMs)).coerceIn(0.0, maxAlpha)
        } else {
            alpha
        }
        lastMs = tsMs
        value = prev + a * (x - prev)
        return value!!
    }

    val current: Double? get() = value
    fun reset() { value = null; lastMs = 0L }

    companion object {
        /** Постоянная времени по умолчанию, мс (15 с ≈ один пакет маяка). */
        const val TIME_BASED_TAU_MS = 15_000.0
    }
}

/**
 * Трекер градиента по пройденному пути (МНК по метрам, а не по секундам).
 *
 * Аппроксимирует rssi = a + b·east + c·north по сэмплам, разнесённым на ≥ minBaseM
 * пройденных метров; вектор (b, c) — направление роста сигнала.
 *
 * Реальность (конус градиента на всенаправленных): градиент достоверен лишь внутри
 * ~100–250 м от цели — наружу [estimate] помечает результат как недостоверный.
 */
class GradientTracker(
    private val minBaseM: Double = 25.0,
    private val maxAgeSamples: Int = 40,
    /**
     * Скользящее ПРОСТРАНСТВЕННОЕ окно: сэмплы старше [maxBaseM] пройденных
     * метров от текущего выпадают. Без него обход парка (300+ м) усреднял
     * ВЕСЬ круг: в оценке оставались точки, где картина сигнала уже другая —
     * систематический пространственный сдвиг направления (40–85 м).
     */
    private val maxBaseM: Double = 120.0,
) {

    companion object {
        /** T2.4: минимум сэмплов с курсом для теневого члена. */
        const val SHADOW_MIN_SAMPLES = 6

        /** T2.4: минимальный разнос курса, °, для включения теневого члена. */
        const val SHADOW_MIN_HEADING_SPREAD_DEG = 45.0

        /** T2.4: максимальная разница курса для shadow-drop («не разворот»). */
        const val SHADOW_DROP_MAX_HEADING_DELTA_DEG = 30.0

        /** Максимальный возраст сэмпла градиента, мс (5 мин). */
        const val GRADIENT_MAX_AGE_MS = 300_000L
    }

    /**
     * T2.2: сэмпл градиента с качеством. [snrDb], [accuracyM], [omegaDps]
     * со значениями по умолчанию — старые вызовы дают w_norm = 1 (идеал),
     * поведение МНК побитово прежнее.
     */
    class Sample(
        val pathM: Double,
        val rssi: Double,
        val east: Double,
        val north: Double,
        val snrDb: Double? = null,
        val accuracyM: Float = 0f,
        val omegaDps: Double = 0.0,
        /**
         * T2.4: курс пользователя в момент замера, градусы (0 = север).
         * null — курс неизвестен (сэмпл не участвует в курсовом разнообразии).
         */
        val headingDeg: Double? = null,
        /**
         * Момент замера (wall-clock мс) — для темпорального старения в estimate().
         * 0 — время неизвестно (старые тесты/вызовы): прунинг отключён.
         */
        val tMs: Long = 0L,
    ) {
        /** Нормированный вес (σ_r/σ_i)² при эталонном σ_r; σ_r ≤ 0 → 1.0. */
        fun weightNorm(sigmaR: Double): Double {
            if (sigmaR <= 0.0) return 1.0
            val snrPenalty = 1.0 + maxOf(0.0, -(snrDb ?: 0.0)) / 10.0
            val accPenalty = sqrt(1.0 + (accuracyM.toDouble() / 10.0).pow(2))
            val omegaPenalty = sqrt(1.0 + (omegaDps / 15.0).pow(2))
            val sigmaI = sigmaR * snrPenalty * accPenalty * omegaPenalty
            return (sigmaR / sigmaI).pow(2)
        }
    }

    private val samples = ArrayDeque<Sample>()

    /** База градиента в режиме CLOSE (шаг-и-сравнение): короче. */
    fun reset() { samples.clear() }

    /**
     * Заменить ПОСЛЕДНИЙ сэмпл, если он свежий и близкий по пути.
     * Возвращает true, если замена произошла.
     */
    fun replaceLastIfFresh(
        nowMs: Long,
        maxAgeMs: Long,
        maxPathDeltaM: Double,
        newSample: Sample,
    ): Boolean {
        val last = samples.lastOrNull() ?: return false
        if (nowMs - last.tMs > maxAgeMs) return false
        if (abs(last.pathM - newSample.pathM) >= maxPathDeltaM) return false
        samples.removeLast()
        samples.addLast(newSample)
        return true
    }

    fun add(sample: Sample) {
        samples.addLast(sample)
        while (samples.size > maxAgeSamples) samples.removeFirst()
        /* Пространственное окно: старая база не смешивается с новой.
           Условие size>1 — никогда не оставляем окно пустым. */
        while (samples.size > 1 && samples.last().pathM - samples.first().pathM > maxBaseM) {
            samples.removeFirst()
        }
    }

    /** Сколько сэмплов в окне — для UI («градиент: N сэмплов / база M м»). */
    val sampleCount: Int get() = samples.size

    /**
     * Уровни S сэмплов окна в порядке добавления — диагностика и тесты
     * (градиент обязан получать сырой S, а не сглаженный).
     */
    val sampleLevels: List<Double> get() = samples.map { it.rssi }

    data class Gradient(
        /** Пеленг на рост сигнала, градусы. */
        val bearingDeg: Double,
        /** Величина градиента, дБ/м. */
        val gainDbPerM: Double,
        /** База, на которой посчитано, метры. */
        val baseM: Double,
        /** Изменение сигнала на базе, дБ. */
        val deltaDb: Double,
        /** |∇|·база ≥ 2σ_r — направлению можно верить. */
        val reliable: Boolean,
        /**
         * T2.4: включён ли теневой член (дизайн [1, e, n, cosθ, sinθ]).
         * false — fallback на плоскость 3 параметра (пеленг из тех же
         * пространственных коэффициентов [b, c]).
         */
        val shadowModel: Boolean = false,
    )

    /**
     * Оценить градиент.
     *
     * @param sigmaR эталонный разброс σ_r (дБ).
     * @param nowMs wall-clock время (мс) для темпорального прунинга;
     *   0 — прунинг отключён (обратная совместимость с тестами).
     */
    fun estimate(sigmaR: Double, nowMs: Long = 0L): Gradient? {
        // Темпоральное прунинг: удалить сэмплы старше GRADIENT_MAX_AGE_MS.
        if (nowMs > 0L) {
            while (samples.isNotEmpty() && samples.first().tMs > 0L &&
                nowMs - samples.first().tMs > GRADIENT_MAX_AGE_MS) {
                samples.removeFirst()
            }
        }
        if (samples.size < 3) return null
        val first = samples.first()
        val last = samples.last()
        val base = last.pathM - first.pathM
        if (base < minBaseM) return null

        /* T2.4: теневой член (единый хват, пеленгатор на груди): уровень
           модулируется курсом +D·cos(θ−φ) = D·(cosφ·cosθ + sinφ·sinθ).
           Включаем ТОЛЬКО при разнообразии курса ≥ 45° и ≥ 6 сэмплах
           (на прямом участке cos/sin вырождены в интерцепт); иначе —
           fallback на плоскость 3 параметра. Контроль обусловленности
           (det/cond) — тоже fallback. */
        if (shadowEligible()) {
            estimateShadow(sigmaR, first, last, base)?.let { return it }
        }

        // Нормальные уравнения МНК для rssi = a + b·e + c·n.
        // T2.2: взвешенные по w_norm = (σ_r/σ_i)²; при идеальных сэмплах
        // (дефолтные snr/acc/ω) w = 1 и система побитово прежняя.
        var n = 0.0; var se = 0.0; var sn = 0.0
        var see = 0.0; var sen = 0.0; var snn = 0.0
        var sy = 0.0; var sey = 0.0; var sny = 0.0
        for (s in samples) {
            val w = s.weightNorm(sigmaR)
            n += w; se += w * s.east; sn += w * s.north
            see += w * s.east * s.east; sen += w * s.east * s.north; snn += w * s.north * s.north
            sy += w * s.rssi; sey += w * s.east * s.rssi; sny += w * s.north * s.rssi
        }
        val sol = solve3(
            doubleArrayOf(n, se, sn, se, see, sen, sn, sen, snn),
            doubleArrayOf(sy, sey, sny),
        ) ?: return null
        // BUG-1 FIX: design matrix is [1, e, n] -> sol = (intercept, b_east, c_north).
        // Previously took sol[0] (intercept ~ -100 dBm) as b_east, forcing bearing ~ 270 deg.
        val (b, c) = Pair(sol[1], sol[2])
        val gain = hypot(b, c)
        val bearing = (Math.toDegrees(atan2(b, c)) + 360.0) % 360.0
        // Оценка Δ на базе: проекция градиента на смещение конец-конец
        val delta = b * (last.east - first.east) + c * (last.north - first.north)
        /* Надёжность: |Δ| ≥ max(4.0, 2·σ_r·√(2/N)) И база ≥ 25 м И N ≥ 6.
           Плоский порог 2σ на малом N (3–5) пропускал шум; при N=40 и
           σ=6 → 2·6·√(2/40) ≈ 2.7 < 4 → работает порог 4.0 дБ. */
        val sc = samples.size
        val reliableGate = abs(delta) >= maxOf(4.0, 2.0 * sigmaR * sqrt(2.0 / sc)) &&
            base >= minBaseM && sc >= 6
        return Gradient(
            bearingDeg = bearing,
            gainDbPerM = gain,
            baseM = base,
            deltaDb = delta,
            reliable = reliableGate,
            shadowModel = false,
        )
    }

    /**
     * T2.4: достаточно ли курсового разнообразия для теневого члена:
     * ≥ [SHADOW_MIN_SAMPLES] сэмплов и разнос курса ≥ [SHADOW_MIN_HEADING_SPREAD_DEG].
     */
    private fun shadowEligible(): Boolean {
        if (samples.size < SHADOW_MIN_SAMPLES) return false
        val headings = samples.mapNotNull { it.headingDeg }
        if (headings.size < SHADOW_MIN_SAMPLES) return false
        return headingSpreadDeg(headings) >= SHADOW_MIN_HEADING_SPREAD_DEG
    }

    /**
     * T2.4: МНК 5×5 по дизайну [1, e, n, cosθ, sinθ]:
     * rssi = a + b·e + c·n + d·cosθ + f·sinθ. Пеленг — из ПРОСТРАНСТВЕННЫХ
     * коэффициентов atan2(b, c); косинусные (d, f) — только компенсация
     * теневой модуляции. null — система вырождена (обусловленность).
     */
    private fun estimateShadow(
        sigmaR: Double,
        first: Sample,
        last: Sample,
        base: Double,
    ): Gradient? {
        val k = 5
        // Нормальные уравнения: A = XᵀWX (5×5), rhs = XᵀWy
        val A = Array(k) { DoubleArray(k) }
        val rhs = DoubleArray(k)
        for (s in samples) {
            val hd = s.headingDeg ?: continue
            val th = Math.toRadians(hd)
            val row = doubleArrayOf(1.0, s.east, s.north, cos(th), sin(th))
            val w = s.weightNorm(sigmaR)
            for (i in 0 until k) {
                rhs[i] += w * row[i] * s.rssi
                for (j in 0 until k) A[i][j] += w * row[i] * row[j]
            }
        }
        val sol = solveGeneral(A, rhs) ?: return null
        val (b, c) = Pair(sol[1], sol[2])
        val gain = hypot(b, c)
        val bearing = (Math.toDegrees(atan2(b, c)) + 360.0) % 360.0
        val delta = b * (last.east - first.east) + c * (last.north - first.north)
        val sc2 = samples.size
        val reliableGate2 = abs(delta) >= maxOf(4.0, 2.0 * sigmaR * sqrt(2.0 / sc2)) &&
            base >= minBaseM && sc2 >= 6
        return Gradient(
            bearingDeg = bearing,
            gainDbPerM = gain,
            baseM = base,
            deltaDb = delta,
            reliable = reliableGate2,
            shadowModel = true,
        )
    }

    /**
     * Разнос курса списка, градусы: максимум попарной угловой дистанции
     * (грубо, но достаточный для гейта ≥45°/≥60°).
     */
    private fun headingSpreadDeg(headings: List<Double>): Double {
        if (headings.size < 2) return 0.0
        var m = 0.0
        for (i in headings.indices) {
            for (j in i + 1 until headings.size) {
                var d = abs(headings[i] - headings[j]) % 360.0
                if (d > 180.0) d = 360.0 - d
                if (d > m) m = d
            }
        }
        return m
    }

    /**
     * T2.4: решение общего M·x = rhs (Гаусс с partial pivoting), k×k.
     * Обусловленность: pivot < 1e-9·maxPivot → null (fallback на 3 параметра).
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

    /**
     * «Теневой клин»: если за ≥ dropBaseM пути сигнал упал на ≥ dropDb —
     * цель лежит в полуплоскости, противоположной направлению движения.
     * Возвращает азимут движения, после которого сигнал упал (клин «за спиной» цели),
     * либо null.
     *
     * T2.4: падение считается ТОЛЬКО между сэмплами с разницей курса
     * < [SHADOW_DROP_MAX_HEADING_DELTA_DEG]: иначе «падение» — разворот
     * корпуса (теневая модуляция хвата), а не теневой клин пути.
     * Без курсов в сэмплах — поведение прежнее (гейт молчит).
     */
    fun detectShadowDrop(dropDb: Double = 3.0, dropBaseM: Double = 15.0): Double? {
        val last = samples.lastOrNull() ?: return null
        val ref = samples.firstOrNull { last.pathM - it.pathM in dropBaseM..(dropBaseM * 3) } ?: return null
        // T2.4: разворот корпуса — не клин.
        val hLast = last.headingDeg
        val hRef = ref.headingDeg
        if (hLast != null && hRef != null) {
            var dh = abs(hLast - hRef) % 360.0
            if (dh > 180.0) dh = 360.0 - dh
            if (dh >= SHADOW_DROP_MAX_HEADING_DELTA_DEG) return null
        }
        if (last.rssi - ref.rssi > -dropDb) return null
        // Направление движения между этими точками (в системе ENU: atan2(Δeast, Δnorth))
        val brg = (Math.toDegrees(atan2(last.east - ref.east, last.north - ref.north)) + 360.0) % 360.0
        return brg
    }

    /** Решение системы 3x3 (Гаусс с Partial Pivoting). */
    private fun solve3(a: DoubleArray, rhs: DoubleArray): DoubleArray? {
        val m = arrayOf(
            doubleArrayOf(a[0], a[1], a[2], rhs[0]),
            doubleArrayOf(a[3], a[4], a[5], rhs[1]),
            doubleArrayOf(a[6], a[7], a[8], rhs[2]),
        )
        for (col in 0..2) {
            var piv = col
            for (r in col + 1..2) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
            if (abs(m[piv][col]) < 1e-9) return null
            val t = m[col]; m[col] = m[piv]; m[piv] = t
            for (r in 0..2) {
                if (r == col) continue
                val f = m[r][col] / m[col][col]
                for (k in col..3) m[r][k] -= f * m[col][k]
            }
        }
        return doubleArrayOf(m[0][3] / m[0][0], m[1][3] / m[1][1], m[2][3] / m[2][2])
    }
}