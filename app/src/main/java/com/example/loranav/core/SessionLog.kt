package com.example.loranav.core

/**
 * T1.6: JSONL-логгер сессии пеленга.
 *
 * Одна строка = один пакет маяка (или ключевое событие) со полным снимком
 * контекста: время, узел, сырые радио-поля, вычисленные S/ω, позиция,
 * режим, стрелка, диагностика скана. Формат — JSON Lines: файл читается
 * построчно любым инструментом (jq, pandas) без парсера протоккола.
 *
 * Класс — чистая сборка строк (тестируется на JVM); файловой I/O,
 * ротацией и буферизацией владеет сервис (Dispatcher.IO).
 */
class SessionLog {

    /** Запись одного пакета/события — все поля опциональны, null не пишется. */
    data class Entry(
        val tMs: Long,
        val nodeNum: Long? = null,
        val packetId: Int? = null,
        val rssi: Int? = null,
        val snr: Double? = null,
        val sDb: Double? = null,
        val hops: Int? = null,
        val headingDeg: Double? = null,
        val omegaDps: Double? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val accM: Float? = null,
        val speedMps: Float? = null,
        val mode: String? = null,
        val bearingDeg: Double? = null,
        val bearingSource: String? = null,
        val scanPhase: String? = null,
        val binsFilled: Int? = null,
        val gate: String? = null,
        /** Событие != "packet": "scan-start"/"scan-finish"/"abort"/"reset" и т.п. */
        val event: String? = null,
        /**
         * R7: снимок картового модуля для event="map-snapshot" — строка
         * «plotApprox=…;own=…,age=…;target=…,valid=…;streak=N;region=…».
         * Нативный аналог plotCenter = ownDisplay (центр участка = своя
         * позиция после R2-фикса); при РУЧНОМ выборе региона (#mregion)
         * центр ≠ своя позиция — поле намеренно названо plotApprox.
         */
        val mapSnapshot: String? = null,
        val reject: String? = null,
        /**
         * Burst-действие: "los_replace" — LOS recovery replaced faded sample.
         * Сериализуется только когда non-null (паттерн reject).
         */
        val burst: String? = null,
        /**
         * HotColdTracker diagnostic: "STATE;mode=MODE;d=DELTA;prev=PREV;curr=CURR".
         * Сериализуется только когда non-null.
         */
        val hotCold: String? = null,

        // ── v5.2 §3: полная диагностика regime-слоя на каждом пакете ──

        /** Текущий Regime (BOOTSTRAP/ZONE_GUIDE/NEAR_ZONE/PROXIMITY). */
        val regime: String? = null,
        /** Чем держится стрелка (NONE/LAST/COURSE/PEAK). */
        val arrowHold: String? = null,
        /** Возраст удержания, мс (0 — удержания нет). */
        val holdAgeMs: Long? = null,
        /** Компас недостоверен. */
        val compassUntrusted: Boolean? = null,
        /** Ось хвата (наклон) недостоверна — axisUntrusted. */
        val tiltUntrusted: Boolean? = null,
        /** Точность fusion-датчика курса (SENSOR_STATUS_*). */
        val headingAccuracy: Int? = null,
        /** Текущий градиент достоверен. */
        val gradientReliable: Boolean? = null,
        /**
         * v5.1 долг: медиана «холодного» окна HotCold-трекера, дБм.
         * Переименовано из hotColdBaseM — туда всегда писался УРОВЕНЬ в дБм
         * ([NavigatorEngine.logHotColdBaseM] = prevMedianDb), а не база в метрах.
         */
        val hotColdPrevDb: Double? = null,

        /** v5.3: число замеров в клетке bestCell — диагностика гейта разворота. */
        val bestCellN: Int? = null,

        /** v5.3: контраст bestCell над текущим сглаженным уровнем, дБ. */
        val bestCellSurplusDb: Double? = null,

        /**
         * v5.2 §3: payload события (ARROW_TRACE-строка для
         * event="arrow-trace"). Сериализуется только когда non-null.
         */
        val trace: String? = null,
        val transport: String? = null,
    )

    /** Сериализация записи в одну JSON-строку (без JSONObject: org.json в
     *  Android-stub на JVM возвращает дефолты — ручной сбор детерминирован
     *  и тестируем; экранирование кавычек — строки здесь всегда безопасны,
     *  но mode/bearingSource/event могут быть пользовательскими: экранируем). */
    fun serialize(e: Entry): String {
        val sb = StringBuilder(160)
        fun sep() { if (sb.length > 1) sb.append(',') }
        fun num(k: String, v: Any?) {
            if (v == null) return
            sep()
            sb.append('"').append(k).append("\":").append(v)
        }
        fun str(k: String, v: String?) {
            if (v == null) return
            sep()
            sb.append('"').append(k).append("\":\"")
            for (c in v) when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                else -> sb.append(c)
            }
            sb.append('"')
        }
        num("t", e.tMs)
        num("nodeNum", e.nodeNum)
        num("packetId", e.packetId)
        num("rssi", e.rssi)
        num("snr", e.snr)
        num("S", e.sDb)
        num("hops", e.hops)
        num("heading", e.headingDeg)
        num("omega", e.omegaDps)
        num("lat", e.lat)
        num("lon", e.lon)
        e.accM?.let { num("acc", it.toDouble()) }
        e.speedMps?.let { num("speed", it.toDouble()) }
        str("mode", e.mode)
        num("bearing", e.bearingDeg)
        str("bearingSource", e.bearingSource)
        str("scanPhase", e.scanPhase)
        num("binsFilled", e.binsFilled)
        str("gate", e.gate)
        str("transport", e.transport)
        str("event", e.event)
        str("mapSnapshot", e.mapSnapshot)
        str("reject", e.reject)
        str("burst", e.burst)
        str("hotCold", e.hotCold)
        // ── v5.2 §3: диагностика regime-слоя ──
        str("regime", e.regime)
        str("arrowHold", e.arrowHold)
        num("holdAgeMs", e.holdAgeMs)
        e.compassUntrusted?.let { num("compassUntrusted", if (it) 1 else 0) }
        e.tiltUntrusted?.let { num("tiltUntrusted", if (it) 1 else 0) }
        num("headingAccuracy", e.headingAccuracy)
        e.gradientReliable?.let { num("gradientReliable", if (it) 1 else 0) }
        num("hotColdPrevDb", e.hotColdPrevDb)
        num("bestCellN", e.bestCellN)
        num("bestCellSurplusDb", e.bestCellSurplusDb)
        str("trace", e.trace)
        return sb.toString()
    }

    /** Снапшот контекста для записи — сервис собирает из движка/линк/фикса. */
    data class Snapshot(
        val headingDeg: Double? = null,
        val omegaDps: Double? = null,
        val ownLat: Double? = null,
        val ownLon: Double? = null,
        val accM: Float? = null,
        val speedMps: Float? = null,
        val mode: String? = null,
        val bearingDeg: Double? = null,
        val bearingSource: String? = null,
        val scanPhase: String? = null,
        val binsFilled: Int? = null,
        val gate: String? = null,

        // ── v5.2 §3: диагностика regime-слоя ──
        val regime: String? = null,
        val arrowHold: String? = null,
        val holdAgeMs: Long? = null,
        val compassUntrusted: Boolean? = null,
        val tiltUntrusted: Boolean? = null,
        val headingAccuracy: Int? = null,
        val gradientReliable: Boolean? = null,
        /** v5.1 долг: медиана «холодного» окна, дБм (бывшее hotColdBaseM). */
        val hotColdPrevDb: Double? = null,
        /** v5.3: замеров в клетке bestCell. */
        val bestCellN: Int? = null,
        /** v5.3: surplus bestCell над smoothedS, дБ. */
        val bestCellSurplusDb: Double? = null,
        val transport: String? = null,
    )

    /** Собрать запись пакета из сырых радио-полей и снапшота контекста. */
    fun entry(
        nodeNum: Long,
        packetId: Int?,
        rssi: Int?,
        snr: Double?,
        sDb: Double?,
        hops: Int?,
        nowMs: Long,
        snap: Snapshot,
        /** Причина отбраковки сэмпла (null — принят): burst_rssi_snr / omega_glitch. */
        reject: String? = null,
        /** Burst-действие (null — нет): los_replace. */
        burst: String? = null,
        /** HotColdTracker diagnostic string (null — not applicable). */
        hotCold: String? = null,
    ): Entry = Entry(
        tMs = nowMs,
        nodeNum = nodeNum,
        packetId = packetId,
        rssi = rssi,
        snr = snr,
        sDb = sDb,
        hops = hops,
        headingDeg = snap.headingDeg,
        omegaDps = snap.omegaDps,
        lat = snap.ownLat,
        lon = snap.ownLon,
        accM = snap.accM,
        speedMps = snap.speedMps,
        mode = snap.mode,
        bearingDeg = snap.bearingDeg,
        bearingSource = snap.bearingSource,
        scanPhase = snap.scanPhase,
        binsFilled = snap.binsFilled,
        gate = snap.gate,
        transport = snap.transport,
        reject = reject,
        burst = burst,
        hotCold = hotCold,
        regime = snap.regime,
        arrowHold = snap.arrowHold,
        holdAgeMs = snap.holdAgeMs,
        compassUntrusted = snap.compassUntrusted,
        tiltUntrusted = snap.tiltUntrusted,
        headingAccuracy = snap.headingAccuracy,
        gradientReliable = snap.gradientReliable,
        hotColdPrevDb = snap.hotColdPrevDb,
        bestCellN = snap.bestCellN,
        bestCellSurplusDb = snap.bestCellSurplusDb,
    )

    companion object {
        /** Ротация: максимальный размер одного файла, байт. */
        const val MAX_FILE_BYTES = 5L * 1024 * 1024

        /** Ротация: сколько файлов держать (session-*.jsonl). */
        const val MAX_FILES = 3
    }
}