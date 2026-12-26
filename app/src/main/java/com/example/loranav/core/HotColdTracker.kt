package com.example.loranav.core

/**
 * Block C: Hot/Cold tracker — определяет приближение/удаление по изменению
 * уровня сигнала на двух окнах пути по 25 м.
 *
 * Логика:
 *  - prev window = [pathM - 50, pathM - 25)
 *  - curr window = [pathM - 25, pathM]
 *  - если в обоих окнах >= 2 сэмплов: вычисляем медианы, deltaDb = currMedian - prevMedian
 *  - state = APPROACH if deltaDb >= 3.0, RECEDE if deltaDb <= -3.0, else FLAT
 */
class HotColdTracker {

    enum class State { APPROACH, RECEDE, FLAT }

    private data class Sample(val nowMs: Long, val sDb: Double)

    private val samples = mutableListOf<Sample>()

    var state: State = State.FLAT
        private set

    var deltaDb: Double? = null
        private set

    var prevMedianDb: Double? = null
        private set

    var currMedianDb: Double? = null
        private set

    /**
     * Feed a new sample. Only feed when hops == 0, sampleRejectReason == null, !accGateBlocked.
     */
    fun feed(nowMs: Long, sDb: Double) {
        samples.add(Sample(nowMs, sDb))
        // Keep only last 120s of samples
        val cutoff = nowMs - 120_000L
        samples.removeAll { it.nowMs < cutoff }

        updateState(nowMs)
    }

    private fun updateState(nowMs: Long) {
        if (samples.size < 4) {
            state = State.FLAT
            deltaDb = null
            prevMedianDb = null
            currMedianDb = null
            return
        }

        val prevStart = nowMs - 60_000L
        val prevEnd = nowMs - 30_000L
        val currStart = nowMs - 30_000L

        val prevSamples = samples.filter { it.nowMs >= prevStart && it.nowMs < prevEnd }
        val currSamples = samples.filter { it.nowMs >= currStart && it.nowMs <= nowMs }

        if (prevSamples.size < 2 || currSamples.size < 2) {
            state = State.FLAT
            deltaDb = null
            prevMedianDb = null
            currMedianDb = null
            return
        }

        val prevMed = prevSamples.map { it.sDb }.sorted()[prevSamples.size / 2]
        val currMed = currSamples.map { it.sDb }.sorted()[currSamples.size / 2]

        prevMedianDb = prevMed
        currMedianDb = currMed
        deltaDb = currMed - prevMed

        state = when {
            deltaDb!! >= 3.0 -> State.APPROACH
            deltaDb!! <= -3.0 -> State.RECEDE
            else -> State.FLAT
        }
    }

    fun reset() {
        samples.clear()
        state = State.FLAT
        deltaDb = null
        prevMedianDb = null
        currMedianDb = null
    }
}