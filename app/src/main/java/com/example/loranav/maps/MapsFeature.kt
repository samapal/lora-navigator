package com.example.loranav.maps

import android.content.Context

/**
 * Аварийный выключатель офлайн-карт (Block 05).
 * Boolean-ключ `maps_enabled` в SharedPreferences (по умолчанию true).
 *
 * В UI выключателя НЕТ: карты работают всегда (сервер тайлов стартует
 * безусловно в MainActivity.onCreate). Флаг существует только для отладки —
 * выключается на debug-сборке через run-as (см. DEBUG_GUIDE.md):
 *
 *  adb shell run-as com.example.loranav
 *   # в /data/data/com.example.loranav/shared_prefs/maps_feature.xml
 *   # поставить <boolean name="maps_enabled" value="false" />
 *
 * При enabled == false:
 *  • MapDownloader.doWork отменяет загрузку регионов;
 *  • MainActivity.downloadRegion не ставит задачу (toast в UI).
 * Сервер тайлов при этом продолжает работать — раздача уже скачанных
 * регионов не зависит от флага.
 */
object MapsFeature {

    private const val PREFS = "maps_feature"
    private const val KEY_ENABLED = "maps_enabled"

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