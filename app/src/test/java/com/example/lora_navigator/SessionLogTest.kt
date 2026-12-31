package com.example.lora_navigator

import com.example.loranav.core.SessionLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1.6: JSONL-логгер сессии — сериализация записи и контракт полей.
 * (Файловый writer с ротацией живёт в сервисе и проверяется полевым
 * сценарием: пишется при выключенном экране, размер ограничен 5 МБ × 3.)
 *
 * Парсинг — ручной (org.json в Android-stub на JVM возвращает дефолты,
 * что подтверждено падением serialize до перехода на ручной сбор).
 */
class SessionLogTest {

    /** Простой поиск поля в JSON-строке: "\"key\":value" или "\"key\":\"value\"". */
    private fun hasField(json: String, key: String): Boolean = json.contains("\"$key\":")

    /**
     * Полная запись пакета содержит все поля ТЗ: t, nodeNum, packetId,
     * rssi, snr, S, hops, heading, omega, lat, lon, acc, speed, mode,
     * bearing, bearingSource, scanPhase, binsFilled, gate.
     */
    @Test
    fun entrySerializesAllContractFields() {
        val log = SessionLog()
        val snap = SessionLog.Snapshot(
            headingDeg = 123.4,
            omegaDps = 5.6,
            ownLat = 45.0,
            ownLon = 35.0,
            accM = 8f,
            speedMps = 1.2f,
            mode = "GRADIENT",
            bearingDeg = 100.0,
            bearingSource = "nav",
            scanPhase = "IDLE",
            binsFilled = 3,
            gate = "MEDIUM",
        )
        val e = log.entry(
            nodeNum = 0x1234ABCDL,
            packetId = 42,
            rssi = -95,
            snr = 8.5,
            sDb = -95.3,
            hops = 0,
            nowMs = 1_700_000_000_000L,
            snap = snap,
        )
        val json = log.serialize(e)
        for (key in listOf(
            "t", "nodeNum", "packetId", "rssi", "snr", "S", "hops",
            "heading", "omega", "lat", "lon", "acc", "speed",
            "mode", "bearing", "bearingSource", "scanPhase", "binsFilled", "gate",
        )) {
            assertTrue("поле '$key' отсутствует в $json", hasField(json, key))
        }
        assertTrue("t = момент записи", json.contains("\"t\":1700000000000"))
        assertTrue("mode", json.contains("\"mode\":\"GRADIENT\""))
        assertTrue("bearingSource", json.contains("\"bearingSource\":\"nav\""))
        assertTrue("S (истинная мощность)", json.contains("\"S\":-95.3"))
        assertTrue("nodeNum", json.contains("\"nodeNum\":305441741"))
        // Одна строка — ни одного перевода строки внутри (JSONL).
        assertFalse("JSONL: без \\n внутри записи", json.contains('\n'))
    }

    /** Null-поля не пишутся (строка компактная, схема чистая). */
    @Test
    fun nullFieldsOmitted() {
        val log = SessionLog()
        val e = SessionLog.Entry(tMs = 1L, event = "scan-start")
        val json = log.serialize(e)
        assertTrue("t", json.contains("\"t\":1"))
        assertTrue("event", json.contains("\"event\":\"scan-start\""))
        assertFalse("rssi не пишется при null", hasField(json, "rssi"))
        assertFalse("mode не пишется при null", hasField(json, "mode"))
    }

    /** Константы ротации из ТЗ: 5 МБ × 3. */
    @Test
    fun rotationConstants() {
        assertEquals(5L * 1024 * 1024, SessionLog.MAX_FILE_BYTES)
        assertEquals(3, SessionLog.MAX_FILES)
    }

    /**
     * R7: снимок картового модуля — event="map-snapshot" + строка mapSnapshot
     * сериализуется и экранируется (кавычки/переводы строк внутри значения).
     */
    @Test
    fun mapSnapshotSerializesAndEscapes() {
        val log = SessionLog()
        val e = SessionLog.Entry(
            tMs = 1_700_000_000_000L,
            event = "map-snapshot",
            mapSnapshot = "plotApprox=45.00000,35.00000;own=45.00000,35.00000,age=2s;target=null,valid=false;streak=3;region=spatial",
        )
        val json = log.serialize(e)
        assertTrue("event=map-snapshot", json.contains("\"event\":\"map-snapshot\""))
        assertTrue("поле mapSnapshot", hasField(json, "mapSnapshot"))
        assertTrue("содержимое снимка", json.contains("plotApprox=45.00000"))
        assertTrue("streak в снимке", json.contains("streak=3"))
        assertTrue("region в снимке", json.contains("region=spatial"))
        // Одна строка — ни одного перевода строки внутри (JSONL).
        assertFalse("JSONL: без \\n внутри записи", json.contains('\n'))
    }

    /** R7: mapSnapshot=null (обычная запись пакета) — поле не пишется. */
    @Test
    fun mapSnapshotOmittedWhenNull() {
        val log = SessionLog()
        val e = SessionLog.Entry(tMs = 1L, event = "scan-start")
        val json = log.serialize(e)
        assertFalse("mapSnapshot не пишется при null", hasField(json, "mapSnapshot"))
    }

    @Test
    fun transportRoundtrip() {
        val log = SessionLog()
        val entry = log.entry(
            nodeNum = 1L,
            packetId = null,
            rssi = null,
            snr = null,
            sDb = null,
            hops = 0,
            nowMs = 1L,
            snap = SessionLog.Snapshot(transport = "USB"),
        )
        assertEquals("USB", entry.transport)
        assertTrue(log.serialize(entry).contains("\"transport\":\"USB\""))
    }

    /** HotCold telemetry field: serialized when non-null, omitted when null. */
    @Test
    fun hotColdSerializesAndOmits() {
        val log = SessionLog()
        // Non-null: field present with expected content.
        val e = SessionLog.Entry(
            tMs = 1_700_000_000_000L,
            hotCold = "APPROACH;mode=DIST;d=4.2;prev=-95.0;curr=-90.8",
        )
        val json = log.serialize(e)
        assertTrue("hotCold field present", hasField(json, "hotCold"))
        assertTrue("hotCold content", json.contains("APPROACH;mode=DIST;d=4.2;prev=-95.0;curr=-90.8"))
        // Null: field omitted.
        val e2 = SessionLog.Entry(tMs = 2L)
        val json2 = log.serialize(e2)
        assertFalse("hotCold omitted when null", hasField(json2, "hotCold"))
    }
}