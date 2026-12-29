package io.github.romanvht.byedpi.services

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.DiagnosticsActivity
import io.github.romanvht.byedpi.utility.DiagnosticStorage
import io.github.romanvht.byedpi.utility.DiagnosticsEngine
import io.github.romanvht.byedpi.utility.registerNotificationChannel
import io.github.romanvht.byedpi.utility.ScanBudgetStoppedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * W1: выделенный foreground-сервис диагностики (закрывает п.8 «полный
 * пак прерывается»).
 *
 * Прежде прогон X2 жил в lifecycleScope [DiagnosticsActivity]: уход с
 * экрана, поворот экрана или переход системы в Doze убивали job
 * «ближе к середине» (5–8 минут от старта; пак 30×2 идёт 7–15 минут).
 * Теперь сканирование выполняет сервис типа dataSync с wake lock и
 * уведомлением-прогрессом; результат возвращается через синглтон-state,
 * Activity лишь подписана на него и может свободно пересоздаваться.
 *
 * «Стоп» (кнопка на экране или действие в уведомлении) отменяет job —
 * собранные данные не сохраняются, как если бы запуска не было
 * (прежняя семантика сохранена).
 *
 * Указатель последнего сохранения персистится в prefs самим
 * [DiagnosticStorage.saveReport], поэтому после рестарта процесса
 * «Открыть папку с тестом» продолжает работать (вторая половина п.8).
 */
class DiagnosticsService : Service() {

    /** Вид прогона: одиночный X2 или полный пак 30×2. */
    enum class Kind { SINGLE, FULLPACK }

    /**
     * Состояние прогона для UI ([DiagnosticsActivity] и баннер
     * «Идёт тестирование» на главном экране, п.3).
     */
    data class RunState(
        val runId: Int = 0,
        val kind: Kind? = null,
        val isRunning: Boolean = false,
        val isStopping: Boolean = false,
        /** Метка этапа из движка («Сбор окружения…», «Чекер…»). */
        val stage: String = "",
        /** Прогресс полного пака: стратегия N из total, прогон r из rt. */
        val strategyOrdinal: Int = 0,
        val strategyTotal: Int = 0,
        val runNumber: Int = 0,
        val runTotal: Int = 0,
        /** Выполнено прогонов пака (для прогресс-бара). */
        val runsDone: Int = 0,
        val runsTotal: Int = 0,
        /** Результаты последнего завершённого прогона. */
        val finished: Boolean = false,
        /** Текст отчёта (только одиночный X2; полотно пака в UI не выводится). */
        val report: String? = null,
        val saved: DiagnosticStorage.SavedScan? = null,
        val saveFailed: Boolean = false,
        /** Остановлено пользователем — данные очищены. */
        val stopped: Boolean = false,
        val error: String? = null,
    ) {
        /** Текст этапа для уведомления/баннера/строки статуса. */
        fun progressText(context: Context): String = when {
            kind == Kind.FULLPACK && strategyTotal > 0 ->
                context.getString(
                    R.string.diag_banner_progress,
                    strategyOrdinal, strategyTotal, runNumber, runTotal,
                )
            stage.isNotBlank() -> stage
            isRunning -> context.getString(R.string.diag_progress_engine)
            else -> ""
        }
    }

    companion object {
        private const val TAG = "DiagnosticsService"
        private const val CHANNEL = "Diagnostics"
        private const val NOTIFICATION_ID = 6

        const val ACTION_START_SINGLE = "diag_start_single"
        const val ACTION_START_FULLPACK = "diag_start_fullpack"
        const val ACTION_STOP = "diag_stop"

        // extras одиночного X2
        const val EXTRA_COMMAND = "diag_command"
        const val EXTRA_DISPLAY_CODE = "diag_display_code"
        const val EXTRA_SOURCE_LABEL = "diag_source_label"
        const val EXTRA_IS_CUSTOM = "diag_is_custom"
        const val EXTRA_USE_RUNNING_ENGINE = "diag_use_running_engine"

        private val mutableState = MutableStateFlow(RunState())

        /** Синглтон-state: переживает пересоздание Activity. */
        val state: StateFlow<RunState> = mutableState.asStateFlow()

        val isRunning: Boolean
            get() = state.value.isRunning

        /** Одиночный X2 выбранной/своей стратегии (параметры — в intent). */
        fun startSingle(
            context: Context,
            command: String,
            displayCode: String,
            sourceLabel: String,
            isCustom: Boolean,
            useRunningEngine: Boolean,
        ) {
            val intent = Intent(context, DiagnosticsService::class.java)
                .setAction(ACTION_START_SINGLE)
                .putExtra(EXTRA_COMMAND, command)
                .putExtra(EXTRA_DISPLAY_CODE, displayCode)
                .putExtra(EXTRA_SOURCE_LABEL, sourceLabel)
                .putExtra(EXTRA_IS_CUSTOM, isCustom)
                .putExtra(EXTRA_USE_RUNNING_ENGINE, useRunningEngine)
            start(context, intent, Kind.SINGLE)
        }

        /** Полный пак 30 стратегий ×2. */
        fun startFullPack(context: Context) {
            start(
                context,
                Intent(context, DiagnosticsService::class.java)
                    .setAction(ACTION_START_FULLPACK),
                Kind.FULLPACK,
            )
        }

        /** Стоп: данные прогона не сохраняются (как если бы запуска не было). */
        fun stop(context: Context) {
            if (!isRunning) return
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DiagnosticsService::class.java).setAction(ACTION_STOP),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to deliver stop", e)
            }
        }

        private fun start(context: Context, intent: Intent, kind: Kind) {
            if (isRunning) return
            val previous = state.value
            mutableState.value = RunState(runId = previous.runId + 1, kind = kind, isRunning = true)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start diagnostics", e)
                mutableState.value = state.value.copy(
                    isRunning = false,
                    finished = true,
                    error = e.message ?: e.javaClass.simpleName,
                )
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastStartId = 0
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, CHANNEL, R.string.diag_channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START_SINGLE -> {
                startForegroundNow()
                runSingle(
                    command = intent.getStringExtra(EXTRA_COMMAND).orEmpty(),
                    displayCode = intent.getStringExtra(EXTRA_DISPLAY_CODE).orEmpty(),
                    sourceLabel = intent.getStringExtra(EXTRA_SOURCE_LABEL).orEmpty(),
                    isCustom = intent.getBooleanExtra(EXTRA_IS_CUSTOM, false),
                    useRunningEngine = intent.getBooleanExtra(EXTRA_USE_RUNNING_ENGINE, false),
                )
            }
            ACTION_START_FULLPACK -> {
                startForegroundNow()
                runFullPack()
            }
            ACTION_STOP -> stopRun()
            else -> if (runJob == null) finishService()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        runJob?.cancel()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- прогоны ----------

    private fun runSingle(
        command: String,
        displayCode: String,
        sourceLabel: String,
        isCustom: Boolean,
        useRunningEngine: Boolean,
    ) {
        val kind = if (isCustom) DiagnosticStorage.Kind.CUSTOM else DiagnosticStorage.Kind.ONE
        val fileName = if (isCustom) "report_custom.txt" else "report_$displayCode.txt"
        runJob = scope.launch {
            try {
                val report = DiagnosticsEngine.runX2Single(
                    applicationContext,
                    command,
                    displayCode,
                    sourceLabel,
                    isCustom,
                    useRunningEngine,
                ) { stage ->
                    mutableState.value = state.value.copy(stage = stage)
                    updateNotification()
                }
                if (destroyed) return@launch
                if (state.value.isStopping) throw CancellationException("Diagnostics stopped")
                saveAndFinish(kind, fileName, report)
            } catch (e: ScanBudgetStoppedException) {
                // K3 (этап 4): отказ скан-бюджета — типизированная «остановка»,
                // не ошибка: ручная диагностика сохраняет привычное поведение.
                handleCancellation()
            } catch (e: CancellationException) {
                handleCancellation()
            } catch (e: Exception) {
                handleFailure(e)
            } finally {
                finishService()
            }
        }
    }

    private fun runFullPack() {
        runJob = scope.launch {
            try {
                val report = DiagnosticsEngine.runX2FullPack(
                    applicationContext,
                    { stage ->
                        mutableState.value = state.value.copy(stage = stage)
                        updateNotification()
                    },
                    { ordinal, strategyTotal, run, runTotal ->
                        mutableState.value = state.value.copy(
                            strategyOrdinal = ordinal,
                            strategyTotal = strategyTotal,
                            runNumber = run,
                            runTotal = runTotal,
                            runsDone = (ordinal - 1) * runTotal + run - 1,
                            runsTotal = strategyTotal * runTotal,
                        )
                        updateNotification()
                    },
                )
                if (destroyed) return@launch
                if (state.value.isStopping) throw CancellationException("Diagnostics stopped")
                // Полотно на ~1800 строк в интерфейс не выводим — только файл
                mutableState.value = state.value.copy(report = null)
                saveAndFinish(DiagnosticStorage.Kind.ALL, "pack_x2.txt", report)
                Toast.makeText(this@DiagnosticsService, R.string.diag_fullpack_finished, Toast.LENGTH_LONG).show()
            } catch (e: ScanBudgetStoppedException) {
                // K3 (этап 4): отказ скан-бюджета — типизированная «остановка»,
                // не ошибка: ручная диагностика сохраняет привычное поведение.
                handleCancellation()
            } catch (e: CancellationException) {
                handleCancellation()
            } catch (e: Exception) {
                handleFailure(e)
            } finally {
                finishService()
            }
        }
    }

    private fun saveAndFinish(kind: DiagnosticStorage.Kind, fileName: String, report: String) {
        val saved = DiagnosticStorage.saveReport(applicationContext, kind, fileName, report)
        if (saved != null) {
            mutableState.value = state.value.copy(
                isRunning = false,
                finished = true,
                report = if (kind == DiagnosticStorage.Kind.ALL) null else report,
                saved = saved,
            )
        } else {
            mutableState.value = state.value.copy(
                isRunning = false,
                finished = true,
                report = if (kind == DiagnosticStorage.Kind.ALL) null else report,
                saveFailed = true,
            )
            Toast.makeText(this, R.string.diag_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    // ---------- остановка/сбои ----------

    private fun stopRun() {
        if (destroyed) return
        if (runJob == null) {
            finishService()
            return
        }
        mutableState.value = state.value.copy(isStopping = true)
        updateNotification()
        runJob?.cancel()
    }

    private fun handleCancellation() {
        if (destroyed) return
        // данные не сохранены — как если бы запуска не было
        mutableState.value = state.value.copy(
            isRunning = false,
            isStopping = false,
            stopped = true,
            stage = "",
            report = null,
            saved = null,
        )
    }

    private fun handleFailure(e: Exception) {
        if (destroyed) return
        Log.e(TAG, "Diagnostics run failed", e)
        mutableState.value = state.value.copy(
            isRunning = false,
            finished = true,
            error = e.message ?: e.javaClass.simpleName,
        )
    }

    // ---------- сервис/уведомление ----------

    private fun startForegroundNow() {
        acquireWakeLock()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification())
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show diagnostics notification", e)
        }
    }

    private fun updateNotification() {
        if (runJob == null || destroyed) return
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, notification())
        } catch (_: Exception) {
        }
    }

    private fun notification(): Notification {
        val value = state.value
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.diagnostics))
            .setContentText(value.progressText(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, DiagnosticsActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .addAction(
                0, getString(R.string.diag_stop),
                PendingIntent.getService(
                    this, 0,
                    Intent(this, DiagnosticsService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )
        if (value.kind == Kind.FULLPACK && value.runsTotal > 0) {
            builder.setProgress(value.runsTotal, value.runsDone, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        wakeLock = try {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ByeByeDPI:diag").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Wake lock unavailable", e)
            null
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun finishService() {
        runJob = null
        releaseWakeLock()
        try {
            @Suppress("DEPRECATION")
            stopForeground(true)
            stopSelfResult(lastStartId)
        } catch (_: Exception) {
        }
    }
}
