package com.example.loranav.core

/**
 * Block C: Hot/Cold tracker — hybrid displacement-first tracker with strict
 * time-window fallback when GNSS is unavailable/frozen, PLUS a GNSS-independent
 * 10 m × 10 m grid-cell map of signal strength (v5.3 Section 5).
 *
 * **Distance Mode (primary):** Triggered when `pathM` != null.
 *  - prev window = [pathM - 50, pathM - 25)
 *  - curr window = [pathM - 25, pathM]
 *  - Filter samples strictly where `sample.pathM != null`.
 *  - If BOTH windows have >= 2 samples: deltaDb = currMedian - prevMedian.
 *  - If windows lack samples (e.g. user walked only 10m): FLAT, deltaDb = null.
 *
 * **v5 P2 (§5 item 1) — TIME fallback on DIST starvation.** The old rule
 *  "**DO NOT FALL BACK TO TIME MODE HERE**" is SUPERSEDED by the v5 prompt:
 *  a DIST window that never fills is not "no information", it is a STARVED
 *  tracker, and a starved tracker is exactly the field defect this stage
 *  cures (session-20261227-123436: `hotColdTimeMode=true` for the whole run).
 *  The fallback is therefore gated on TIME, not on the per-tick window shape:
 *  when the DIST windows have been unable to produce a delta for at least
 *  [HC_TIME_FALLBACK_MS] (20 s) — even with a valid `pathM` — the tracker
 *  switches to the TIME windows. A short walk (the 10 m case) stays DIST and
 *  stays FLAT, because 20 s of starvation have not elapsed yet; that is what
 *  keeps HotColdGuidanceTest.shortWalkWithValidPathDoesNotFallBackToTime and
 *  stationaryPausePreservesDistanceState green.
 *
 * **Time Mode (fallback):** Triggered when `pathM` == null (GNSS unavailable/frozen)
 *  OR when the DIST windows are starved for ≥ [HC_TIME_FALLBACK_MS] (§5 item 1).
 *  - prev window = [nowMs - 60_000, nowMs - 30_000)
 *  - curr window = [nowMs - 30_000, nowMs]
 *  - Require >= 2 samples each.
 *  - v5 P2 (§5 item 2): a window with exactly ONE sample is no longer
 *    discarded — the delta is computed with the sparse threshold
 *    [THRESHOLD_DB_SPARSE] (5.0 dB) and [sparse] is set for diagnostics.
 *
 * **Cell mode (v5.3 Section 5):** Orthogonal to the above and ALWAYS fed.
 *  - Each accepted hops==0 packet is binned into a 10 m × 10 m cell
 *    (~0.00009° latitude; longitude scaled by cos(lat)).
 *  - Per cell: median sDb, sample count n, lastUpdatedMs.
 *  - [bestCell] = max(medianSdb - 0.5·ageMinutes, CAP_DBM), i.e. the
 *    age-decayed level of the strongest cell, capped so a saturated cell can
 *    never outrank a genuinely strong one.
 *  - Cells are reset ONLY in resetForNode()/user Reset — never on turns or stops.
 *
 * State: APPROACH if deltaDb >= threshold, RECEDE if deltaDb <= -threshold, else FLAT.
 * Threshold is sample-count aware: 3.5 dB when both windows have >= 2 samples,
 * otherwise 5.0 dB (v5.3 Section 5).
 */
class HotColdTracker {

    enum class State { APPROACH, RECEDE, FLAT }

    data class Sample(val nowMs: Long, val pathM: Double?, val sDb: Double)

    /** v5.3 Section 5: one 10 m × 10 m grid cell with its signal statistics. */
    data class Cell(
        val latCenter: Double,
        val lonCenter: Double,
        val medianSdb: Double,
        val n: Int,
        val lastUpdatedMs: Long,
    ) {
        /** Distance from a position to this cell centre, metres. */
        fun distanceM(lat: Double, lon: Double): Double =
            Geo.distance(lat, lon, latCenter, lonCenter)

        /**
         * v5.3 Section 5: age-decayed level. Older cells lose 0.5 dB per minute,
         * with the penalty capped at [AGE_DECAY_MAX_PENALTY_DB] so an extremely old
         * cell cannot be driven below plausibility while still staying selectable.
         *
         * HOTFIX: this must NOT clamp the level itself. The previous
         * `maxOf(medianSdb - 0.5·ageMinutes, CAP_DBM)` raised every real reading
         * (-60…-105 dBm) up to CAP_DBM (-4 dBm), so all cells tied and
         * [bestCell] picked arbitrarily.
         */
        fun decayedSdb(nowMs: Long): Double {
            val ageMinutes = ((nowMs - lastUpdatedMs).coerceAtLeast(0L)) / 60_000.0
            val penalty = minOf(AGE_DECAY_MAX_PENALTY_DB, 0.5 * ageMinutes)
            return medianSdb - penalty
        }
    }

    private val samples = mutableListOf<Sample>()

    /* ── v5.3 Section 5: 10 m grid cells ──────────────────────────────────── */

    /** Raw per-cell RSSI observations, kept so the median can be recomputed. */
    private val cellSamples = mutableMapOf<String, MutableList<Double>>()

    /** Cell centre (lat, lon) keyed by cell id. */
    private val cellCentre = mutableMapOf<String, Pair<Double, Double>>()

    /** Last update time of each cell, keyed by cell id. */
    private val cellUpdated = mutableMapOf<String, Long>()

    /** Monotonic insert order — used to prune the oldest cells. */
    private val cellOrder = mutableListOf<String>()

    var state: State = State.FLAT
        private set

    var deltaDb: Double? = null
        private set

    var prevMedianDb: Double? = null
        private set

    var currMedianDb: Double? = null
        private set

    /** Diagnostic: last mode that produced a state update — "DIST", "TIME", or "NONE". */
    var lastModeUsed: String = "NONE"
        private set

    /**
     * v5 P2 (§5 item 2): true when the last delta came from a window holding a
     * single sample, i.e. the sparse threshold [THRESHOLD_DB_SPARSE] was used.
     * Reported by [diagSummary] so a field log can tell a sparse APPROACH from
     * a dense one.
     */
    var sparse: Boolean = false
        private set

    /**
     * v5 P2 (§5 item 1): moment (ms) the DIST windows last failed to produce a
     * delta. The TIME fallback fires when `nowMs - distStarvedSinceMs >=
     * [HC_TIME_FALLBACK_MS]`. 0 — starvation has not been observed yet.
     */
    private var distStarvedSinceMs: Long = 0L

    /**
     * v5.1 (§3.4): true when the last DIST delta was suppressed by the
     * minimum-base gate ([HC_MIN_DELTA_BASE_M]). This is STARVATION, not a
     * computed FLAT: the flag lets the TIME fallback distinguish a window
     * that never filled from one that filled with noise. Reported for
     * diagnostics; never written from outside.
     */
    var minBaseStarved: Boolean = false
        private set

    /**
     * Feed a new sample. Only feed when hops == 0, sampleRejectReason == null, !accGateBlocked.
     *
     * @param nowMs Current time in milliseconds.
     * @param pathM Odometer total meters, or null when GNSS is unavailable/frozen.
     * @param sDb True signal level in dBm.
     */
    fun feed(nowMs: Long, pathM: Double?, sDb: Double) {
        samples.add(Sample(nowMs, pathM, sDb))

        // Pruning
        if (pathM != null) {
            samples.removeAll {
                it.pathM == null || it.pathM < pathM - 150.0 || nowMs - it.nowMs > 600_000L
            }
        } else {
            samples.removeAll { nowMs - it.nowMs > 120_000L }
        }

        updateState(nowMs, pathM)
    }

    /**
     * v5.3 Section 5: record one accepted direct packet into the 10 m grid.
     * GNSS-independent: when [lat]/[lon] are null (stale/absent own fix) the
     * observation is dropped, because a cell needs a position.
     *
     * @param nowMs Wall-clock time of the packet, ms.
     * @param lat Own latitude, or null when the fix is stale/absent.
     * @param lon Own longitude, or null when the fix is stale/absent.
     * @param sDb True signal level in dBm.
     */
    fun feedCell(nowMs: Long, lat: Double?, lon: Double?, sDb: Double) {
        val la = lat ?: return
        val lo = lon ?: return
        val id = cellId(la, lo)
        val bucket = cellSamples.getOrPut(id) { mutableListOf() }
        bucket.add(sDb)
        // Keep the cell history bounded — a long session walks the whole grid.
        while (bucket.size > CELL_MAX_SAMPLES) bucket.removeAt(0)
        // Centre is the FIRST observation of the cell; lastUpdatedMs is always fresh.
        if (!cellCentre.containsKey(id)) cellCentre[id] = la to lo
        cellUpdated[id] = nowMs
        if (!cellOrder.contains(id)) cellOrder.add(id)
        while (cellOrder.size > CELL_MAX_COUNT) {
            val oldest = cellOrder.removeAt(0)
            if (cellSamples.remove(oldest) != null) {
                cellCentre.remove(oldest)
                cellUpdated.remove(oldest)
            }
        }
    }

    /** Number of live grid cells — for diagnostics/UI. */
    val cellCount: Int get() = cellSamples.size

    /**
     * v5.3 Section 5: the best cell = highest age-decayed median, capped.
     * Cells older than [CELL_MAX_AGE_MS] (10 min, hard FOUND-latch age) are
     * excluded. null when the grid is empty.
     */
    fun bestCell(nowMs: Long): Cell? {
        var best: Cell? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for ((id, values) in cellSamples) {
            val centre = cellCentre[id] ?: continue
            val lastUpdated = cellUpdated[id] ?: continue
            if (nowMs - lastUpdated > CELL_MAX_AGE_MS) continue
            val cell = Cell(
                latCenter = centre.first,
                lonCenter = centre.second,
                medianSdb = median(values),
                n = values.size,
                lastUpdatedMs = lastUpdated,
            )
            val score = cell.decayedSdb(nowMs)
            if (score > bestScore) {
                bestScore = score
                best = cell
            }
        }
        return best
    }

    /**
     * v5.3 Section 5: median level of the cell containing [lat]/[lon], or null
     * when there is no data there. Used by the trend computation to compare the
     * current cell against the cell 20–40 m back along the path.
     */
    fun cellMedianAt(lat: Double, lon: Double): Double? {
        val values = cellSamples[cellId(lat, lon)] ?: return null
        if (values.isEmpty()) return null
        return median(values)
    }

    /**
     * v5.3 Section 5: median level of a cell 20–40 m BEHIND the current position
     * (along the reverse of [headingDeg]). Picks the candidate closest to the
     * middle of the band (30 m) that actually has data; null when none does.
     */
    fun prevCellMedian(lat: Double, lon: Double, headingDeg: Double?): Double? {
        val hd = headingDeg ?: return null
        val backBrg = (hd + 180.0) % 360.0
        var best: Double? = null
        var bestBandErr = Double.POSITIVE_INFINITY
        for (back in BACK_SEARCH_STEPS_M) {
            // Local ENU offset -> lat/lon (inverse of Geo.toENU flat-earth approx).
            val rad = Math.toRadians(backBrg)
            val northM = kotlin.math.cos(rad) * back
            val eastM = kotlin.math.sin(rad) * back
            val la = lat + northM / 110540.0
            val lo = lon + eastM / (111320.0 * kotlin.math.cos(Math.toRadians(lat)))
            val m = cellMedianAt(la, lo) ?: continue
            // Prefer the candidate closest to the middle of the 20–40 m band.
            val bandErr = kotlin.math.abs(back - 30.0)
            if (bandErr < bestBandErr) {
                bestBandErr = bandErr
                best = m
            }
        }
        return best
    }

    private fun updateState(nowMs: Long, pathM: Double?) {
        if (pathM != null) {
            // Distance Mode (primary)
            lastModeUsed = "DIST"
            if (updateStateDistance(pathM)) {
                /* v5 P2 (§5 item 1): DIST оздоровилась — маркер голодания
                   ОБЯЗАН обнулиться. Без этого устаревшая метка следующего
                   эпизода голодания давала бы TIME-фолбэк МГНОВЕННО (отсчёт
                   шёл бы от момента, который закончился давно), то есть
                   20-секундный порог терял бы смысл. */
                distStarvedSinceMs = 0L
                return
            }
            /* v5 P2 (§5 item 1): DIST-окна не дали Δ. Фиксируем начало
               голодания и, если оно длится ≥ HC_TIME_FALLBACK_MS, уходим в
               TIME-окна — даже при валидном pathM. */
            if (distStarvedSinceMs == 0L) distStarvedSinceMs = nowMs
            if (nowMs - distStarvedSinceMs >= HC_TIME_FALLBACK_MS) {
                lastModeUsed = "TIME"
                updateStateTime(nowMs)
            }
            return
        }
        // Time Mode (fallback): pathM == null — голодания нет по определению.
        distStarvedSinceMs = 0L
        lastModeUsed = "TIME"
        updateStateTime(nowMs)
    }

    /**
     * @return true — Δ вычислена (DIST-окна заполнены), вызывающий код
     *   завершён; false — окна голодают, нужно решение о TIME-фолбэке.
     */
    private fun updateStateDistance(pathM: Double): Boolean {
        val prevLo = pathM - 50.0
        val prevHi = pathM - 25.0
        val currLo = pathM - 25.0

        val prevSamples = samples.filter { s -> s.pathM != null && s.pathM >= prevLo && s.pathM < prevHi }
        val currSamples = samples.filter { s -> s.pathM != null && s.pathM >= currLo && s.pathM <= pathM }

        /* v5 P2 (§5 item 2): sparse-режим — по одному сэмплу на окно. Δ
           считается по THRESHOLD_DB_SPARSE; при пустом окне Δ нет вовсе. */
        if (prevSamples.isEmpty() || currSamples.isEmpty()) {
            clearDelta()
            return false
        }
        if (prevSamples.size < 2 || currSamples.size < 2) {
            applyDelta(
                median(prevSamples.map { it.sDb }),
                median(currSamples.map { it.sDb }),
                minOf(prevSamples.size, currSamples.size),
            )
            return true
        }

        val prevMed = median(prevSamples.map { it.sDb })
        val currMed = median(currSamples.map { it.sDb })
        /* v5.1 (§3.4): минимум БАЗЫ плотных DIST-окон — путь МЕЖДУ медианами
           окон обязан быть ≥ HC_MIN_DELTA_BASE_M (8 м). Δ уровня здесь НЕ
           гейтится намеренно: слабая Δ — ровно тот сигнал «цель рядом», что
           закреплён зелёными контрактами
           HotColdGuidanceTest.distanceWindowsTriggerApproach /
           stationaryPausePreservesDistanceState (Δ = 7 дБ → APPROACH) и
           HotColdStarvationTest.sparseThresholdIsHigherThanDense
           (Δ = 4 дБ → FLAT, не голодание). ANTIFLICK-гейт flip'а
           APPROACH↔RECEDE живёт в движке (v5.1 §3.6) — там, где принимается
           решение о стрелке, а не здесь, где считается Δ.
           Пустая база (< 8 м) — окно ГОЛОДАЮЩЕЕ (clearDelta/false):
           голодание честно запускает TIME-фолбэк через
           HC_TIME_FALLBACK_MS. Sparse-ветка выше НЕ тронута. */
        val prevPath = prevSamples.maxOf { it.pathM!! }
        val currPath = currSamples.minOf { it.pathM!! }
        if (currPath - prevPath < HC_MIN_DELTA_BASE_M) {
            clearDelta()
            minBaseStarved = true
            return false
        }
        minBaseStarved = false
        applyDelta(prevMed, currMed, minOf(prevSamples.size, currSamples.size))
        return true
    }

    private fun updateStateTime(nowMs: Long) {
        val prevStart = nowMs - 60_000L
        val prevEnd = nowMs - 30_000L
        val currStart = nowMs - 30_000L

        /* v5 P2 (§5 item 2): TIME-окна берут и сэмплы с pathM != null, когда
           трекер уже перешёл на TIME по голоданию DIST — иначе фолбэк всегда
           пуст (все сэмплы несут pathM) и дефект голодания не лечится. */
        val pool = if (lastModeUsed == "TIME") samples else samples.filter { it.pathM == null }
        val prevSamples = pool.filter { it.nowMs >= prevStart && it.nowMs < prevEnd }
        val currSamples = pool.filter { it.nowMs >= currStart && it.nowMs <= nowMs }

        if (prevSamples.isEmpty() || currSamples.isEmpty()) {
            clearDelta()
            return
        }
        applyDelta(
            median(prevSamples.map { it.sDb }),
            median(currSamples.map { it.sDb }),
            minOf(prevSamples.size, currSamples.size),
        )
    }

    /** Сброс Δ при голодании обоих окон (state не трогаем — см. §5 item 1). */
    private fun clearDelta() {
        state = State.FLAT
        deltaDb = null
        prevMedianDb = null
        currMedianDb = null
        sparse = false
    }

    /**
     * v5.3 Section 5: shared delta → state conversion with a sample-count aware
     * threshold: 3.5 dB when both sides have >= 2 samples, otherwise 5.0 dB.
     *
     * v5 P2 (§5 item 2): [sparse] фиксирует, что Δ получена по окну из одного
     * сэмпла (порог [THRESHOLD_DB_SPARSE]) — для диагностики в JSONL.
     */
    private fun applyDelta(prevMed: Double, currMed: Double, minSideN: Int) {
        prevMedianDb = prevMed
        currMedianDb = currMed
        val d = currMed - prevMed
        deltaDb = d
        sparse = minSideN < 2
        val threshold = if (minSideN >= 2) THRESHOLD_DB_DENSE else THRESHOLD_DB_SPARSE
        state = when {
            d >= threshold -> State.APPROACH
            d <= -threshold -> State.RECEDE
            else -> State.FLAT
        }
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    /**
     * v5.3 Section 5: ~10 m grid id. 0.00009° latitude ≈ 10 m; longitude is
     * scaled by cos(lat) so the cell stays roughly square away from the equator.
     */
    private fun cellId(lat: Double, lon: Double): String {
        val latStep = CELL_SIZE_DEG
        val lonStep = latStep / maxOf(0.01, kotlin.math.cos(Math.toRadians(lat)))
        val iy = Math.floor(lat / latStep).toLong()
        val ix = Math.floor(lon / lonStep).toLong()
        return "$ix:$iy"
    }

    fun reset() {
        samples.clear()
        state = State.FLAT
        deltaDb = null
        prevMedianDb = null
        currMedianDb = null
        lastModeUsed = "NONE"
        sparse = false
        distStarvedSinceMs = 0L
        minBaseStarved = false
        // v5.3 Section 5: cells are reset ONLY here (resetForNode / user Reset),
        // never on turns or stops.
        cellSamples.clear()
        cellCentre.clear()
        cellUpdated.clear()
        cellOrder.clear()
    }

    /** Diagnostic one-liner for session JSONL logging. */
    fun diagSummary(): String {
        val d = deltaDb?.let { "%.1f".format(it) } ?: "null"
        val prev = prevMedianDb?.let { "%.1f".format(it) } ?: "null"
        val curr = currMedianDb?.let { "%.1f".format(it) } ?: "null"
        /* v5 P2 (§5 item 2): sparse=true — Δ по окну из одного сэмпла.
           Флаг печатается ТОЛЬКО когда истинен, чтобы формат полевого лога
           для плотных окон не менялся (§1: writer-формат не меняем). */
        val sp = if (sparse) ";sparse=true" else ""
        return "${state.name};mode=$lastModeUsed;d=$d;prev=$prev;curr=$curr;cells=$cellCount$sp"
    }

    companion object {
        /** v5.3 Section 5: grid edge ≈ 10 m in latitude degrees. */
        const val CELL_SIZE_DEG = 0.00009

        /** v5.3 Section 5: cap for the age-decayed best-cell level, dBm. */
        const val CAP_DBM = -4.0

        /**
         * v5.3 HOTFIX: maximum age-decay penalty applied by
         * [Cell.decayedSdb], dB. The decay is 0.5 dB per minute but must never
         * exceed this, so a very old cell degrades without being flattened into
         * (or below) the saturation floor.
         */
        const val AGE_DECAY_MAX_PENALTY_DB = 4.0

        /** v5.3 Section 5: hard age limit for a cell to qualify (10 min). */
        const val CELL_MAX_AGE_MS = 600_000L

        /** Threshold when both windows are dense (>= 2 samples per side). */
        const val THRESHOLD_DB_DENSE = 3.5

        /** Threshold when either window is sparse. */
        const val THRESHOLD_DB_SPARSE = 5.0

        /**
         * v5 P2 (§5 item 1, §7): сколько мс DIST-окна обязаны голодать, прежде
         * чем трекер перейдёт на TIME-окна — ДАЖЕ при валидном `pathM`.
         *
         * Смысл порога: короткий ход (10 м) — это не голодание, а нормальное
         * состояние «окна ещё не заполнились»; 20 с без Δ — уже дефект, при
         * котором HOT_COLD молчит весь сеанс. Ровно это и чинит этап.
         */
        const val HC_TIME_FALLBACK_MS = 20_000L

        /**
         * v5 P2 (§5 item 3, §7): предельная точность GNSS, выше которой фикс
         * считается ПЛОХИМ — добавка в одометр пропускается, но DIST-режим,
         * окна и bestCell НЕ сбрасываются.
         */
        const val HC_MAX_ACC_M = 35.0

        /**
         * v5.1 (§3.4): минимальная база DIST-окон — путь МЕЖДУ медианами
         * окнов (path of curr − path of prev), м. Меньше — окно голодающим
         * (clearDelta/false → TIME-фолбэк через HC_TIME_FALLBACK_MS).
         */
        const val HC_MIN_DELTA_BASE_M = 8.0

        /** Per-cell observation history bound. */
        private const val CELL_MAX_SAMPLES = 64

        /** Live cell bound (a long walk covers the whole grid). */
        private const val CELL_MAX_COUNT = 2048

        /** Candidate distances (m) for the "cell 20–40 m back" trend lookup. */
        private val BACK_SEARCH_STEPS_M = doubleArrayOf(20.0, 25.0, 30.0, 35.0, 40.0)
    }
}