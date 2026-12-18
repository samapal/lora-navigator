package com.example.loranav.mesh

import com.example.loranav.core.LocSource
import com.example.loranav.core.MeshNode
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.NodeInfo
import org.meshtastic.proto.Position
import org.meshtastic.sdk.PositionUtils
import org.meshtastic.sdk.asPosition

/**
 * Конвертация protobuf-типов Meshtastic SDK (Wire, snake_case) в навигационные
 * модели ядра. Держим всю Proto-зависимость здесь — ядро о протоколе не знает.
 */
object MeshConvert {

    /**
     * MeshPacket → MeshSample.
     *
     * Зашифрованные пакеты НЕ отбрасываем: rx_rssi / rx_snr / hop_start лежат
     * на MeshPacket вне шифрования. Для поиска чужого узла (другой канал/ключ)
     * это критично — возвращаем sample с portNum = UNKNOWN, position = null,
     * но живым RSSI (пеленгуем даже узел с неизвестным ключом канала).
     */
    fun toSample(p: MeshPacket): MeshSample? {
        val d = p.decoded
        val hops = if (p.hop_start > 0) (p.hop_start - p.hop_limit).coerceAtLeast(0) else 0
        val pos = if (d != null) runCatching { p.asPosition() }.getOrNull()?.let { toPosition(it) } else null
        // rx_rssi == 0 — сентинел protobuf (уровень не мерили: replay из кэша,
        // MQTT, служебные пакеты), а не реальные 0 дБм. Также отбрасываем
        // синтетические значения вне физического диапазона LoRa: прошивка/кэш
        // иногда подставляют rx_rssi = rx_snr − 192 (типичный мусор на экране:
        // −189 дБм при шумовом полу ≈−110…−120) — такие значения дёргали шкалу
        // сигнала и давали «дистанцию по сигналу» в тысячи километров.
        val rssi = p.rx_rssi?.takeIf { it != 0 && it in RSSI_PLAUSIBLE }
        return MeshSample(
            nodeNum = p.from.toUInt().toLong(),
            // rx_rssi лежит на MeshPacket (не в Data!) и вне шифрта — пеленгуем
            // даже узел с неизвестным ключом канала
            rssiDb = rssi,
            // rx_snr также из MeshPacket; 0 и значения вне ±20 дБ — мусор replay/кэша
            snr = p.rx_snr?.takeIf { it != 0f && it in SNR_PLAUSIBLE }?.toDouble(),
            hops = hops,
            viaMqtt = p.via_mqtt,
            portNum = d?.portnum?.value ?: PORT_UNKNOWN,
            position = pos,
            rxTimeSec = (p.rx_time ?: 0).toLong(),
            // id пакета для дедупа burst-повторов в скане (один пакет = один сэмпл)
            packetId = p.id,
        )
    }

    private fun toPosition(p: Position): MeshPosition = MeshPosition(
        lat = PositionUtils.intToDegrees(p.latitude_i ?: 0),
        lon = PositionUtils.intToDegrees(p.longitude_i ?: 0),
        altM = p.altitude ?: 0,
        timeSec = p.time.toLong(),
        // В актуальном proto «свой GNSS маяка» — LOC_INTERNAL
        source = when (p.location_source) {
            Position.LocSource.LOC_INTERNAL -> LocSource.LOCAL
            Position.LocSource.LOC_MANUAL -> LocSource.MANUAL
            Position.LocSource.LOC_EXTERNAL -> LocSource.REMOTE
            Position.LocSource.LOC_UNSET -> LocSource.UNSET
        },
        sats = p.sats_in_view,
        precisionBits = p.precision_bits,
    )

    /**
     * NodeInfo из node-db → MeshNode.
     *
     * last_heard и hops_away приходят от пеленгатора вместе с node-db, поэтому статус
     * «online» известен сразу после handshake — ждать радио-пакетов не нужно
     * (ровно как в приложении Meshtastic).
     */
    fun toNode(n: NodeInfo): MeshNode = MeshNode(
        id = n.num.toUInt().toLong(),
        longName = n.user?.long_name?.takeIf { it.isNotBlank() },
        shortName = n.user?.short_name?.takeIf { it.isNotBlank() },
        lat = n.position?.let { PositionUtils.intToDegrees(it.latitude_i ?: 0) }
            ?.takeIf { it != 0.0 },
        lon = n.position?.let { PositionUtils.intToDegrees(it.longitude_i ?: 0) }
            ?.takeIf { it != 0.0 },
        // last_heard — uint32 epoch-секунды; 0 = «никогда не слышали»
        lastHeardSec = n.last_heard.toLong() and 0xFFFFFFFFL,
        lastSnr = n.snr.takeIf { it != 0f }?.toDouble(),
        hopsAway = n.hops_away?.takeIf { it >= 0 },
        viaMqtt = n.via_mqtt,
    )

    /** Физический диапазон rx_rssi LoRa (SX1262): ниже −135 дБм сигнала не бывает. */
    private val RSSI_PLAUSIBLE = -135..0

    /** Рабочий диапазон rx_snr LoRa, дБ. */
    private val SNR_PLAUSIBLE = -20f..20f

    /** portNum для пакета без decoded (зашифрован/неизвестен). */
    private const val PORT_UNKNOWN = 0
}