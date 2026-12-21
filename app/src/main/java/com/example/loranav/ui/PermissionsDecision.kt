package com.example.loranav.ui

/**
 * Чистое решение о runtime-разрешениях (без Android — тестируется на JVM).
 *
 * WHY: логика «что запрашивать и что считать выданным» ранее жила внутри
 * Activity и была непроверяемой. Полевой провал режима поиска возник именно
 * здесь: FINE запрашивался в одиночку, а btOk считался как `result.filterKeys{BT}.all{}`,
 * что даёт «пустую истину» = true, когда BT-ключей в ответе диалога нет.
 * Вынесено в чистые функции, чтобы регрессия была поймана юнит-тестом.
 */
object PermissionsDecision {

    /**
     * Нужна ли пара геолокационных разрешений в запросе.
     *
     * WHY: FINE + COARSE запрашиваются ОДНИМ запросом, если не выдан хотя бы
     * один. На Android 12+ (targetSdk 31+) диалог «Приблизительное / Точное»
     * система показывает только когда запрошены оба, а FINE в одиночку
     * трактуется как approximate и точный фикс не выдаётся. Полевой провал:
     * GNSS-фиксы не приходили вовсе, точки журнала не копились — стрелка прыгала.
     *
     * @param fineGranted выдан ли ACCESS_FINE_LOCATION
     * @param coarseGranted выдан ли ACCESS_COARSE_LOCATION
     */
    fun neededLocationPair(
        fineGranted: Boolean,
        coarseGranted: Boolean,
    ): Boolean = !fineGranted || !coarseGranted

    /**
     * Выданы ли BT-разрешения для типа FGS connectedDevice.
     *
     * Считаем от ФАКТИЧЕСКИ выданных, а не от карты ответа диалога: «ключа нет
     * в result» ≠ «разрешение выдано». Пустая истина от `all{}` на пустом
     * наборе вела к FGS без BLUETOOTH_CONNECT → SecurityException на Android 14+.
     */
    fun btOk(btConnectGranted: Boolean, btScanGranted: Boolean): Boolean =
        btConnectGranted || btScanGranted

    /**
     * Хватит ли выданных разрешений для геолокации В НАВИГАЦИЮ.
     *
     * Именно FINE: COARSE-only даёт точность ~км, уходит в engine.ownCoarse
     * (порог MAX_OWN_ACCURACY_M) и в одометрию/журнал не идёт — молча
     * пеленговать по нему нельзя.
     */
    fun locationOkForNavigation(fineGranted: Boolean): Boolean = fineGranted

    /**
     * «Приблизительное» местоположение: COARSE выдан, FINE нет.
     * Требует баннера с переходом в настройки (включить «Точное»).
     */
    fun isApproximateOnly(fineGranted: Boolean, coarseGranted: Boolean): Boolean =
        coarseGranted && !fineGranted

    /**
     * Тип foreground-сервиса по фактически выданным разрешениям:
     *  - BT выданы → connectedDevice (иначе SecurityException);
     *  - точная геолокация → location (без него requestLocationUpdates
     *    отваливается на Android 14+);
     *  - ничего → FGS не стартовать (сервис живёт только по bind).
     *
     * @return true — сервис можно поднимать в foreground.
     */
    fun canStartForeground(bt: Boolean, loc: Boolean): Boolean = bt || loc
}