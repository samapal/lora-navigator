package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Секторный скан «тело-экран», управляемый ВРЕМЕНЕМ (dwell), не пакетами.
 * Пакет только кладёт замер в бин (атрибуция по heading в момент приёма);
 * переход сектора — по dwell+наполнению либо таймауту (не виснет).
 *
 * Два прогона без переписывания автомата:
 *   COARSE = Config(sectorDeg=45, subset=null, minSamplesPerBin=2)  // полный круг
 *   REFINE = refineConfig(coarseResult, sectorDeg=10, minSamplesPerBin=3)
 *
 * Робастность (из разбора полевого провала):
 *  - [Config.saturateDb]: сэмпл выше порога насыщения НЕ кладётся в бин и
 *    считается насыщением — [saturatedCount]. Скан в зоне насыщения физически
 *    не работает (плоская диаграмма): движок по saturatedCount>=2 делает abort.
 *  - Робастный отсев: сэмпл, отклоняющийся от бегущей медианы бина более чем
 *    на [Config.outlierDb], игнорируется (fading/burst-мусор).
 *  - Дедуп по packetId: burst «position+routing-ack+nodeinfo» в одну секунду
 *    даёт один сэмпл в бин, а не три.
 *  - Таймаут без пакетов (lastPacketMs старше [Config.stalePacketMs]) — abort
 *    скана, а не молоть пустые сектора; таймаут с недобором — noData-сектор.
 *
 * Gate: HIGH = (пик−антипод ≥ 8) И (пик−БОКА ±90° ≥ 3).
 * Бока именно ±90°, НЕ ±15°: тело-экран — широкая косинусная диаграмма,
 * контраст пик−сосед(±15°) ≈ 0.2 дБ и порог 3 дБ там недостижим.
 */
class Scan360(val cfg: Config = Config()) {

    data class Config(
        val sectorDeg: Double = 15.0,
        val subset: List<Int>? = null,          // null = полный круг
        val minSamplesPerBin: Int = 3,
        /** Дwell под естественный темп пинга 12 с: ≥3 пакета с запасом на пропуск. */
        val dwellMs: Long = 42_000,
        /** Не закрывать сектор раньше, чем можно набрать minSamples при пинге 12 с. */
        val sectorTimeoutMs: Long = 50_000,
        /** Сэмпл старше этой давности = «пакеты маяка пропали» → abort, не таймаут. */
        val stalePacketMs: Long = 40_000,
        /** Насыщение приёмника: выше порога сэмпл недостоверен (плоская диаграмма). */
        val saturateDb: Double = Double.NaN,
        /** Отклонение от бегущей медианы бина, дБ — за это считаем выбросом. */
        val outlierDb: Double = 8.0,
        val gateAntipodeDb: Double = 8.0,
        val gateNeighborDb: Double = 3.0,
    ) {
        /** NaN-порог saturateDb трактуем как «гейт насыщения выключен». */
        val saturationEnabled: Boolean get() = !saturateDb.isNaN()
    }

    enum class Phase { IDLE, RUNNING, DONE }
    enum class Gate { HIGH, MEDIUM, LOW }
    data class Prompt(val sector: Int, val targetDeg: Double, val dwellLeftMs: Long, val note: String)
    data class Result(
        val bearingDeg: Double, val gate: Gate, val confidence: Double, val sigmaDeg: Double,
        val peakAntipodeDb: Double?, val peakNeighborDb: Double?,
        val filledBins: Int, val noDataSectors: List<Int>, val sectorDeg: Double,
    )

    val binCount = (360.0 / cfg.sectorDeg).roundToInt()
    private val targets = cfg.subset ?: (0 until binCount).toList()

    var phase = Phase.IDLE; private set
    var result: Result? = null; private set

    /** Причина abort (насыщение / пропали пакеты) — читает движок для advice. */
    var abortReason: String? = null; private set

    /** Сколько сэмплов отсеяно как насыщение (для гейта abort в движке). */
    var saturatedCount = 0; private set

    /** Сколько сэмплов отсеяно как выбросы/дубли — диагностика в UI. */
    var rejectedCount = 0; private set

    private val samples = Array(binCount) { mutableListOf<Double>() }
    private val visited = BooleanArray(binCount)
    private val sectorNoData = mutableListOf<Int>()
    private var ti = 0                                   // индекс в targets
    private var sectorStart = 0L; private var dwellStart: Long? = null
    private var lastHeadingMs = 0L; private var lastPacketMs = 0L
    private val ring = ArrayDeque<Pair<Long, Double>>()
    /** packetId последнего принятого пакета — дедуп burst-повторов. */
    private var lastPacketId: Int? = null

    fun start(nowMs: Long) {
        phase = Phase.RUNNING; result = null
        abortReason = null; saturatedCount = 0; rejectedCount = 0
        samples.forEach { it.clear() }; visited.fill(false)
        sectorNoData.clear()
        ti = 0; sectorStart = nowMs; dwellStart = null
        ring.clear(); lastHeadingMs = nowMs; lastPacketMs = nowMs
        lastPacketId = null
    }
    fun cancel() { phase = Phase.IDLE; result = null; abortReason = null }
    fun filledBins(): Int = samples.count { it.isNotEmpty() }

    /** Насыщение в зоне текущего прогона: гейт abort для движка. */
    val inSaturationZone: Boolean get() = cfg.saturationEnabled && saturatedCount >= 2

    /** Завершить скан abort-ом (насыщение/пропали пакеты): результат не считается. */
    fun abort(reason: String) {
        if (phase != Phase.RUNNING) return
        phase = Phase.IDLE; result = null; abortReason = reason
    }

    fun onHeading(tsMs: Long, deg: Double) {
        lastHeadingMs = tsMs
        ring.addLast(tsMs to deg); while (ring.size > 400) ring.removeFirst()
    }

    /**
     * @param packetId id меш-пакета (дедуп burst-повторов: один пакет = один сэмпл);
     *        null — дедуп отключён (тесты/legacy).
     */
    fun onPacket(rxTimeMs: Long, sDb: Double, packetId: Int? = null) {
        if (phase != Phase.RUNNING) return
        // Дедуп: повторный проход одного и того же пакета (SDK/routing-ack) —
        // не новый замер, а тот же самый.
        if (packetId != null && packetId == lastPacketId) { rejectedCount++; return }
        lastPacketId = packetId
        lastPacketMs = rxTimeMs
        // Насыщение: замер недостоверен (плоская диаграмма, прыжки ±10 дБ).
        // Не кладём в бин; движок по saturatedCount>=2 отказывается от скана.
        if (cfg.saturationEnabled && sDb >= cfg.saturateDb) { saturatedCount++; return }
        val h = headingAt(rxTimeMs) ?: return
        val bin = binOf(h)
        // Робастный отсев: внутри сектора (dwell) истинный уровень ~постоянен,
        // поэтому отклонение от бегущей медианы > outlierDb — fading/мусор.
        val cur = samples[bin]
        if (cur.isNotEmpty()) {
            val med = median(cur)
            if (abs(sDb - med) > cfg.outlierDb) { rejectedCount++; return }
        }
        cur.add(sDb)
    }

    fun tick(nowMs: Long): Prompt? {
        if (phase != Phase.RUNNING) return null
        // Таймаут БЕЗ пакетов: маяк молчит дольше stalePacketMs — скан без пакетов
        // бессмыслен, abort с честной причиной (не крутим пустые сектора).
        if (lastPacketMs != 0L && nowMs - lastPacketMs > cfg.stalePacketMs) {
            abort("нет пакетов маяка ${nowMs - lastPacketMs} мс — проверьте выбор узла/пинг")
            return null
        }
        val note = when {
            nowMs - lastHeadingMs > 2_000 -> "КОМПАС МОЛЧИТ — проверьте датчик/экран"
            nowMs - lastPacketMs > 24_000 -> "НЕТ ПАКЕТОВ МАЯКА — проверьте выбор/пинг"
            else -> ""
        }
        val cur = targets[ti]
        val center = cur * cfg.sectorDeg + cfg.sectorDeg / 2
        val h = headingAt(nowMs)
        val inSector = h != null && angDist(h, center) <= cfg.sectorDeg / 2
        if (inSector && dwellStart == null) dwellStart = nowMs
        if (!inSector) dwellStart = null
        val satisfied = samples[cur].size >= cfg.minSamplesPerBin
        val dwellDone = dwellStart != null && nowMs - dwellStart!! >= cfg.dwellMs
        val timeout = nowMs - sectorStart >= cfg.sectorTimeoutMs
        if ((dwellDone && satisfied) || timeout) {
            visited[cur] = true
            // Недобор (0–minSamples−1): помечаем noData и идём дальше, не роняя скан.
            if (samples[cur].size < cfg.minSamplesPerBin) sectorNoData += cur
            val next = targets.indexOfFirst { !visited[it] }
            if (next < 0) { finish(); return null }
            ti = next; sectorStart = nowMs; dwellStart = null
        }
        val left = if (dwellStart != null) (cfg.dwellMs - (nowMs - dwellStart!!)).coerceAtLeast(0) else cfg.dwellMs
        return Prompt(cur, center, left, note)
    }

    fun finish(): Result? {
        val med = DoubleArray(binCount) { Double.NaN }
        for (i in 0 until binCount) if (samples[i].isNotEmpty()) med[i] = median(samples[i])
        var peak = -1; var pv = Double.NEGATIVE_INFINITY
        for (i in targets) if (!med[i].isNaN() && med[i] > pv) { pv = med[i]; peak = i }
        if (peak < 0) { phase = Phase.IDLE; return null }

        val anti = (peak + binCount / 2) % binCount
        val sideA = (peak + binCount / 4) % binCount
        val sideB = (peak + 3 * binCount / 4) % binCount
        val antiV = med[anti].takeIf { !it.isNaN() }
        val sides = listOfNotNull(med[sideA].takeIf { !it.isNaN() }, med[sideB].takeIf { !it.isNaN() })
        val peakAnti = antiV?.let { pv - it }
        val peakNeigh = sides.takeIf { it.isNotEmpty() }?.let { pv - it.average() }

        val okA = peakAnti != null && peakAnti >= cfg.gateAntipodeDb
        val okN = peakNeigh != null && peakNeigh >= cfg.gateNeighborDb
        val gate = when { okA && okN -> Gate.HIGH; okA || okN -> Gate.MEDIUM; else -> Gate.LOW }
        val conf = when (gate) { Gate.HIGH -> 0.85; Gate.MEDIUM -> 0.55; Gate.LOW -> 0.25 }

        // суб-бинный пеленг: взвешенный круговой центроид пика и соседей
        var se = 0.0; var sn = 0.0
        for (d in -1..1) {
            val i = (peak + d + binCount) % binCount
            if (med[i].isNaN()) continue
            val w = (med[i] - (pv - 6.0)).coerceAtLeast(0.0)
            val a = Math.toRadians(i * cfg.sectorDeg + cfg.sectorDeg / 2)
            se += w * sin(a); sn += w * cos(a)
        }
        val bearing = (Math.toDegrees(atan2(se, sn)) + 360.0) % 360.0
        val sigma = (cfg.sectorDeg / sqrt(12.0)) / conf.coerceIn(0.3, 1.0)

        result = Result(bearing, gate, conf, sigma, peakAnti, peakNeigh,
                        filledBins(), sectorNoData.toList(), cfg.sectorDeg)
        phase = Phase.DONE
        return result
    }

    private fun binOf(h: Double): Int = (h / cfg.sectorDeg).toInt().mod(binCount)
    private fun median(v: List<Double>): Double {
        val s = v.sorted(); val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }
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
         * REFINE-прогон: узкие сектора подмножеством ±halfWidth вокруг coarse-пика.
         * minSamples=3 (у refine дwell короче относительно темпа пинга — нужен
         * третий пакет для медианы).
         */
        fun refineConfig(coarse: Result, sectorDeg: Double = 10.0, halfWidthDeg: Double = 45.0,
                         base: Config = Config()): Config {
            val n = (360.0 / sectorDeg).roundToInt()
            val subset = (0 until n).filter {
                val c = it * sectorDeg + sectorDeg / 2
                val d = abs(c - coarse.bearingDeg) % 360
                (if (d > 180) 360 - d else d) <= halfWidthDeg
            }
            return base.copy(sectorDeg = sectorDeg, subset = subset, minSamplesPerBin = 3)
        }
    }
}