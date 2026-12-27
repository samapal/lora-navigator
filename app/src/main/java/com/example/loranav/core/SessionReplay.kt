package com.example.loranav.core

/**
 * v5.3 Section 10: offline replay harness for recorded session JSONL files
 * (filesDir/logs/session-<ts>.jsonl, see [SessionLog]).
 *
 * Purpose: turn a field failure into a number. Session-20261226-190542 ran for
 * over an hour with `own_fix_max_gap_s = 3623` — the GPS subscription died
 * early and nothing in the log said so. This harness computes exactly that
 * metric (plus the flags needed to explain it) from the same lines the field
 * build already writes, so a regression is caught without re-running the field
 * test.
 *
 * The harness is a pure function of the log text: no Android dependencies, no
 * engine mutation, JVM-testable.
 *
 * Metrics:
 *  - [ownFixMaxGapS]: longest gap between consecutive own fixes while the
 *    beacon kept transmitting (seconds). The 3623 s figure from the failed run.
 *  - [packetCount] / [firstPacketMs] / [lastPacketMs]: basic session shape.
 *  - [gpsDead]: true when packets kept arriving but no own fix came for more
 *    than [GPS_DEAD_GAP_S] (120 s). This is the field-failure signature: the
 *    radio was healthy while positioning was dead.
 *  - [hotColdTimeMode]: true when the HotCold diagnostic line reports
 *    `mode=TIME` at least once — i.e. the tracker fell back to time windows
 *    because the odometer baseline was unavailable (the NEW expected behaviour
 *    for a GPS-dead session, versus the OLD build which fed nothing at all).
 */
object SessionReplay {

    /**
     * v5.3 Section 10: gap threshold (seconds) above which a session with live
     * packets but no own fixes is flagged [gpsDead]. 120 s ≈ 10 missed pings.
     */
    const val GPS_DEAD_GAP_S = 120L

    /** Result of replaying one session file. */
    data class Report(
        /** Longest own-fix gap in seconds, or null when fewer than 2 fixes. */
        val ownFixMaxGapS: Long?,
        /** Beacon packets (event != "map-snapshot" and no event key). */
        val packetCount: Int,
        val firstPacketMs: Long?,
        val lastPacketMs: Long?,
        /** true when packets arrived but fixes were absent for > [GPS_DEAD_GAP_S]. */
        val gpsDead: Boolean,
        /** true when the HotCold line reported TIME mode at least once. */
        val hotColdTimeMode: Boolean,
        /** Distinct `mode=` values seen, in first-seen order. */
        val modes: List<String>,
    ) {
        /** One-line summary for logcat / test failure messages. */
        fun summary(): String = buildString {
            append("own_fix_max_gap_s=").append(ownFixMaxGapS ?: "null")
            append(";packets=").append(packetCount)
            append(";gpsDead=").append(gpsDead)
            append(";hotColdTimeMode=").append(hotColdTimeMode)
            append(";modes=").append(modes)
        }
    }

    /**
     * Replay a session file's contents.
     *
     * @param jsonl full file content (one JSON object per line).
     */
    fun replay(jsonl: String): Report {
        var packetCount = 0
        var firstPacketMs: Long? = null
        var lastPacketMs: Long? = null
        var lastFixMs: Long? = null
        var maxGapS = 0L
        var hotColdTimeMode = false
        val modes = ArrayList<String>(5)

        for (rawLine in jsonl.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val t = readLong(line, "t") ?: continue
            val event = readString(line, "event")

            if (event != null) {
                // Non-packet record: map-snapshot / link-lost / scan-done.
                if (event == "map-snapshot") {
                    val snap = readString(line, "mapSnapshot")
                    if (snap != null && snap.contains("own=") && !snap.contains("own=null")) {
                        // The snapshot carries its own age; the line time IS the fix time.
                        maxGapS = maxGapS.coerceAtLeast(gapS(lastFixMs, t))
                        lastFixMs = t
                    }
                }
                continue
            }

            // Beacon packet line.
            packetCount++
            if (firstPacketMs == null) firstPacketMs = t
            lastPacketMs = t

            // Own fix evidence on a packet: lat/lon are only written when own != null.
            if (readDouble(line, "lat") != null && readDouble(line, "lon") != null) {
                maxGapS = maxGapS.coerceAtLeast(gapS(lastFixMs, t))
                lastFixMs = t
            }

            // HotCold diagnostic: "STATE;mode=MODE;d=…;cells=N".
            val hc = readString(line, "hotCold")
            if (hc != null && hc.contains("mode=TIME")) hotColdTimeMode = true

            readString(line, "mode")?.let { if (it !in modes) modes += it }
        }

        /* v5.3 Section 10: the gap must also be measured from the LAST fix to the
           end of the packet stream. A session whose GPS dies halfway looks
           perfectly healthy if only fix-to-fix gaps are counted — that is exactly
           the session-20261226-190542 shape (fixes stop, packets continue). */
        val trailingGapS = if (lastFixMs != null && lastPacketMs != null) {
            ((lastPacketMs - lastFixMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val maxGap: Long? = if (lastFixMs == null) null else maxOf(maxGapS, trailingGapS)
        val gpsDead = computeGpsDead(
            lastFixMs = lastFixMs,
            lastPacketMs = lastPacketMs,
            firstPacketMs = firstPacketMs,
            maxGapS = maxGap,
        )
        return Report(
            ownFixMaxGapS = maxGap,
            packetCount = packetCount,
            firstPacketMs = firstPacketMs,
            lastPacketMs = lastPacketMs,
            gpsDead = gpsDead,
            hotColdTimeMode = hotColdTimeMode,
            modes = modes,
        )
    }

    /**
     * v5.3 Section 10: GPS_DEAD = packets were arriving (the radio was alive)
     * but the longest own-fix gap exceeded [GPS_DEAD_GAP_S].
     *
     * A session that never had a fix at all is also dead, provided it lasted
     * longer than the threshold — that is the "subscription never came up" case.
     */
    private fun computeGpsDead(
        lastFixMs: Long?,
        lastPacketMs: Long?,
        firstPacketMs: Long?,
        maxGapS: Long?,
    ): Boolean {
        val packetsAlive = lastPacketMs != null && firstPacketMs != null &&
            lastPacketMs > firstPacketMs
        if (maxGapS != null && maxGapS > GPS_DEAD_GAP_S) return true
        if (lastFixMs == null && packetsAlive) {
            val lp = lastPacketMs ?: return false
            val fp = firstPacketMs ?: return false
            return (lp - fp) / 1000L > GPS_DEAD_GAP_S
        }
        return false
    }

    private fun gapS(prev: Long?, now: Long): Long =
        if (prev == null) 0L else ((now - prev) / 1000L).coerceAtLeast(0L)

    // ── Minimal JSON field readers ──────────────────────────────────────────
    // Hand-rolled on purpose: org.json is stubbed on the JVM unit-test classpath
    // (see SessionLog KDoc), so the same limitation applies here.

    private fun readLong(json: String, key: String): Long? =
        readNumber(json, key)?.toLong()

    private fun readDouble(json: String, key: String): Double? = readNumber(json, key)

    private fun readNumber(json: String, key: String): Double? {
        val idx = findKey(json, key) ?: return null
        var i = idx
        while (i < json.length && (json[i] == ' ' || json[i] == ':')) i++
        val start = i
        if (i >= json.length) return null
        if (json[i] == '-' || json[i] == '+') i++
        var digits = 0
        while (i < json.length && (json[i].isDigit() || json[i] == '.' ||
                json[i] == 'e' || json[i] == 'E' || json[i] == '-' || json[i] == '+')
        ) {
            if (json[i].isDigit()) digits++
            i++
        }
        if (digits == 0) return null
        return json.substring(start, i).toDoubleOrNull()
    }

    private fun readString(json: String, key: String): String? {
        val idx = findKey(json, key) ?: return null
        var i = idx
        while (i < json.length && (json[i] == ' ' || json[i] == ':')) i++
        if (i >= json.length || json[i] != '"') return null
        i++
        val sb = StringBuilder()
        while (i < json.length && json[i] != '"') {
            if (json[i] == '\\' && i + 1 < json.length) {
                when (json[i + 1]) {
                    'n' -> sb.append('\n')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    else -> sb.append(json[i + 1])
                }
                i += 2
            } else {
                sb.append(json[i])
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Index just past `"key":`, matching the key as a whole token so that
     * reading "lat" never matches inside "plat" and "mode" never matches inside
     * "scanMode".
     */
    private fun findKey(json: String, key: String): Int? {
        val needle = "\"$key\""
        var from = 0
        while (true) {
            val at = json.indexOf(needle, from)
            if (at < 0) return null
            val before = if (at == 0) '"' else json[at - 1]
            val after = at + needle.length
            val afterCh = if (after < json.length) json[after] else ' '
            val keyEnds = afterCh == ':' || afterCh == ' ' || afterCh == ',' || afterCh == '}'
            val keyStarts = before == '{' || before == ',' || before == ' '
            if (keyEnds && keyStarts) return after + 1
            from = at + 1
        }
    }
}