package com.example.lora_navigator

import com.example.loranav.core.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.3 Section 10: replay-harness tests.
 *
 * The harness exists because session-20261226-190542 failed in the field with
 * `own_fix_max_gap_s = 3623` and nothing in the log said the GPS was dead.
 * These tests pin the metric definition and the GPS_DEAD flag.
 */
class SessionReplayTest {

    /** One packet line; [lat]/[lon] present means the engine had an own fix. */
    private fun packetLine(
        tMs: Long,
        withFix: Boolean = true,
        lat: Double = 55.0,
        lon: Double = 37.0,
        hotCold: String? = null,
        mode: String? = "COLD",
    ): String {
        val sb = StringBuilder("{\"t\":").append(tMs)
        sb.append(",\"nodeNum\":3156249037")
        sb.append(",\"rssi\":-95")
        if (withFix) {
            sb.append(",\"lat\":").append(lat)
            sb.append(",\"lon\":").append(lon)
        }
        if (mode != null) sb.append(",\"mode\":\"").append(mode).append('"')
        if (hotCold != null) sb.append(",\"hotCold\":\"").append(hotCold).append('"')
        sb.append('}')
        return sb.toString()
    }

    @Test
    fun `empty log yields no fixes and no packets`() {
        val r = SessionReplay.replay("")
        assertEquals(0, r.packetCount)
        assertNull(r.ownFixMaxGapS)
        assertFalse(r.gpsDead)
        assertFalse(r.hotColdTimeMode)
    }

    /**
     * The field-failure signature: packets every ~12 s, but the own fix stops
     * arriving. The gap must be measured and flagged dead.
     */
    @Test
    fun `packets with a 3600 s fix gap are flagged GPS_DEAD`() {
        val lines = ArrayList<String>()
        // 5 fixes in the first 60 s, then a long dead stretch with live packets.
        for (i in 0 until 5) lines += packetLine(tMs = 1_000_000L + i * 12_000L)
        val deadStart = 1_060_000L
        // Packets keep arriving for an hour with no lat/lon at all.
        for (i in 0 until 300) {
            lines += packetLine(tMs = deadStart + i * 12_000L, withFix = false)
        }
        val r = SessionReplay.replay(lines.joinToString("\n"))

        assertTrue("packets must be counted", r.packetCount > 300)
        val gap = r.ownFixMaxGapS
        assertTrue(
            "expected a gap over 3500 s, got $gap",
            gap != null && gap > 3500L,
        )
        assertTrue("GPS must be flagged dead", r.gpsDead)
    }

    /** A healthy session: fixes keep coming, gap stays small, not dead. */
    @Test
    fun `healthy session is not flagged dead`() {
        val lines = (0 until 50).map { packetLine(tMs = 1_000_000L + it * 12_000L) }
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertEquals(50, r.packetCount)
        // Packets are 12 s apart, so the fix-to-fix gap is exactly 12 s.
        assertEquals("gap must equal the 12 s ping period", 12L, r.ownFixMaxGapS)
        assertFalse(r.gpsDead)
    }

    /**
     * No fix at all, but the session lasted longer than the threshold: the
     * subscription never came up — still dead.
     */
    @Test
    fun `session without any fix but long enough is dead`() {
        val lines = (0 until 20).map { packetLine(tMs = 1_000_000L + it * 12_000L, withFix = false) }
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertNull(r.ownFixMaxGapS)
        assertTrue("long fix-less session must be dead", r.gpsDead)
    }

    /** A short fix-less session is not yet dead — the first fix may just be late. */
    @Test
    fun `short fix-less session is not dead`() {
        val lines = (0 until 5).map { packetLine(tMs = 1_000_000L + it * 12_000L, withFix = false) }
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertFalse(r.gpsDead)
    }

    /** The NEW expected behaviour for a GPS-dead session: TIME-mode windows. */
    @Test
    fun `TIME mode hotcold line is detected`() {
        val lines = listOf(
            packetLine(tMs = 1_000_000L, withFix = false, hotCold = "FLAT;mode=TIME;d=null;prev=null;curr=null;cells=0"),
            packetLine(tMs = 1_012_000L, withFix = false, hotCold = "FLAT;mode=TIME;d=null;prev=null;curr=null;cells=0"),
        )
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertTrue(r.hotColdTimeMode)
    }

    /** DIST-mode sessions must NOT report the TIME fallback. */
    @Test
    fun `DIST mode hotcold line is not TIME`() {
        val lines = listOf(
            packetLine(tMs = 1_000_000L, hotCold = "APPROACH;mode=DIST;d=4.1;prev=-100;curr=-96;cells=12"),
        )
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertFalse(r.hotColdTimeMode)
    }

    /** Distinct modes are collected in first-seen order. */
    @Test
    fun `modes are collected in order`() {
        val lines = listOf(
            packetLine(tMs = 1_000_000L, mode = "COLD"),
            packetLine(tMs = 1_012_000L, mode = "GO_TO"),
            packetLine(tMs = 1_024_000L, mode = "COLD"),
        )
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertEquals(listOf("COLD", "GO_TO"), r.modes)
    }

    /** A map-snapshot line carries the fix age and must not be counted as a packet. */
    @Test
    fun `map-snapshot events are not packets`() {
        val snap = "{\"t\":1000000,\"event\":\"map-snapshot\",\"mapSnapshot\":\"plotApprox=55,37;own=55,37,age=3s\"}"
        val r = SessionReplay.replay(listOf(snap, packetLine(tMs = 1_012_000L)).joinToString("\n"))
        assertEquals(1, r.packetCount)
    }

    /** summary() must mention the gap metric by name (it is the field-facing number). */
    @Test
    fun `summary contains the gap metric name`() {
        val lines = (0 until 5).map { packetLine(tMs = 1_000_000L + it * 12_000L) }
        val s = SessionReplay.replay(lines.joinToString("\n")).summary()
        assertTrue("summary must contain own_fix_max_gap_s, got: $s", s.contains("own_fix_max_gap_s="))
        assertTrue(s.contains("gpsDead="))
    }
}