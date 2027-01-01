package com.example.loranav.core

import android.content.Context

/**
 * Авто-переключение на USB при физическом подключении кабеля
 * (`auto_switch_usb_on_attach`, по умолчанию true).
 *
 * В UI выключателя НЕТ (follow-up, как `maps_enabled` в MapsFeature):
 * флаг существует для отладки — выключается на debug-сборке через run-as:
 *
 *  adb shell run-as com.example.loranav
 *   # в /data/data/com.example.loranav/shared_prefs/auto_switch_feature.xml
 *   # поставить <boolean name="auto_switch_usb_on_attach" value="false" />
 *
 * При enabled == false `handleUsbAttach` показывает только toast
 * «USB-пеленгатор подключён — нажмите «Heltec (USB)» для связи».
 */
object AutoSwitchFeature {

    private const val PREFS = "auto_switch_feature"
    private const val KEY_ENABLED = "auto_switch_usb_on_attach"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}
