package com.example.loranav.core

/**
 * v5.8 ч.2: политика взаимного исключения транспортов.
 *
 * Исключение ВЗАИМНОЕ НА УРОВНЕ ПРИЛОЖЕНИЯ: прошивка пеленгатора держит
 * USB и BLE одновременно, поэтому решение «подключаться/переключаться»
 * принимает приложение, а не прошивка. Pure-функция: все зависимости
 * — аргументы, ни StateFlow, ни Android.
 */
object TransportPolicy {

    enum class Transport { BLE, USB }

    sealed class Action {
        /** Никаких действий. */
        object NONE : Action()

        /** Предложить пользователю переключиться на [transport] (toast), НЕ коннектить. */
        data class TOAST_AVAILABLE(val transport: Transport) : Action()

        /** Повторить подключение к тому же транспорту (hard-lock, retry). */
        object RETRY_SAME : Action()

        /** Атомарно переключиться на [transport]. */
        data class ATOMIC_SWITCH(val transport: Transport) : Action()
    }

    /**
     * @param statusConnected есть ли живой линк (любого транспорта).
     * @param lock текущий транспорт-лок оператора (null = нет лока).
     * @param hardLock жёсткий лок: пользователь подтвердил связь с этим узлом
     *  (link.ownNode != null) — автоподключение не должно уводить на другой транспорт.
     * @param retryCount число текущих подряд неудач retry того же транспорта.
     * @param otherAttached подключён ли физически ВТОРОЙ транспорт.
     * @param otherEnumerated виден ли второй транспорт в enum (для retry-гейта).
     */
    fun transportDecision(
        statusConnected: Boolean,
        lock: Transport?,
        hardLock: Boolean,
        retryCount: Int,
        otherAttached: Boolean,
        otherEnumerated: Boolean,
    ): Action = when {
        // Линк жив И второй транспорт физически подключён → только предложение.
        statusConnected && otherAttached ->
            Action.TOAST_AVAILABLE(otherOf(lock))
        // Линк жив и явной команды switch нет → молчим.
        statusConnected -> Action.NONE
        // Линка нет: hard-lock + второй транспорт виден → до 3 повторов.
        !statusConnected && lock != null && hardLock && otherEnumerated &&
            retryCount < MAX_RETRY_SAME -> Action.RETRY_SAME
        // Линка нет: soft-lock — оператор рулит сам, не лезем.
        !statusConnected && lock != null && !hardLock -> Action.NONE
        // Линка нет, лока нет, второй транспорт на месте → предлагаем.
        !statusConnected && lock == null && otherAttached ->
            Action.TOAST_AVAILABLE(otherOf(lock))
        else -> Action.NONE
    }

    /** Второй транспорт относительно [t] (t==null → BLE как транспорт по умолчанию). */
    private fun otherOf(t: Transport?): Transport =
        if (t == Transport.USB) Transport.BLE else Transport.USB

    /**
     * v5.8.1 S3: действие при DETACH USB-кабеля. Был USB-лок — атомарный
     * возврат на BLE (если станция забондена), иначе молча сбрасываем локи.
     * transportDecision НЕ трогаем — только добавление (инвариант v5.8.1).
     *
     * @param hadUsbLock был ли ручной/стартовый лок на USB в момент detach.
     * @param bleBonded есть ли забондированная BLE-станция для возврата.
     */
    fun usbDetachAction(hadUsbLock: Boolean, bleBonded: Boolean): Action = when {
        hadUsbLock && bleBonded -> Action.ATOMIC_SWITCH(Transport.BLE)
        else -> Action.NONE
    }

    /**
     * v5.8.2: честная диагностика выключенного BT-радио. null — радио
     * включено (диагностика не нужна). Pure: transportDecision НЕ трогаем.
     */
    fun bleRadioDiagnostic(adapterEnabled: Boolean, bondedCount: Int): String? =
        if (adapterEnabled) null
        else if (bondedCount > 0)
            "Bluetooth выключен (авиарежим?) — включите радио: автоподключение BLE продолжится само"
        else "Bluetooth выключен — включите радио для BLE"

    /**
     * Решение при физическом ATTACH USB-кабеля. `alreadyUsbConnected` —
     * живой линк УЖЕ по USB (не «линк жив» вообще: живой BLE-линк —
     * CONNECT_USB, switchToUsb сам решит атомарный switch vs прямой
     * connect). `switchInProgress` — единственный guard против дублей
     * (U1: intent-filter + usbAttachReceiver). Флаг авто-подключения сюда
     * не входит — он читается в сервисе до вызова политики.
     */
    enum class UsbAttachDecision { CONNECT_USB, REQUEST_PERMISSION, IGNORE }

    fun usbAttachAction(
        isCandidate: Boolean,
        hasPermission: Boolean,
        alreadyUsbConnected: Boolean,
        switchInProgress: Boolean,
    ): UsbAttachDecision = when {
        alreadyUsbConnected || switchInProgress || !isCandidate -> UsbAttachDecision.IGNORE
        hasPermission -> UsbAttachDecision.CONNECT_USB
        else -> UsbAttachDecision.REQUEST_PERMISSION
    }

    /** Лимит повторов retry того же транспорта. */
    const val MAX_RETRY_SAME = 3
}