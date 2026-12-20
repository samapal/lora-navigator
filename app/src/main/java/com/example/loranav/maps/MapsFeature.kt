package com.example.loranav.maps

import android.content.Context

/**
 * Feature Flag офлайн-карт (Block 05, Вариант B):
 * Boolean-ключ `maps_enabled` в SharedPreferences (по умолчанию false).
 *
 * При enabled == false:
 *  • TileFileServer не запускается и не открывает сокеты;
 *  • активные задачи WorkManager для скачивания карт отменяются;
 *  • в JS возвращается port = 0 — блок 05 работает в штатном режиме текущего main.
 */
object MapsFeature {

    private const val PREFS = "maps_feature"
    private const val KEY_ENABLED = "maps_enabled"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    /** Переключение; возвращает новое состояние. */
    fun toggle(context: Context): Boolean {
        val on = !isEnabled(context)
        setEnabled(context, on)
        return on
    }
}