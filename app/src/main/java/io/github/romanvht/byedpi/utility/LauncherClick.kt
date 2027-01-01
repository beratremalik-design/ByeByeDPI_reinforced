package io.github.romanvht.byedpi.utility

import android.content.Intent

/**
 * A (план 2027-01-01 §1): чистая логика обработки клика по иконке
 * лончера (холодный старт или возврат в существующую задачу).
 *
 * [isLauncherIntent] — фильтр «запуск именно с лончера»: ACTION_MAIN +
 * CATEGORY_LAUNCHER (или CATEGORY_LEANBACK_LAUNCHER — Android TV) и НЕ
 * возврат из Recents (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY). Прочие
 * интенты — уведомление, возврат из TestActivity (CLEAR_TOP|SINGLE_TOP),
 * QS_TILE_PREFERENCES, системные диалоги VpnService — лончерным кликом
 * не считаются: движок для них не перезапускается (прежнее поведение).
 *
 * [resolveLauncherAction] — решение по клику (приоритет: фоновая задача
 * > состояние движка): активная фоновая задача (TestService /
 * DiagnosticsService / GeneratorService) движок не трогает — тост;
 * работающий движок перезапускается; остановленный — запускается.
 */
object LauncherClick {

    /** Решение по лончерному клику (см. [resolveLauncherAction]). */
    enum class Action {
        /** Идёт фоновая задача — движок не трогаем, показать тост. */
        SHOW_TASK_TOAST,

        /** Движок работает — перезапустить (с учётом режима/VPN). */
        RESTART,

        /** Движок остановлен — запустить. */
        START,
    }

    /**
     * Интент — запуск с лончера (клик по иконке, не возврат из Recents).
     */
    fun isLauncherIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action != Intent.ACTION_MAIN) return false
        val hasLauncher = intent.hasCategory(Intent.CATEGORY_LAUNCHER) ||
            intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        return hasLauncher && !fromHistory
    }

    /**
     * Решение по клику: фоновая задача важнее состояния движка (прогон
     * теста/диагностики/генерации нельзя ломать перезапуском) —
     * SHOW_TASK_TOAST; иначе работающий движок → RESTART, остановленный
     * → START. Чистая функция — покрыта юнит-тестом.
     */
    fun resolveLauncherAction(backgroundTaskRunning: Boolean, engineActive: Boolean): Action =
        when {
            backgroundTaskRunning -> Action.SHOW_TASK_TOAST
            engineActive -> Action.RESTART
            else -> Action.START
        }
}
