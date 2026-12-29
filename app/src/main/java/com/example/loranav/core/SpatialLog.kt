package com.example.loranav.core

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Журнал пространственных замеров сигнала (T8, Фаза 2 → v2 по T3.1).
 *
 * Каждая запись — «когда, где, куда смотрел, что слышал, и НАСКОЛЬКО
 * этому можно верить»: (t, lat, lon, heading, S, accuracy, ω, SNR).
 * Это отправная точка для [SpatialLocator]: взвешенный МНК log-distance
 * + угловая тень тела дают оценку координат цели ИЗ ХОДЬБЫ (обход парка
 * по диагоналям), без ручных сканов.
 *
 * ## T3.1: три изменения против «наивного» кольца
 *
 * 1. **Качество.** Запись хранит метрики качества (точность GNSS, ω курса,
 *    SNR) — из них [SpatialLocator] строит нормированные веса `w = (σ_r/σ_i)²`.
 *    Без этого шумный замер в подлеске весил ровно как чистый.
 *
 * 2. **Prune при вставке** ([PRUNE_AGE_MS], [PRUNE_DISTANCE_M]). Журнал
 *    хранит картину сигнала вокруг цели: запись старше получаса или дальше
 *    полкилометра от позиции НОВОЙ записи уже описывает другую область,
 *    и в МНК она только портит. Раньше старое вытеснялось молча и по
 *    объёму, а не по осмысленности.
 *
 * 3. **Децимация с сохранением углов.** Ключ `(cell10м E, cell10м N,
 *    сектор курса 45°)` в ENU от origin журнала; не более [MAX_PER_KEY]
 *    записей на ключ. При переполнении новая запись занимает место ХУДШЕЙ
 *    по σ_i, если сама лучше, иначе отбрасывается. Ключ ВКЛЮЧАЕТ СЕКТОР
 *    КУРСА: без него 25 пакетов на месте (повороты корпуса вокруг своей
 *    оси) схлопнулись бы в одну клетку 10×10 м и выбросились именно те
 *    замеры, что единственные несут информацию для теневого члена
 *    `+D·cos(θ−φ)`.
 *
 * Внутренний порядок записей — хронологический (по `tMs`, стабильно к
 * вставке): prune и децимация удаляют записи в произвольном порядке.
 *
 * Чистая логика — тестируется без Android.
 */
class SpatialLog(
    private val maxPoints: Int = MAX_POINTS,
    /** Децимация по ключу (клетка × сектор курса); false — «наивное» кольцо. */
    private val decimate: Boolean = true,
    /** Prune по возрасту; ≤ 0 — выключен. */
    private val pruneAgeMs: Long = PRUNE_AGE_MS,
    /** Prune по дистанции от новой записи; ≤ 0 — выключен. */
    private val pruneDistanceM: Double = PRUNE_DISTANCE_M,
) {

    /**
     * Одна запись журнала.
     *
     * @param accuracyM точность GNSS-фикса точки замера, м (0 — неизвестна).
     * @param omegaDegPerSec |ω| курса в момент замера, °/с: быстрый поворот
     *   смазывает и курс, и уровень — такой замер хуже.
     * @param snrDb SNR пакета, дБ (null — не сообщался).
     */
    data class Entry(
        /** Момент замера, мс. */
        val tMs: Long,
        val lat: Double,
        val lon: Double,
        /** Курс пользователя в момент замера, градусы (0 = север); null — компаса нет. */
        val headingDeg: Double?,
        /** Сырой уровень S (дБм) пакета, привязанного к этой точке. */
        val sDb: Double,
        /** Точность GNSS-фикса точки замера, м. */
        val accuracyM: Float = 0f,
        /** |ω| курса в момент замера, °/с. */
        val omegaDegPerSec: Double = 0.0,
        /** SNR пакета, дБ (null — неизвестен). */
        val snrDb: Double? = null,
    ) {
        /**
         * Ожидаемый разброс записи σ_i, дБ — формула та же, что в `Scan360`
         * и `GradientTracker` (T2.2), чтобы вес `(σ_r/σ_i)²` был единым по
         * всем фитам. σ_r ≤ 0 → 1.0 (взвешивание выключено).
         */
        fun sigmaEstimate(sigmaR: Double): Double {
            if (sigmaR <= 0.0) return 1.0
            val snrPenalty = 1.0 + (max(0.0, -(snrDb ?: 0.0)) / 10.0)
            val accPenalty = sqrt(1.0 + (accuracyM.toDouble() / 10.0).pow(2))
            val omegaPenalty = sqrt(1.0 + (omegaDegPerSec / 15.0).pow(2))
            return sigmaR * snrPenalty * accPenalty * omegaPenalty
        }

        /**
         * Сектор курса 45°: 0..7 (0 = север). -1 — курс неизвестен; такие
         * записи складываются в отдельную корзину и никогда не вытесняют
         * записи с известным курсом.
         */
        val headingBin45: Int
            get() {
                val h = headingDeg ?: return UNKNOWN_HEADING_BIN
                val norm = ((h % 360.0) + 360.0) % 360.0
                return (norm / 45.0).toInt().coerceIn(0, 7)
            }
    }

    /** Запись с внутренним порядковым номером — ключ идентичности и тайбрейк. */
    private class Rec(val seq: Long, val e: Entry)

    /** Ключ децимации: клетка 10×10 м в ENU от origin журнала + сектор курса. */
    private data class Key(val cellE: Int, val cellN: Int, val headingBin: Int)

    /** Все записи журнала в хронологическом порядке. */
    private val records = ArrayList<Rec>()

    /** Ключ → записи (ссылки на те же [Rec], что в [records]). */
    private val byKey = HashMap<Key, ArrayList<Rec>>()

    /** Origin журнала (координаты первой записи) — база ENU-клеток. */
    private var originLat: Double? = null
    private var originLon: Double? = null

    /** Последний выданный порядковый номер. */
    private var seqCounter = 0L

    /** Число записей в журнале. */
    val size: Int get() = records.size

    /**
     * Копия журнала (старые → новые) — для оценщика.
     * Хронология гарантирована: prune и децимация удаляют записи в
     * произвольном порядке, а МНК и медианы ожидают порядок по времени.
     */
    fun snapshot(): List<Entry> = records.map { it.e }

    /**
     * Добавить запись: prune устаревших/далёких → децимация по ключу →
     * ограничение общего объёма.
     */
    fun add(entry: Entry) {
        if (originLat == null) {
            originLat = entry.lat
            originLon = entry.lon
        }
        val rec = Rec(seqCounter++, entry)
        // Хронологический порядок гарантирован на вставке: prune и децимация
        // удаляют записи в произвольном порядке, а snapshot обязан отдавать
        // историю по времени (МНК и тренды ожидают хронологию).
        var at = records.size
        while (at > 0 && records[at - 1].e.tMs > entry.tMs) at--
        records.add(at, rec)
        val key = keyOf(entry)
        byKey.getOrPut(key) { ArrayList() }.add(rec)

        prune()
        if (decimate) decimateKey(key)
        trimToCapacity()
    }

    fun clear() {
        records.clear()
        byKey.clear()
        originLat = null
        originLon = null
        seqCounter = 0L
    }

    /**
     * v5.1 (§3.2): «эластичная зона» — отбросить СТАРУЮ половину журнала
     * (по хронологии записей). Вызывается движком, когда own стоит у «пустого
     * центра» устаревшего spatialFix и уровень цели слаб — старые замеры
     * описывают область, где цели уже нет; свежая половина хранит текущую
     * картину. Порядок записей INTERNAL — хронологический (гарантия [add]),
     * поэтому «первая половина» = records.take(n/2).
     *
     * @return число удалённых записей (0 — журнал пуст или уже обрезан).
     */
    fun trimOldHalf(): Int {
        if (records.isEmpty()) return 0
        val doomedIds = records.take(records.size / 2).map { it.seq }.toHashSet()
        records.removeAll { it.seq in doomedIds }
        for (key in ArrayList(byKey.keys)) {
            val bucket = byKey[key] ?: continue
            bucket.removeAll { it.seq in doomedIds }
            if (bucket.isEmpty()) byKey.remove(key)
        }
        return doomedIds.size
    }

    /**
     * Заменить последнюю запись, если она свежая и близкая.
     * Возвращает true, если замена произошла.
     */
    fun replaceLastIfFresh(
        nowMs: Long,
        maxAgeMs: Long,
        maxDistM: Double,
        newEntry: Entry,
    ): Boolean {
        val last = records.lastOrNull() ?: return false
        if (nowMs - last.e.tMs > maxAgeMs) return false
        if (Geo.distance(last.e.lat, last.e.lon, newEntry.lat, newEntry.lon) >= maxDistM) return false
        // Remove old record from all structures
        val oldKey = keyOf(last.e)
        byKey[oldKey]?.remove(last)
        if (byKey[oldKey]?.isEmpty() == true) byKey.remove(oldKey)
        records.remove(last)
        // Add new record
        add(newEntry)
        return true
    }

    /**
     * Prune ПРИ ВСТАВКЕ (T3.1): удалить записи старше [pruneAgeMs] от
     * новой ИЛИ дальше [pruneDistanceM] от позиции новой записи.
     * Точка и время отсчёта — новая запись: она единственная «текущая».
     */
    private fun prune() {
        if (pruneAgeMs <= 0L && pruneDistanceM <= 0.0) return
        val fresh = records.last().e
        val doomed = ArrayList<Rec>()
        for (r in records) {
            if (r === records.last()) continue
            var drop = false
            if (pruneAgeMs > 0L && fresh.tMs - r.e.tMs > pruneAgeMs) drop = true
            if (!drop && pruneDistanceM > 0.0 &&
                Geo.distance(fresh.lat, fresh.lon, r.e.lat, r.e.lon) > pruneDistanceM
            ) {
                drop = true
            }
            if (drop) doomed += r
        }
        if (doomed.isEmpty()) return
        val doomedIds = doomed.map { it.seq }.toHashSet()
        records.removeAll { it.seq in doomedIds }
        // Ключи чистим ДО обхода byKey: remove во время итерации по map
        // даёт ConcurrentModificationException.
        for (key in ArrayList(byKey.keys)) {
            val bucket = byKey[key] ?: continue
            bucket.removeAll { it.seq in doomedIds }
            if (bucket.isEmpty()) byKey.remove(key)
        }
    }

    /**
     * Децимация одного ключа: не более [MAX_PER_KEY] записей. При
     * переполнении вытесняется ХУДШАЯ по σ_i, если новая лучше неё;
     * иначе отбрасывается новая — «слепой» FIFO тут недопустим: лучший
     * замер на месте обязан выжить.
     */
    private fun decimateKey(key: Key) {
        val bucket = byKey[key] ?: return
        if (bucket.size <= MAX_PER_KEY) return
        val newest = bucket.last()
        var worst = bucket[0]
        for (r in bucket) if (r.e.sigmaEstimate(QUALITY_SIGMA_R) > worst.e.sigmaEstimate(QUALITY_SIGMA_R)) worst = r
        val better = newest.e.sigmaEstimate(QUALITY_SIGMA_R) < worst.e.sigmaEstimate(QUALITY_SIGMA_R)
        val victim = if (better) worst else newest
        bucket.remove(victim)
        if (bucket.isEmpty()) byKey.remove(key)
        records.remove(victim)
    }

    /** Ограничение общего объёма: выкидываем самые старые записи. */
    private fun trimToCapacity() {
        while (records.size > maxPoints) {
            val oldest = records.first()
            records.removeAt(0)
            val key = keyOf(oldest.e)
            byKey[key]?.remove(oldest)
            if (byKey[key]?.isEmpty() == true) byKey.remove(key)
        }
    }

    private fun keyOf(e: Entry): Key {
        val oLat = originLat ?: return Key(0, 0, e.headingBin45)
        val oLon = originLon ?: return Key(0, 0, e.headingBin45)
        // Geo.toENU: Pair(восток, север).
        val enu = Geo.toENU(oLat, oLon, e.lat, e.lon)
        return Key(
            cellE = floor(enu.first / CELL_M).toInt(),
            cellN = floor(enu.second / CELL_M).toInt(),
            headingBin = e.headingBin45,
        )
    }

    companion object {
        /** Ёмкость журнала: 500 точек (при пакете раз в 12 с ≈ 1.7 ч ходьбы). */
        const val MAX_POINTS = 500

        /** T3.1: записей на ключ (клетка 10 м × сектор курса 45°). */
        const val MAX_PER_KEY = 3

        /** T3.1: размер клетки децимации, м. */
        const val CELL_M = 10.0

        /** T3.1: возраст записи, после которого она выбрасывается при вставке. */
        const val PRUNE_AGE_MS = 30L * 60L * 1000L

        /** T3.1: дистанция от текущей позиции, за которой запись выбрасывается. */
        const val PRUNE_DISTANCE_M = 500.0

        /** Сектор курса для записей без курса (выотделённая корзина). */
        const val UNKNOWN_HEADING_BIN = -1

        /**
         * Эталонный σ_r для сравнения качества записей внутри ключа.
         * Абсолютное значение не важно — важно относительное (веса в
         * [SpatialLocator] нормируются на `calibration.sigmaR`).
         */
        const val QUALITY_SIGMA_R = 6.0
    }
}