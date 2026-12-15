package com.example.loranav.mesh

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.Flow
import org.meshtastic.sdk.RadioTransport
import org.meshtastic.sdk.transport.ble.BleScanner
import org.meshtastic.sdk.transport.ble.BleTransport
import org.meshtastic.sdk.transport.ble.DiscoveredRadio
import org.meshtastic.sdk.transport.ble.bondedBleDevices

/**
 * BLE-транспорт Meshtastic через sdk-transport-ble (Kable).
 *
 * Разрешения (BLUETOOTH_SCAN / BLUETOOTH_CONNECT на API 31+, иначе ACCESS_FINE_LOCATION)
 * запрашивает хост — Activity, до первого скана.
 */
class MeshtasticBle {

    /** Поток обнаруженных радиостанций (фильтр по сервису Meshtastic). */
    fun scan(): Flow<DiscoveredRadio> = BleScanner.scan()

    /** Транспорт по только что обнаруженной радиостанции. */
    fun transportOf(radio: DiscoveredRadio): RadioTransport = BleTransport(radio)

    /** Транспорт по известному MAC ( Bonded-узел: OS-спаривание обязательно!). */
    fun transportByAddress(address: String): RadioTransport = BleTransport(address = address)

    /** Уже спаренные в ОС устройства (кандидаты в маяки/пеленгаторы). */
    fun bondedDevices(context: Context): List<org.meshtastic.sdk.transport.ble.BondedBleDevice> =
        runCatching { bondedBleDevices(context) }.getOrDefault(emptyList())

    /** Есть ли разрешения для скана/подключения. */
    fun hasScanPermissions(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    /** Краткое представление обнаруженной станции для списка в UI. */
    data class Found(val name: String, val rssi: Int?, val address: String) {
        companion object {
            fun of(r: DiscoveredRadio) = Found(r.name ?: "Meshtastic", r.rssi, r.address)
        }
    }
}