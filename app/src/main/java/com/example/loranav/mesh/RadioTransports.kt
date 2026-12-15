package com.example.loranav.mesh

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.RadioTransportProvider
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.transport.ble.BleResilience
import org.meshtastic.sdk.transport.ble.BleScanner
import org.meshtastic.sdk.transport.ble.BleScanQuotaExceededException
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
     * BLE по адресу станции — основной путь подключения (кнопка в списке скана
     * и автоподключение к забондированному узлу при запуске).
     *
     * Одинаковая стратегия для первой попытки И для всех реконнектов:
     * свежий рекламный пакет из кэша скана ([cacheRadio]) → [BleTransport(radio)]
     * — прямой GATT-connect без повторного скана. Если станции в кэше нет —
     * сканируем её адрес заново.
     *
     * Почему не [BleTransport(address)]: на Android он ищет узел ТОЛЬКО внутри
     * connect() (до 3 скан-окон по 5 с на незабондированном) и ждёт autoConnect-
     * фолбэк минутами; при промахе скана сразу падает — отсюда «Disconnected…»
     * через секунду после появления станции в списке.
     *
     * [BleScanQuotaExceededException] не считается провалом: ждём retryAfter
     * (лимит Android: 5 остановленных сканов за 30 с, отказ тихий).
     */
    fun bleByAddress(
        address: String,
        scanTimeoutMs: Long = 12_000L,
    ): Pair<TransportIdentity, RadioTransportProvider> {
        val id = TransportIdentity("ble:${address.uppercase()}")
        val provider = RadioTransportProvider { attempt, _ ->
            val radio = cachedRadio(address)
                ?: awaitScan(scanTimeoutMs) { it.address.equals(address, true) }
                ?: throw MeshtasticException.Transport(
                    "Узел $address не найден в эфире (попытка ${attempt + 1})",
                )
            val transport = BleTransport(radio, resilience = BLE_RESILIENCE)
            transport
        }
        return id to provider
    }

    // ── Кэш рекламных пакетов скана ────────────────────────────────────────────

    /** Последний рекламный пакет станции (пока жив в памяти сервиса). */
    private val cachedRadios = mutableMapOf<String, Pair<DiscoveredRadio, Long>>()

    fun cacheRadio(r: DiscoveredRadio) {
        cachedRadios[r.address.uppercase()] = r to System.currentTimeMillis()
    }

    /** Кэш живёт [CACHE_TTL_MS]: рекламный пакет протухает, реконнектить лучше по свежему. */
    private const val CACHE_TTL_MS = 60_000L

    private fun cachedRadio(address: String): DiscoveredRadio? {
        val entry = cachedRadios[address.uppercase()] ?: return null
        val radio = entry.first
        val ts = entry.second
        return if (System.currentTimeMillis() - ts <= CACHE_TTL_MS) radio else null
    }

    /**
     * Адрес спаренной станции из [addresses], слышанной в эфире недавно
     * (кэш скана). Для автоподключения при запуске: не тратим скан-квоту,
     * если станцию уже поймали.
     */
    fun recentBroadcastAddress(addresses: Set<String>): String? {
        val now = System.currentTimeMillis()
        return cachedRadios.entries.firstOrNull { (key, entry) ->
            key in addresses && now - entry.second <= CACHE_TTL_MS
        }?.key
    }

    // ── Скан-хелперы (учитывают квоту сканов Android) ─────────────────────────

    /**
     * Сканируем до первого рекламного пакета, удовлетворяющего [match], либо таймаут.
     * Квота сканов учитывается самим [BleScanner.scan] (не оборачивать повторно).
     */
    private suspend fun awaitScan(
        timeoutMs: Long,
        match: (DiscoveredRadio) -> Boolean,
    ): DiscoveredRadio? = try {
        withTimeoutOrNull(timeoutMs) {
            BleScanner.scan().first { match(it) }
        }
    } catch (e: BleScanQuotaExceededException) {
        delay(e.retryAfter)
        null
    }

    /** USB-serial пеленгатора (Heltec V4 / T114): новый порт на каждую попытку. */
    fun usbSerial(context: Context, portName: String): Pair<TransportIdentity, RadioTransportProvider> =
        TransportIdentity("serial-android:$portName") to RadioTransportProvider { _, _ ->
            AndroidUsbSerialPorts.open(context.applicationContext, portName)
        }

    /** Забонданные в ОС устройства — источник адресов для автоподключения. */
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