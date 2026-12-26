package com.example.loranav.core

/**
 * Block C: Hot/Cold tracker — hybrid displacement-first tracker with strict
 * time-window fallback when GNSS is unavailable/frozen.
 *
 * **Distance Mode (primary):** Triggered ONLY when `pathM` != null.
 *  - prev window = [pathM - 50, pathM - 25)
 *  - curr window = [pathM - 25, pathM]
 *  - Filter samples strictly where `sample.pathM != null`.
 *  - If BOTH windows have >= 2 samples: deltaDb = currMedian - prevMedian.
 *  - If windows lack samples (e.g. user walked only 10m): FLAT, deltaDb = null.
 *    **DO NOT FALL BACK TO TIME MODE HERE.**
 *
 * **Time Mode (fallback):** Triggered ONLY when `pathM == null` (GNSS unavailable/frozen).
 *  - prev window = [nowMs - 60_000, nowMs - 30_000)
 *  - curr window = [nowMs - 30_000, nowMs]
 *  - Filter samples strictly where `sample.pathM == null`.
 *  - Require >= 2 samples each.
 *
 * State: APPROACH if deltaDb >= 3.0, RECEDE if deltaDb <= -3.0, else FLAT.
 */
class HotColdTracker {

    enum class State { APPROACH, RECEDE, FLAT }

    data class Sample(val nowMs: Long, val pathM: Double?, val sDb: Double)

    private val samples = mutableListOf<Sample>()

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

    private fun updateState(nowMs: Long, pathM: Double?) {
        if (pathM != null) {
            // Distance Mode (primary)
            lastModeUsed = "DIST"
            updateStateDistance(pathM)
        } else {
            // Time Mode (fallback)
            lastModeUsed = "TIME"
            updateStateTime(nowMs)
        }
    }

    private fun updateStateDistance(pathM: Double) {
        val prevLo = pathM - 50.0
        val prevHi = pathM - 25.0
        val currLo = pathM - 25.0

        val prevSamples = samples.filter { s -> s.pathM != null && s.pathM >= prevLo && s.pathM < prevHi }
        val currSamples = samples.filter { s -> s.pathM != null && s.pathM >= currLo && s.pathM <= pathM }

        if (prevSamples.size < 2 || currSamples.size < 2) {
            state = State.FLAT
            deltaDb = null
            prevMedianDb = null
            currMedianDb = null
            return
        }

        val prevMed = median(prevSamples.map { it.sDb })
        val currMed = median(currSamples.map { it.sDb })

        prevMedianDb = prevMed
        currMedianDb = currMed
        deltaDb = currMed - prevMed

        state = when {
            deltaDb!! >= 3.0 -> State.APPROACH
            deltaDb!! <= -3.0 -> State.RECEDE
            else -> State.FLAT
        }
    }

    private fun updateStateTime(nowMs: Long) {
        val prevStart = nowMs - 60_000L
        val prevEnd = nowMs - 30_000L
        val currStart = nowMs - 30_000L

        val prevSamples = samples.filter { it.pathM == null && it.nowMs >= prevStart && it.nowMs < prevEnd }
        val currSamples = samples.filter { it.pathM == null && it.nowMs >= currStart && it.nowMs <= nowMs }

        if (prevSamples.size < 2 || currSamples.size < 2) {
            state = State.FLAT
            deltaDb = null
            prevMedianDb = null
            currMedianDb = null
            return
        }

        val prevMed = median(prevSamples.map { it.sDb })
        val currMed = median(currSamples.map { it.sDb })

        prevMedianDb = prevMed
        currMedianDb = currMed
        deltaDb = currMed - prevMed

        state = when {
            deltaDb!! >= 3.0 -> State.APPROACH
            deltaDb!! <= -3.0 -> State.RECEDE
            else -> State.FLAT
        }
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    fun reset() {
        samples.clear()
        state = State.FLAT
        deltaDb = null
        prevMedianDb = null
        currMedianDb = null
        lastModeUsed = "NONE"
    }

    /** Diagnostic one-liner for session JSONL logging. */
    fun diagSummary(): String {
        val d = deltaDb?.let { "%.1f".format(it) } ?: "null"
        val prev = prevMedianDb?.let { "%.1f".format(it) } ?: "null"
        val curr = currMedianDb?.let { "%.1f".format(it) } ?: "null"
        return "${state.name};mode=$lastModeUsed;d=$d;prev=$prev;curr=$curr"
    }
}