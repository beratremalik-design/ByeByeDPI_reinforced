package io.github.romanvht.byedpi.utility

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.receiver.ScanBudgetReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * D-4/2 (план v7.2 §6): гигиена скана — скан-бюджет + паузы.
 *
 * Скан-бюджет: счётчик соединений диагностики за час (окно от первого
 * соединения после сброса; переживает рестарт процесса — prefs). Порог
 * [THRESHOLD] = 1500 соединений: на границе окна (между стратегиями /
 * прогонами) прогон ПАУЗИРУЕТ и запрашивает подтверждение продолжения —
 * диалог в открытой активности ([ask] + [observeDialog]) или уведомление
 * с кнопками ([ScanBudgetReceiver]). «Продолжить» — окно подтверждается
 * (в пределах часа вопрос не повторяется); «Остановить» (или тишина
 * [ASK_TIMEOUT_MS]) — прогон завершается корректно: скан сохраняет
 * отсканированное (pickBest по отсканированному), эталонная диагностика
 * прекращается как по кнопке «Стоп» (данные не сохраняются).
 *
 * Паузы (§6): 3–10 с случайно между стратегиями автоподбора — default ON
 * ([KEY_SCAN_PAUSES]; изменение решения 10.12 «default OFF»: у
 * пользователя живой кейс скан-бана 40-стратегийного теста, план §1.4).
 * Эталонный X2 пака 30 — БЕЗ пауз: тумблер [KEY_DIAG_PAUSES] default OFF,
 * тайминг эталона байт-в-байт прежний (приёмка P12 сохраняется).
 */
object ScanBudget {
    private const val TAG = "ScanBudget"

    /** Тумблер «Паузы между стратегиями скана» (автоподбор) — default ON. */
    const val KEY_SCAN_PAUSES = "byedpi_scan_pauses"

    /** Тумблер «Паузы в эталонной диагностике» (полный пак) — default OFF. */
    const val KEY_DIAG_PAUSES = "byedpi_diag_pauses"

    /** Порог соединений диагностики за час (план §6, решение Q9). */
    const val THRESHOLD = 1500

    /** Нижняя/верхняя граница случайной паузы между стратегиями, мс. */
    const val PAUSE_MIN_MS = 3_000L
    const val PAUSE_MAX_EXCLUSIVE_MS = 10_001L

    private const val WINDOW_MS = 60L * 60 * 1000

    /** Ожидание ответа на подтверждение, если диалог показать некому. */
    private const val ASK_TIMEOUT_MS = 10L * 60 * 1000

    private const val KEY_WINDOW_START = "byedpi_scan_budget_window"
    private const val KEY_COUNT = "byedpi_scan_budget_count"
    private const val KEY_CONFIRMED = "byedpi_scan_budget_confirmed"

    private const val CHANNEL = "ScanBudget"
    const val NOTIFICATION_ID = 7

    /** Запрос подтверждения продолжения — для диалогов активностей. */
    data class Ask(val id: Int, val count: Int, val threshold: Int)

    private val askFlow = MutableStateFlow<Ask?>(null)
    val ask: StateFlow<Ask?> = askFlow.asStateFlow()

    private val lock = Any()
    private var askId = 0
    private var pending: CompletableDeferred<Boolean>? = null

    private fun refreshWindowLocked(prefs: android.content.SharedPreferences): Long {
        val now = System.currentTimeMillis()
        var window = prefs.getLong(KEY_WINDOW_START, 0)
        if (window == 0L || now - window > WINDOW_MS) {
            window = now
            prefs.edit {
                putLong(KEY_WINDOW_START, window)
                putInt(KEY_COUNT, 0)
                putLong(KEY_CONFIRMED, 0)
            }
        }
        return window
    }

    /** Учёт соединений диагностики ([count] — соединения одной проверки). */
    fun add(context: Context, count: Int) {
        if (count <= 0) return
        try {
            val prefs = context.applicationContext.getPreferences()
            synchronized(lock) {
                refreshWindowLocked(prefs)
                prefs.edit { putInt(KEY_COUNT, prefs.getInt(KEY_COUNT, 0) + count) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Scan budget accounting failed", e)
        }
    }

    /**
     * Врата бюджета — вызывается МЕЖДУ стратегиями/прогонами. Порог не
     * набран или окно уже подтверждено — мгновенно true; иначе пауза и
     * запрос подтверждения. @return true — продолжать, false — «Остановить».
     */
    suspend fun gate(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = app.getPreferences()
        try {
            synchronized(lock) {
                val window = refreshWindowLocked(prefs)
                val total = prefs.getInt(KEY_COUNT, 0)
                if (total < THRESHOLD) return true
                if (prefs.getLong(KEY_CONFIRMED, 0) == window) return true
                Log.w(TAG, "Scan budget threshold reached ($total/$THRESHOLD) — asking for confirmation")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Scan budget check failed — continuing", e)
            return true
        }

        val total = prefs.getInt(KEY_COUNT, THRESHOLD)
        val deferred = CompletableDeferred<Boolean>()
        val currentAsk: Ask
        synchronized(lock) {
            askId += 1
            currentAsk = Ask(askId, total, THRESHOLD)
            pending = deferred
            askFlow.value = currentAsk
        }
        showAskNotification(app, total)

        val proceed = withTimeoutOrNull(ASK_TIMEOUT_MS) { deferred.await() } ?: false
        synchronized(lock) {
            pending = null
            askFlow.value = null
        }
        hideAskNotification(app)

        if (proceed) {
            // Подтверждение действует до конца часового окна
            synchronized(lock) { refreshWindowLocked(prefs) }
            prefs.edit { putLong(KEY_CONFIRMED, prefs.getLong(KEY_WINDOW_START, 0)) }
            Log.i(TAG, "Scan budget: continuation confirmed — the window proceeds")
        } else {
            Log.i(TAG, "Scan budget: run stopped (user choice or timeout)")
        }
        return proceed
    }

    /** Ответ на запрос подтверждения (кнопка диалога или уведомления). */
    fun respond(continueRun: Boolean) {
        synchronized(lock) { pending?.complete(continueRun) }
    }

    /**
     * D-4/2: диалог подтверждения в активности (главное окно / Подбор /
     * Диагностика). Показывается по потоку [ask]; dismiss невозможен
     * (setCancelable false) — только «Продолжить»/«Остановить».
     */
    fun observeDialog(activity: androidx.appcompat.app.AppCompatActivity) {
        var shownId = 0
        activity.lifecycleScope.launchWhenStarted {
            ask.collect { value ->
                if (value == null || value.id == shownId) return@collect
                shownId = value.id
                androidx.appcompat.app.AlertDialog.Builder(activity)
                    .setTitle(R.string.budget_dialog_title)
                    .setMessage(
                        activity.getString(
                            R.string.budget_dialog_message, value.count, value.threshold,
                        )
                    )
                    .setPositiveButton(R.string.budget_continue) { _, _ -> respond(true) }
                    .setNegativeButton(R.string.budget_stop) { _, _ -> respond(false) }
                    .setCancelable(false)
                    .show()
            }
        }
    }

    private fun showAskNotification(context: Context, count: Int) {
        try {
            registerNotificationChannel(context, CHANNEL, R.string.budget_channel)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val continueIntent = Intent(context, ScanBudgetReceiver::class.java)
                .setAction(ScanBudgetReceiver.ACTION_CONTINUE)
            val stopIntent = Intent(context, ScanBudgetReceiver::class.java)
                .setAction(ScanBudgetReceiver.ACTION_STOP)
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.budget_dialog_title))
                .setContentText(
                    context.getString(R.string.budget_notif_text, count, THRESHOLD)
                )
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(
                    0, context.getString(R.string.budget_continue),
                    PendingIntent.getBroadcast(
                        context, 0, continueIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                )
                .addAction(
                    0, context.getString(R.string.budget_stop),
                    PendingIntent.getBroadcast(
                        context, 1, stopIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                )
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to show scan budget notification", e)
        }
    }

    private fun hideAskNotification(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }
}
