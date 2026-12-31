package com.example.loranav.mesh

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import com.example.loranav.core.isCdcAcmComposite
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import org.meshtastic.sdk.RadioTransport
import org.meshtastic.sdk.transport.serial.AndroidUsbSerialPorts
import org.meshtastic.sdk.transport.serial.SerialPortInfo
import org.meshtastic.sdk.transport.serial.SerialPortTransport
import org.meshtastic.sdk.transport.serial.isLikelyMeshtastic

/**
 * USB-транспорт (Heltec V4 / T114 через CP210x или нативный USB-Serial-JTAG)
 * через sdk-transport-serial + usb-serial-for-android.
 *
 * Разрешение UsbManager запрашивает хост: [requestPermission] → broadcast
 * EXTRA_PERMISSION_GRANTED → [openTransport].
 */
class MeshtasticUsb(private val context: Context) {

    companion object {
        const val ACTION_PERMISSION = "com.example.loranav.USB_PERMISSION"
        const val EXTRA_PORT_NAME = "port_name"
    }

    /** Порты, похожие на Meshtastic (VID из MESHTASTIC_USB_VENDOR_IDS). */
    fun listPorts(): List<SerialPortInfo> {
        val probed = runCatching { AndroidUsbSerialPorts.list(context) }
            .getOrDefault(emptyList())
        val ports = probed.filter { it.isLikelyMeshtastic() }
        if (ports.isNotEmpty()) return ports
        val manager = context.getSystemService(UsbManager::class.java) ?: return ports
        return manager.deviceList.values.mapNotNull { device ->
            if (device.vendorId != 9114 || device.productId != 17413) return@mapNotNull null
            val interfaces = (0 until device.interfaceCount).map { index ->
                val usbInterface = device.getInterface(index)
                usbInterface.interfaceClass to usbInterface.interfaceSubclass
            }
            if (!isCdcAcmComposite(interfaces)) return@mapNotNull null
            val driver = CdcAcmSerialDriver(device)
            SerialPortInfo(
                name = driver.device.deviceName,
                description = driver.device.productName,
                transport = SerialPortTransport.Usb,
                usbVendorId = driver.device.vendorId,
                usbProductId = driver.device.productId,
                usbManufacturer = driver.device.manufacturerName,
                usbProduct = driver.device.productName,
                usbSerialNumber = runCatching { driver.device.serialNumber }.getOrNull(),
            )
        }
    }

    /** Все USB-устройства, включая без права доступа (для диалога разрешения). */
    fun allUsbDevices() = context.getSystemService(UsbManager::class.java)?.deviceList?.values ?: emptyList()

    /** Запросить разрешение на устройство; вернёт true, если разрешение уже есть. */
    fun requestPermission(usbDevice: android.hardware.usb.UsbDevice): Boolean {
        val um = context.getSystemService(UsbManager::class.java) ?: return false
        if (um.hasPermission(usbDevice)) return true
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(
            context, 100,
            Intent(ACTION_PERMISSION).setPackage(context.packageName),
            flags,
        )
        um.requestPermission(usbDevice, pi)
        return false
    }

    /** Открыть транспорт по имени порта (UsbDevice.getDeviceName). */
    fun openTransport(portName: String): RadioTransport =
        AndroidUsbSerialPorts.open(context, portName)

    /** Регистрация receiver'а на выдачу USB-разрешения. */
    fun registerPermissionReceiver(receiver: BroadcastReceiver, onGranted: (String) -> Unit) {
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_PERMISSION) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val port = intent.getStringExtra(EXTRA_PORT_NAME)
                if (granted && port != null) onGranted(port)
            }
        }, IntentFilter(ACTION_PERMISSION))
    }

    /** PendingIntent с именем порта для requestPermission из device_filter-интента. */
    fun permissionIntentFor(portName: String): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(
            context, 101,
            Intent(ACTION_PERMISSION)
                .setPackage(context.packageName)
                .putExtra(EXTRA_PORT_NAME, portName),
            flags,
        )
    }
}