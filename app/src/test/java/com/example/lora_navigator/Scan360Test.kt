package com.example.lora_navigator

import com.example.loranav.core.Scan360
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

class Scan360Test {
    private val trueBrg = 100.0; private val depth = 12.0; private val base = -60.0
    private fun rssi(h: Double) = base - depth * (1 - cos(Math.toRadians(h - trueBrg))) / 2

    /**
     * Прогон под естественный темп пинга 12 с: на каждый целевой сектор —
     * heading + пакеты раз в 12 с + dwell-tick. Дwell/coarse-конфиг — как в
     * движке (42 с / 2 сэмпла), чтобы тест шёл по реальному пути закрытия.
     */
    private fun run(scan: Scan360): Scan360.Result {
        var t = 0L; scan.start(t)
        val targets = scan.cfg.subset ?: (0 until scan.binCount).toList()
        for (s in targets) {
            val c = s * scan.cfg.sectorDeg + scan.cfg.sectorDeg / 2
            scan.onHeading(t, c)
            // 4 пакета раз в 12 с: покрывает и minSamples=2, и minSamples=3
            for (k in 1..4) { t += 12_000; scan.onHeading(t, c); scan.onPacket(t, rssi(c)) }
            t += 5_000; scan.tick(t)
        }
        return scan.result ?: scan.finish()!!
    }

    private fun coarseCfg() = Scan360.Config(
        sectorDeg = 45.0, dwellMs = 42_000, sectorTimeoutMs = 50_000, minSamplesPerBin = 2,
    )

    @Test fun `coarse then refine narrows sigma`() {
        val coarse = run(Scan360(coarseCfg()))
        val refine = run(Scan360(Scan360.refineConfig(coarse, sectorDeg = 10.0)))
        assertTrue(coarse.gate == Scan360.Gate.HIGH)          // антипод+бока замерены
        assertTrue(refine.sigmaDeg < coarse.sigmaDeg)        // уточнение сужает σ
        assertTrue(ang(refine.bearingDeg, trueBrg) <= 10.0)
        assertTrue(ang(coarse.bearingDeg, trueBrg) <= 22.5)
    }

    @Test fun `median rejects single outlier`() {
        val scan = Scan360(coarseCfg())
        var t = 0L; scan.start(t)
        val c = 100.0  // ~пик
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))
        t += 12_000; scan.onPacket(t, -189.0)   // мусор: >8 дБ от медианы → отсев
        t += 12_000; scan.onPacket(t, rssi(c))
        t += 5_000; scan.tick(t)
        // медиана по бину пика не должна быть −189
        val r = scan.finish()
        assertNotNull(r)
        assertTrue(scan.rejectedCount >= 1)
    }

    @Test fun `saturated samples rejected and trigger abort zone`() {
        val cfg = coarseCfg().copy(saturateDb = -38.0)
        val scan = Scan360(cfg)
        var t = 0L; scan.start(t)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))     // обычный сэмпл
        t += 12_000; scan.onPacket(t, -8.0)        // насыщение — не в бин
        t += 12_000; scan.onPacket(t, -10.0)       // насыщение — не в бин
        assertTrue(scan.saturatedCount >= 2)
        assertTrue(scan.inSaturationZone)
        // бин содержит только валидный сэмпл
        assertEquals(Scan360.Phase.RUNNING, scan.phase)
    }

    @Test fun `duplicate packet id counted once`() {
        val scan = Scan360(coarseCfg())
        var t = 0L; scan.start(t)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c), packetId = 77)
        t += 12_000; scan.onPacket(t, rssi(c), packetId = 77)  // повтор того же пакета
        t += 12_000; scan.onPacket(t, rssi(c), packetId = 78)
        assertTrue(scan.rejectedCount >= 1)
    }

    @Test fun `stale packets abort scan instead of spinning sectors`() {
        val scan = Scan360(coarseCfg())
        var t = 0L; scan.start(t)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))
        // пакеты пропали: тик через 45 с после последнего пакета → abort
        t += 45_000; scan.onHeading(t, c)
        val prompt = scan.tick(t)
        assertNull(prompt)
        assertEquals(Scan360.Phase.IDLE, scan.phase)
        assertNotNull(scan.abortReason)
        assertTrue(scan.abortReason!!.contains("пакетов"))
    }

    @Test fun `short sector with underfill is noData not abort`() {
        val scan = Scan360(coarseCfg())
        var t = 0L; scan.start(t)
        val targets = (0 until scan.binCount).toList()
        for ((idx, s) in targets.withIndex()) {
            val c = s * scan.cfg.sectorDeg + scan.cfg.sectorDeg / 2
            scan.onHeading(t, c)
            if (idx == 0) {
                // первый сектор: всего 1 пакет (недобор minSamples=2)
                t += 12_000; scan.onHeading(t, c); scan.onPacket(t, rssi(c))
            } else {
                for (k in 1..4) { t += 12_000; scan.onHeading(t, c); scan.onPacket(t, rssi(c)) }
            }
            t += 5_000; scan.tick(t)
        }
        val r = scan.result ?: scan.finish()!!
        assertTrue(r.noDataSectors.contains(0))
    }

    @Test fun `gate needs full circle for antipode`() {
        // половинный круг: антипод не замерен → не HIGH
        val half = Scan360(coarseCfg().copy(subset = (0 until 4).toList()))
        val r = run(half)
        assertTrue(r.gate != Scan360.Gate.HIGH)
    }

    private fun ang(a: Double, b: Double): Double {
        val d = kotlin.math.abs(a - b) % 360; return if (d > 180) 360 - d else d
    }
}