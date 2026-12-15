package com.example.loranav.core

/** Источник координат в Position маяка (маппинг LocSource из mesh.proto). */
enum class LocSource { UNSET, MANUAL, LOCAL, REMOTE, OTHER }

/** Позиция, извлечённая из POSITION_APP-пакета узла (протокол-независимая). */
data class MeshPosition(
    val lat: Double,
    val lon: Double,
    val altM: Int,
    /** Epoch-секунды фиксации GPS; 0 — фиксации не было. */
    val timeSec: Long,
    val source: LocSource,
    val sats: Int,
    /**_bits точности из Position.precision_bits (0 — не передавалось). */
    val precisionBits: Int,
)

/** Один принятый меш-пакет, пригодный для навигации. */
data class MeshSample(
    val nodeNum: Long,
    /** rx_rssi из MeshPacket (не Data!); null если поле не заполнено. */
    val rssiDb: Int?,
    val snr: Double?,
    /** hop_start - hop_limit; 0 — прямое измерение. */
    val hops: Int,
    val viaMqtt: Boolean,
    val portNum: Int,
    val position: MeshPosition?,
    val rxTimeSec: Long,
)

/** Узел из node-db (для панели «Модули в эфире»). */
data class MeshNode(
    val id: Long,
    val longName: String?,
    val shortName: String?,
    val lat: Double?,
    val lon: Double?,
    val lastHeardSec: Long,
    val lastSnr: Double?,
) {
    /** Человекочитаемый идентификатор: !a1b2c3d4. */
    val hexId: String get() = "!%08x".format(id)
}

/** Fix собственной позиции телефона. */
data class OwnFix(
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val speedMps: Float,
    val tsMs: Long,
)

/** Режимы машины состояний пеленга (по TZ: COLD → GO_TO → GRADIENT → CLOSE → FOUND). */
enum class NavMode { COLD, GO_TO, GRADIENT, CLOSE, FOUND }

/** Снимок состояния навигатора для UI. */
data class NavState(
    val mode: NavMode,
    val targetLat: Double?,
    val targetLon: Double?,
    /** Дистанция до GPS-точки маяка (если фикс валиден). */
    val distanceM: Double?,
    /** Оценка дистанции по RSSI (null при насыщении приёмника). */
    val rssiEstM: Double?,
    /** Рекомендованный пеленг, градусы (0 = север). */
    val bearingDeg: Double?,
    val rssiDb: Double?,
    val snr: Double?,
    /** Полоска качества 0..1. */
    val quality: Double,
    /** "APPROACH" / "RECEDE" / "STEADY". */
    val trend: String,
    /** Δ = измеренный RSSI − предсказанный, дБ (тест непротиворечивости GPS/RSSI). */
    val deltaDb: Double?,
    val gradientReliable: Boolean,
    val beaconSigmaM: Double?,
    val beaconAgeS: Double?,
    /** Направление «теневой клин» (цель точно НЕ там), градусы. */
    val wedgeBearing: Double?,
    val scanPhase: String,
    val scanProgressDeg: Double,
    val scanBearing: Double?,
    val advice: String,
)