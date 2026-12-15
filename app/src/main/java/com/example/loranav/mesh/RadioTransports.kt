package com.example.loranav.mesh

import android.content.Context
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.RadioTransportProvider
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.transport.ble.BleResilience
import org.meshtastic.sdk.transport.ble.BleScanner
import org.meshtastic.sdk.transport.ble.BleTransport
import org.meshtastic.sdk.transport.ble.BondedBleDevice
import org.meshtastic.sdk.transport.ble.DiscoveredRadio
import org.meshtastic.sdk.transport.ble.bondedBleDevices
import org.meshtastic.sdk.transport.serial.AndroidUsbSerialPorts

/**
 * Фабрики [RadioTransportProvider] для [org.meshtastic.sdk.RadioClient.Builder.transport].
 *
 * SDK просит именно фабрику, а не готовый экземпляр: движок вызывает [RadioTransportProvider.open]
 * при первом подключении И перед КАЖДОЙ авто-реконнекцией, поэтому [open] создаёт
 * СВЕЖИЙ транспорт на каждую попытку (иначе ошибка «single-use»).
 */
object RadioTransports {

    /**
     * BLE по адресу станции — надёжный путь для авто-подключения.
     *
     * ВАЖНО: [BleTransport(address=...)] на Android ищет узел только внутри connect()
     * (5 с на забонданный, до 15 с на незабонданный) и падает при любой потере рекламы.
     * Поэтому транспорт строим из РЕКЛАМНОГО ПАКЕТА скана ([BleTransport(radio)] —
     * прямой GATT-connect), а на реконнект ([RadioTransportProvider.open]) сканируем
     * станцию заново через [BleScanner.scan]. Первый результат берём из кэша скана,
     * если станция попадала в поиск недавно.
     */
    fun bleByScanAddress(
        address: String,
        scanTimeoutMs: Long = 12000L,
    ): Pair<TransportIdentity, RadioTransportProvider> {
        val id = TransportIdentity("ble:${address.uppercase()}")
        val provider = RadioTransportProvider { attempt, _ ->
            val radio: DiscoveredRadio = if (attempt == 0) {
                cachedRadio[address.uppercase()]
            } else {
                null
            } ?: scanFor(address, scanTimeoutMs)
                ?: throw MeshtasticException.Transport(
                    "Узел $address не найден в эфире (попытка ${attempt + 1})"
                )
            BleTransport(radio, resilience = BLE_RESILIENCE)
        }
        return id to provider
    }

    /** Последний рекламный пакет станции (пока жив в памяти сервиса). */
    private val cachedRadio = mutableMapOf<String, DiscoveredRadio>()

    fun cacheRadio(r: DiscoveredRadio) {
        cachedRadio[r.address.uppercase()] = r
    }

    /** Разовый скан: ищем станцию с таким адресом до [timeoutMs]. */
    private suspend fun scanFor(
        address: String,
        timeoutMs: Long,
    ): DiscoveredRadio? {
        var found: DiscoveredRadio? = null
        withTimeoutOrNull(timeoutMs) {
            BleScanner.scan().collect { r ->
                if (r.address.equals(address, true)) {
                    found = r
                    return@collect
                }
            }
        }
        return found
    }

    /** USB-serial пеленгатора (Heltec V4 / T114): новый порт на каждую попытку. */
    fun usbSerial(context: Context, portName: String): Pair<TransportIdentity, RadioTransportProvider> =
        TransportIdentity("serial-android:$portName") to RadioTransportProvider { _, _ ->
            AndroidUsbSerialPorts.open(context.applicationContext, portName)
        }

    /** Забонданные в ОС устройства — источник адресов для авто-подключения. */
    fun bondedBle(context: Context): List<BondedBleDevice> =
        runCatching { bondedBleDevices(context) }.getOrDefault(emptyList())

    /**
     * Устойчивый линк: bond-first (быстрое переподключение к спаренному узлу)
     * с autoConnect-фолбэком и обновлением устаревшего GATT-кэша — иначе после
     * смены прошивки/перезарядки маяка реконнект виснет.
     */
    private val BLE_RESILIENCE = BleResilience(
        bondFirst = true,
        autoConnectFallback = true,
        refreshStaleGattCache = true,
    )
}

/** Кандидат в маяки: станция, вещающая прямо сейчас + данные из node-db, если известны. */
data class BleCandidate(
    val name: String,
    val address: String,
    val rssi: Int?,
    val nodeName: String?,
    val hasPosition: Boolean,
)