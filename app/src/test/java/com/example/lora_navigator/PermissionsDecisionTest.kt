package com.example.lora_navigator

import com.example.loranav.ui.PermissionsDecision
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Решение о runtime-разрешениях (регрессия «режим поиска перестал работать»).
 *
 * Полевой провал: в AndroidManifest был объявлен только ACCESS_FINE_LOCATION,
 * и запрос FINE в одиночку на Android 12+ система трактовала как
 * «приблизительное местоположение» — точный фикс не выдавался, GNSS-подписка
 * в сервисе вечно ретраилась, точки журнала не копились, стрелка прыгала.
 */
class PermissionsDecisionTest {

    /**
     * Геолокация запрашивается ПАРЫ: если не выдан хотя бы один из FINE/COARSE —
     * добавляем оба. Иначе система не предложит точный фикс.
     */
    @Test
    fun locationRequestedAsFineAndCoarsePair() {
        assertTrue(
            "FINE в одиночку — оба в запрос",
            PermissionsDecision.neededLocationPair(fineGranted = false, coarseGranted = false),
        )
        assertTrue(
            "только FINE выдан — COARSE нужно допросить",
            PermissionsDecision.neededLocationPair(fineGranted = true, coarseGranted = false),
        )
        assertTrue(
            "только COARSE выдан — FINE нужно допросить",
            PermissionsDecision.neededLocationPair(fineGranted = false, coarseGranted = true),
        )
        assertFalse(
            "оба выданы — геолокацию не трогаем",
            PermissionsDecision.neededLocationPair(fineGranted = true, coarseGranted = true),
        )
    }

    /**
     * btOk считается от ФАКТИЧЕСКИ выданных, а не от «пустой истины» карты
     * ответа диалога: пустой filterKeys{BT}.all{} = true вёл к FGS типа
     * connectedDevice без BLUETOOTH_CONNECT → SecurityException на Android 14+.
     */
    @Test
    fun btOkRequiresActuallyGrantedPermission() {
        assertFalse("ничего не выдано — btOk=false", PermissionsDecision.btOk(false, false))
        assertTrue("CONNECT выдан", PermissionsDecision.btOk(true, false))
        assertTrue("SCAN выдан", PermissionsDecision.btOk(false, true))
        assertTrue("выданы оба", PermissionsDecision.btOk(true, true))
    }

    /**
     * Для навигации нужен именно ТОЧНЫЙ фикс: COARSE-only (~км точности)
     * уходит в ownCoarse и в журнал не попадает — пеленговать по нему молча
     * нельзя, иначе пользователь снова видит прыгающую стрелку без фиксов.
     */
    @Test
    fun navigationRequiresFineOnly() {
        assertTrue(PermissionsDecision.locationOkForNavigation(fineGranted = true))
        assertFalse("COARSE-only не годится для навигации", PermissionsDecision.locationOkForNavigation(false))
    }

    /** «Приблизительное» = COARSE выдан, FINE нет → нужен баннер «Precise». */
    @Test
    fun approximateOnlyDetected() {
        assertTrue(
            "COARSE без FINE — approximate",
            PermissionsDecision.isApproximateOnly(fineGranted = false, coarseGranted = true),
        )
        assertFalse("FINE есть — не approximate", PermissionsDecision.isApproximateOnly(true, true))
        assertFalse("FINE без COARSE — не наш кейс", PermissionsDecision.isApproximateOnly(true, false))
        assertFalse("ничего не выдано — не approximate", PermissionsDecision.isApproximateOnly(false, false))
    }

    /** FGS поднимаем, если выдано хотя бы одно из разрешений. */
    @Test
    fun foregroundStartableWithEitherPermission() {
        assertFalse("ничего — FGS не стартуем", PermissionsDecision.canStartForeground(false, false))
        assertTrue("только BT", PermissionsDecision.canStartForeground(true, false))
        assertTrue("только локация", PermissionsDecision.canStartForeground(false, true))
        assertTrue("оба", PermissionsDecision.canStartForeground(true, true))
    }
}