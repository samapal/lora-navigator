package com.example.loranav

import android.app.Application
import androidx.work.Configuration
import com.example.loranav.maps.MapDownloader

class NavApp : Application() {
    // Здесь можно инициализировать глобальные зависимости;
    // Meshtastic SDK не требует Application-хуков (storage — InMemory в LinkManager).

    override fun onCreate() {
        super.onCreate()
        // Контекст для FGS-уведомления докачки регионов (MapDownloader.progressNotification)
        MapDownloader.init(this)
        // Явная конфигурация WorkManager: executor по умолчанию + ForegroundInfo
        // с типом dataSync создаётся внутри CoroutineWorker (setForeground)
        androidx.work.WorkManager.initialize(
            this,
            Configuration.Builder().build(),
        )
    }
}