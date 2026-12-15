package com.example.loranav

import android.app.Application

class NavApp : Application() {
    // Здесь можно инициализировать глобальные зависимости;
    // Meshtastic SDK не требует Application-хуков (storage — InMemory в LinkManager).
}