package com.example.loranav.maps

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * BUG-6 / FIX-5: Общий синхронизированный sink для файлового логирования провайдеров DEM.
 *
 * Пишет в cacheDir/download_debug.log (тот же файл, что MapDownloader.dlog).
 * Потокобезопасно через synchronized. Все провайдеры (Mapterhorn, OpenTopoData,
 * sampleGrid) получают доступ через конструктор (Context/File) и пишут сводки.
 *
 * БЕЗ спама по точкам сетки (90k строк запрещено) — только сводки:
 *  - Mapterhorn: каждый родитель z/x/y → HTTP-код/исключение, байты, результат декода;
 *  - sampleGrid: запрошенный/фактический зум, coverage, число NaN;
 *  - OpenTopoData: бюджет до/после, батчи (HTTP/исключение), breaker, coverage.
 */
object MapsDebugLog {

    private var logFile: File? = null
    private val lock = Any()
    private val dateFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    /**
     * Инициализация лог-файла. Вызывается один раз при старте MapDownloader.
     *
     * @param file файл для логирования (обычно cacheDir/download_debug.log).
     */
    fun init(file: File) {
        synchronized(lock) {
            logFile = file
            // Записываем заголовок сессии.
            runCatching {
                file.appendText("=== ${dateFormat.format(Date())} ===\n")
            }
        }
    }

    /**
     * Записать строку в лог.
     *
     * @param message сообщение для логирования.
     */
    fun log(message: String) {
        synchronized(lock) {
            val file = logFile ?: return
            runCatching {
                file.appendText(message + "\n")
            }
        }
    }

    /**
     * Записать строку в лог с префиксом источника.
     *
     * @param source имя источника (Mapterhorn, OpenTopoData, etc.).
     * @param message сообщение для логирования.
     */
    fun log(source: String, message: String) {
        log("[$source] $message")
    }

    /**
     * Записать строку в лог с временной меткой.
     *
     * @param message сообщение для логирования.
     */
    fun logWithTimestamp(message: String) {
        synchronized(lock) {
            val file = logFile ?: return
            runCatching {
                file.appendText("[${dateFormat.format(Date())}] $message\n")
            }
        }
    }

    /**
     * Закрыть лог-файл (освобождение ресурсов).
     */
    fun close() {
        synchronized(lock) {
            logFile = null
        }
    }
}