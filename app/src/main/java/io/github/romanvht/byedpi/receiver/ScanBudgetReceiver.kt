package io.github.romanvht.byedpi.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.romanvht.byedpi.utility.ScanBudget

/**
 * D-4/2 (план v7.2 §6): кнопки «Продолжить»/«Остановить» в уведомлении
 * скан-бюджета — путь подтверждения, когда открытых активностей нет
 * (экран выключен, приложение свёрнуто). Диалог в активностях идёт
 * параллельно ([ScanBudget.observeDialog]).
 */
class ScanBudgetReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
            ACTION_CONTINUE -> ScanBudget.respond(true)
            ACTION_STOP -> ScanBudget.respond(false)
        }
    }

    companion object {
        const val ACTION_CONTINUE = "io.github.romanvht.byedpi.action.SCAN_BUDGET_CONTINUE"
        const val ACTION_STOP = "io.github.romanvht.byedpi.action.SCAN_BUDGET_STOP"
    }
}
