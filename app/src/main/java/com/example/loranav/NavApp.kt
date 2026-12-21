package com.example.loranav

import android.app.Application

/**
 * T1.1: единая точка инициализации.
 *
 * MapDownloader.init() перенесён из MainActivity.startTileServerIfEnabled():
 * Activity-контекст в companion-object Worker'а — утечка и гонка (WorkManager
 * мог стартовать воркер раньше onCreate). Application-контекст живёт столько
 * же, сколько процесс, — уведомление и NotificationManager строятся корректно
 * при любом порядке старта.
 */
class NavApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Офлайн-карты: контекст для FGS-уведомления докачки региона.
        // Сервер тайлов поднимает MainActivity (только старт, без init).
        runCatching { com.example.loranav.maps.MapDownloader.init(this) }
    }

    // Meshtastic SDK не требует Application-хуков (storage — InMemory в LinkManager).
}