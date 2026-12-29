package com.example.loranav.core

/**
 * v5.1 (§3.6): чистый анти-флик гейт hotcold-кандидата стрелки.
 *
 * ## Полевое основание (session-20261228)
 *
 * На 2-сэмпловых DIST-окнах дельта качается ±5–9 дБ каждые 12–24 с
 * (burst/мультипат). APPROACH↔RECEDE flip разворачивает стрелку
 * курс↔bestCell почти на 180°: все 5 прыжков >120° полевого лога были
 * вне ZONE_GUIDE.
 *
 * ## Контракт
 *
 *  - первое появление направления — [observe] возвращает true (задержки нет)
 *    и фиксирует направление;
 *  - продолжение того же направления — true (задержки нет);
 *  - СМЕНА направления (APPROACH↔RECEDE, в обе стороны) — false, пока не
 *    наберётся [CONFIRM_DELTA] (2) подряд однонаправленных дельт нового
 *    направления; после подтверждения — true и направление обновляется;
 *  - FLAT никогда не ведёт (false) и направление НЕ занимает: незавершённая
 *    серия flip'а прерывается.
 *
 * ## Область действия (правка 2)
 *
 * Гейт влияет ТОЛЬКО на hotcold-кандидата стрелки (поле [ArrowInputs.hotColdState]
 * и прод-ветку HOT_COLD в [NavigatorEngine.updateBlind]). Внутренние
 * счётчики движка (regimeRecedeStreak — инвалидация hold, proxEnter/proxExit/
 * nearRssi streaks) читают состояние трекера напрямую и гейтом НЕ гейтятся:
 * гейт — на границе входов [RegimeArbiter], а не внутри движка.
 *
 * ## Арифметика окна
 *
 * Флип-дельта считается №1 из [CONFIRM_DELTA] = 2: окно гейта = один
 * пакетный интервал (~12 с) < REGIME_HOLD_TTL_MS (20 с) — стрелка на hold
 * (янтарный пунктир) не успевает провалиться в «НЕТ ПЕЛЕНГА» за время
 * подтверждения. Если считать флип-дельту №0 и ждать ещё две — окно 24 с
 * больше бюджета hold, и дырка в стрелке гарантирована.
 *
 * ## Тестируемость
 *
 * Чистый класс: ни Android API, ни зависимостей от движка/трекера.
 * [observe] — единственный мутирующий метод; [allowed] — чистое чтение.
 */
class HotColdFlipGate(
    private val confirmDelta: Int = CONFIRM_DELTA,
) {

    /** Последнее направление, которым вёл стрелку hotcold (null — не было). */
    var lastLeadState: HotColdTracker.State? = null
        private set

    /** Подряд однонаправленных дельт НОВОГО направления (0 — flip'а нет). */
    var flipStreak: Int = 0
        private set

    /**
     * Кандидат НОВОГО направления текущей незавершённой серии: серия
     * прерывается не только FLAT, но и дельтой ДРУГОГО направления,
     * чем накопленный кандидат (иначе возврат на старое направление
     * во время чужой серии ошибочно продолжал бы её счёт).
     */
    private var flipPending: HotColdTracker.State? = null

    /**
     * Разрешён ли hotcold-кандидат для состояния [state] ПРЯМО СЕЙЧАС.
     * Чистое чтение: не двигает счётчики. FLAT запрещён всегда; первое
     * появление и продолжение ведущего — без задержки; смена — только
     * после серии [confirmDelta] подтверждений.
     *
     * Возврат на старое направление (lead != state) подпадает под ветку
     * серии И НЕ под «продолжение ведущего»: направление [state] не есть
     * ведущее, поэтому это observation flip'а на [state] — счёт
     * [flipPending] сохраняется (см. [observe]).
     */
    fun allowed(state: HotColdTracker.State): Boolean = when {
        state == HotColdTracker.State.FLAT -> false
        lastLeadState == null -> true
        lastLeadState == state && (flipPending == null || flipPending == lastLeadState) -> true
        flipStreak >= confirmDelta -> true
        else -> false
    }

    /**
     * Зафиксировать НАБЛЮДЁННОЕ состояние трекера (вызывается тиком,
     * ЕДИНАЯ точка). Возвращает [allowed] для ЭТОГО ЖЕ вызова — то есть
     * наблюдение №2 нового направления уже РАЗБЛОКИРОВАНО (направление
     * фиксируется ЗДЕСЬ ЖЕ, до следующего тика).
     *
     * Следствие для прод-порядка в NavigatorEngine.updateRegime: входы
     * (arrowInputs → debugSnapshot) должны собираться ПОСЛЕ observe —
     * иначе сим-колонка и прод увидели бы «подтверждение» на тик позже
     * реального решения гейта (production/replay parity, правка 1).
     * Безопасность отложенного решения обеспечена областью действия
     * (правка 2): гейт не трогает побочные счётчики, hold-бюджет 20 с
     * покрывает окно подтверждения ~12 с.
     */
    fun observe(state: HotColdTracker.State): Boolean {
        if (state == HotColdTracker.State.FLAT) {
            flipStreak = 0
            flipPending = null
            return false
        }
        val lead = lastLeadState
        if (lead == null) {
            // Первое появление: ведём и фиксируем направление.
            lastLeadState = state
            flipStreak = 0
            flipPending = null
            return true
        }
        if (lead == state) {
            /* Продолжение ведущего направления. ВАЖНО: если параллельно
               идёт незавершённая flip-серия на ДРУГОГО кандидата
               (flipPending != lead), то эта дельта — НЕ продолжение
               ведущего, а observation flip'а на [state] (сценарий RETURN
               между дельтами чужого flip'а): уходим в счёт серии ниже,
               где flipPending сменится на [state]. Только «чистое»
               продолжение (своей серии нет) — ведём сразу. */
            if (flipPending == null || flipPending == lead) return true
        }
        /* Смена направления: серия НОВОГО направления = 1 + (текущий
           streak, если накопленный кандидат — ТОТ ЖЕ самый; иначе 0 и
           кандидат меняется). Наблюдение №1 (0→1) решение ЗАКРЫТО; №2
           (1→2 ≥ confirmDelta) РАЗБЛОКИРОВАНО и направление фиксируется
           в этом же вызове. Окно гейта = один интервал ~12 с <
           REGIME_HOLD_TTL_MS 20 с. */
        flipStreak = if (flipPending == state) flipStreak + 1 else 1
        flipPending = state
        if (flipStreak >= confirmDelta) {
            lastLeadState = state
            flipStreak = 0
            flipPending = null
            return true
        }
        return false
    }

    /** Сброс: смена маяка/режима/потеря связи — направление не помним. */
    fun reset() {
        lastLeadState = null
        flipStreak = 0
        flipPending = null
    }

    companion object {
        /**
         * Подряд однонаправленных дельт, подтверждающих СМЕНУ направления
         * (APPROACH↔RECEDE). Флип-дельта — №1 из 2 (арифметика окна —
         * в KDoc класса): окно гейта ~12 с < REGIME_HOLD_TTL_MS 20 с.
         */
        const val CONFIRM_DELTA = 2
    }
}