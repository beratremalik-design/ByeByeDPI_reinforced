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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.GeneratorActivity
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.orchestrator.GeneratorOrchestrator
import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
import io.github.romanvht.byedpi.generator.service.GeneratorSessionState
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpointStore
import io.github.romanvht.byedpi.generator.session.SessionCheckpoints
import io.github.romanvht.byedpi.generator.ui.BestMetrics
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.registerNotificationChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * W/K5a (этап 7): выделенный foreground-сервис сессии генерации.
 *
 * Прежде сессия жила в `viewModelScope` [io.github.romanvht.byedpi
 * .generator.ui.GeneratorViewModel]: уход с экрана, сворачивание, Doze
 * или закрытие Activity убивали многочасовую генерацию. Теперь сессию
 * выполняет сервис типа `dataSync` с WakeLock и уведомлением-прогрессом
 * (образец — [DiagnosticsService]); состояние — в синглтоне
 * [GeneratorSessionState], экран лишь подписан на него и свободно
 * пересоздаётся.
 *
 * - старт — [start] из видимой Activity (Android 12+: FGS из фона
 *   запрещён; при повторном старте при активной сессии — отказ, политика
 *   K1a/[GeneratorOrchestrator]);
 * - «Остановить» (кнопка экрана/уведомления) — [stop] → ACTION_STOP →
 *   отмена job → накопленный (partial) результат доставляется
 *   терминальным событием Cancelled (контракт Шага 6);
 * - уведомление-прогресс показывает детальный текст «Поколение X из Y ·
 *   оценено A из B» (при известном плане; иначе «Поколение X из Y») и
 *   обновляется на Started/Progress/GenerationCompleted/StrategyFound/Error;
 * - метрики лучшей стратегии после терминала — из кэша через
 *   [StrategyCache.getAny] с текущим `profileHash` ([bestMetricsFromCache]);
 * - WakeLock — PARTIAL на время сессии, release в finally;
 * - ОГРАНИЧЕНИЕ Android 15+: лимит ~6 ч на dataSync-сервисы на процесс
 *   (для длинных сессий — чекпоинты, этап 8; зафиксировано в README).
 *
 * Параметры сессии — [GenerationParams]: [start] передаёт полный набор в
 * Intent (`EXTRA_*`), [paramsFromIntent] разбирает его; неполный/старый
 * Intent → fallback на префы [readParams] (P5, этап 14), чтобы параметры
 * сессии совпадали с проверками Activity.
 */
class GeneratorService : Service() {

    companion object {
        private const val TAG = "GeneratorService"
        private const val CHANNEL = "Generator"
        private const val NOTIFICATION_ID = 9

        val ACTION_START = "${BuildConfig.APPLICATION_ID}.generator.START"
        val ACTION_STOP = "${BuildConfig.APPLICATION_ID}.generator.STOP"

        /** Активная сессия сервиса (защита от повторного ACTION_START). */
        private val sessionActive = AtomicBoolean(false)

        /** Extra «возобновить с сохранённого поколения» (K5b, этап 8). */
        const val EXTRA_RESUME = "generator_resume"

        /** Признак того, что параметры сессии переданы в Intent (этап 1 волны 2). */
        const val EXTRA_PARAMS_PRESENT = "generator_params_present"
        const val EXTRA_POPULATION = "generator_population"
        const val EXTRA_GENERATIONS = "generator_generations"
        const val EXTRA_MUTATION = "generator_mutation"
        const val EXTRA_CROSSOVER = "generator_crossover"
        const val EXTRA_ELITISM = "generator_elitism"
        const val EXTRA_TARGET = "generator_target"
        const val EXTRA_CONCURRENCY = "generator_concurrency"

        /**
         * Запуск сессии генерации (из видимой Activity; K5a).
         * [resume] = true — продолжить с чекпоинта (K5b); false — с нуля
         * (старый чекпоинт удаляется).
         *
         * Параметры [params] передаются в Intent целиком (этап 1 волны 2):
         * сервис не перечитывает префы повторно, если они пришли из UI,
         * поэтому параметры сессии совпадают с теми, по которым Activity
         * считала бюджет/совместимость чекпоинта. Fallback на префы —
         * [paramsFromIntent] == null (старый Intent без extras).
         */
        fun start(context: Context, params: GenerationParams = GenerationParams(), resume: Boolean = false) {
            if (sessionActive.get()) {
                Log.i(TAG, "start ignored: generator session already active")
                return
            }
            val intent = Intent(context, GeneratorService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESUME, resume)
                .putExtra(EXTRA_PARAMS_PRESENT, true)
                .putExtra(EXTRA_POPULATION, params.populationSize)
                .putExtra(EXTRA_GENERATIONS, params.generations)
                .putExtra(EXTRA_MUTATION, params.mutationRate)
                .putExtra(EXTRA_CROSSOVER, params.crossoverRate)
                .putExtra(EXTRA_ELITISM, params.elitism)
                .putExtra(EXTRA_TARGET, params.targetFitness)
                .putExtra(EXTRA_CONCURRENCY, params.concurrency)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start generator session", e)
                GeneratorSessionState.sessionEnded()
            }
        }

        /**
         * Разбор [GenerationParams] из Intent, собранного [start]: null —
         * Marker отсутствует или набор extras неполный (тогда сервис
         * использует fallback [readParams] из префов).
         */
        internal fun paramsFromIntent(intent: Intent?): GenerationParams? {
            if (intent == null || !intent.getBooleanExtra(EXTRA_PARAMS_PRESENT, false)) return null
            if (!intent.hasExtra(EXTRA_POPULATION) ||
                !intent.hasExtra(EXTRA_GENERATIONS) ||
                !intent.hasExtra(EXTRA_MUTATION) ||
                !intent.hasExtra(EXTRA_CROSSOVER) ||
                !intent.hasExtra(EXTRA_ELITISM) ||
                !intent.hasExtra(EXTRA_TARGET) ||
                !intent.hasExtra(EXTRA_CONCURRENCY)
            ) {
                return null
            }
            return GenerationParams(
                populationSize = intent.getIntExtra(EXTRA_POPULATION, 0),
                generations = intent.getIntExtra(EXTRA_GENERATIONS, 0),
                mutationRate = intent.getDoubleExtra(EXTRA_MUTATION, 0.0),
                crossoverRate = intent.getDoubleExtra(EXTRA_CROSSOVER, 0.0),
                elitism = intent.getIntExtra(EXTRA_ELITISM, 0),
                targetFitness = intent.getFloatExtra(EXTRA_TARGET, 0f),
                concurrency = intent.getIntExtra(EXTRA_CONCURRENCY, 0),
            )
        }

        /** Остановка сессии (кнопка экрана/уведомления) — ACTION_STOP. */
        fun stop(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, GeneratorService::class.java).setAction(ACTION_STOP),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to deliver generator stop", e)
            }
        }

        val isSessionActive: Boolean get() = sessionActive.get()
    }

    /**
     * Точки инъекции Robolectric-тестов сервиса (этап 3 волны 2): production-
     * значения создают настоящие оркестратор/кэш и Default-диспетчер; тесты
     * подменяют их фейками без Mockito. Контракт сервиса не меняется.
     */
    internal var orchestratorFactory: (Context) -> GeneratorOrchestrator =
        { GeneratorOrchestrator(it) }
    internal var cacheProvider: (Context) -> StrategyCache =
        { StrategyCache.forContext(it) }
    internal var sessionDispatcher: CoroutineDispatcher = Dispatchers.Default

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sessionJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastStartId = 0
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, CHANNEL, R.string.gen_channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // FGS-контракт Android 12+: если сервис поднят через
        // startForegroundService (START/STOP/повторный старт), startForeground
        // обязан быть вызван до stopSelfResult — даже для ACTION_STOP без
        // активной сессии (иначе ForegroundServiceDidNotStartInTimeException).
        startForegroundNow()
        when (intent?.action) {
            ACTION_START -> {
                if (!sessionActive.compareAndSet(false, true)) {
                    Log.i(TAG, "ACTION_START ignored: session already active")
                    finishService()
                    return START_NOT_STICKY
                }
                runSession(intent, intent.getBooleanExtra(EXTRA_RESUME, false))
            }
            ACTION_STOP -> stopSession()
            else -> if (sessionJob == null) finishService()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        sessionJob?.cancel()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------- сессия

    /**
     * Выполнение сессии в scope сервиса: события → [GeneratorSessionState]
     * + уведомление; после терминала — метрики карточки из кэша; finally —
     * страховка sessionEnded, снятие WakeLock, стоп сервиса.
     */
    private fun runSession(intent: Intent?, resumeRequested: Boolean) {
        sessionJob = scope.launch(sessionDispatcher) {
            var profileHash = ""
            try {
                val orchestrator = orchestratorFactory(applicationContext)
                profileHash = orchestrator.currentProfileHash()
                val store = SessionCheckpointStore.forContext(applicationContext)
                val params = paramsFromIntent(intent) ?: readParams()
                // K5b (этап 8): возобновление — только при совместимости
                // чекпоинта (сеть/профиль/параметры); несовместимый/битый —
                // с нуля. Свежий старт удаляет старый чекпоинт.
                val resumeCheckpoint: SessionCheckpoint? = if (resumeRequested) {
                    val cp = store.load()
                    if (cp == null) {
                        // Битый/нечитаемый чекпоинт (или файла нет): подчистить
                        // файл и начать с нуля, чтобы он не копился.
                        store.delete()
                        null
                    } else {
                        val fingerprint = withContext(Dispatchers.IO) {
                            NetworkFingerprint.current(applicationContext)
                        }
                        if (SessionCheckpointStore.isCompatible(
                                cp, fingerprint, profileHash, params,
                            )
                        ) {
                            cp
                        } else {
                            Log.i(TAG, "checkpoint incompatible — starting fresh")
                            store.delete()
                            null
                        }
                    }
                } else {
                    store.delete()
                    null
                }
                val checkpoints: SessionCheckpoints = object : SessionCheckpoints {
                    override fun save(checkpoint: SessionCheckpoint): Boolean = store.save(checkpoint)
                    override fun delete(): Boolean = store.delete()
                }
                orchestrator.run(
                    params,
                    onEvent = { event ->
                        GeneratorSessionState.applyEvent(event)
                        updateNotification(event)
                    },
                    resume = resumeCheckpoint,
                    checkpoints = checkpoints,
                )
            } catch (e: Exception) {
                // run() не бросает (кроме отмены корутины); сюда попадают
                // крахи инфраструктуры вокруг сессии — понятная ошибка.
                if (!destroyed) {
                    Log.e(TAG, "Generator session crashed", e)
                    GeneratorSessionState.applyEvent(
                        GenerationEvent.Error(
                            "Сессия генерации прервана: ${e.message ?: e.javaClass.simpleName}",
                            e,
                        ),
                    )
                }
            } finally {
                GeneratorSessionState.sessionEnded()
                withContext(NonCancellable) { loadBestMetricsFromCache(profileHash) }
                sessionActive.set(false)
                releaseWakeLock()
                if (!destroyed) finishService()
            }
        }
    }

    /**
     * Параметры сессии из префов (P5, этап 14): чистая
     * [GenerationParams.fromPrefs] над default-SharedPreferences —
     * настройки влияют на запуск, битые значения → дефолты §5.
     */
    private fun readParams(): GenerationParams {
        val prefs = applicationContext.getPreferences()
        return GenerationParams.fromPrefs { key -> prefs.getString(key, null) }
    }

    private fun stopSession() {
        if (destroyed) return
        if (sessionJob == null) {
            finishService()
            return
        }
        sessionJob?.cancel()
    }

    /**
     * Прогресс-бары карточки после терминала (§8): метрики лучшей стратегии
     * из кэша (локальный JSON, без сети; NonCancellable-семантика — даже
     * при отмене сессии бары досчитаются). Выбор записи — [StrategyCache.getAny]
     * с текущим [profileHash] (совпадающий профиль приоритетнее прочих).
     */
    private suspend fun loadBestMetricsFromCache(profileHash: String) {
        try {
            val state = GeneratorSessionState.state.value
            val cache = cacheProvider(applicationContext)
            val metrics = withContext(Dispatchers.IO) {
                bestMetricsFromCache(cache, state.bestCli, profileHash)
            } ?: return
            GeneratorSessionState.setBestMetrics(metrics)
        } catch (e: Exception) {
            Log.w(TAG, "Best metrics load failed", e)
        }
    }

    // -------------------------------------------------- сервис/уведомление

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
            Log.e(TAG, "Failed to show generator notification", e)
        }
    }

    private fun updateNotification(event: GenerationEvent) {
        if (destroyed) return
        when (event) {
            is GenerationEvent.Started,
            is GenerationEvent.Progress,
            is GenerationEvent.GenerationCompleted,
            is GenerationEvent.StrategyFound,
            is GenerationEvent.Error,
            -> try {
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIFICATION_ID, notification())
            } catch (_: Exception) {
            }
            else -> {}
        }
    }

    /** Уведомление-прогресс; internal — для Robolectric-тестов контракта. */
    internal fun notification(): Notification {
        val value = GeneratorSessionState.state.value
        val progress = if (value.totalCandidates > 0) {
            getString(
                R.string.gen_notification_progress_detail,
                value.currentGeneration,
                value.totalGenerations,
                value.evaluatedCandidates,
                value.totalCandidates,
            )
        } else if (value.totalGenerations > 0) {
            getString(R.string.gen_notification_progress, value.currentGeneration, value.totalGenerations)
        } else {
            getString(R.string.gen_notification_progress, 0, 0)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.gen_notification_title))
            .setContentText(progress)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, GeneratorActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                0, getString(R.string.gen_notification_stop),
                PendingIntent.getService(
                    this, 0,
                    Intent(this, GeneratorService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        wakeLock = try {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ByeByeDPI:generator").apply {
                setReferenceCounted(false)
                // Разумный предел на случай потерянного release (сессии
                // измеряются десятками минут — 8 ч больше любого сценария).
                acquire(8 * 60 * 60 * 1000L)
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
        sessionJob = null
        releaseWakeLock()
        try {
            @Suppress("DEPRECATION")
            stopForeground(true)
            stopSelfResult(lastStartId)
        } catch (_: Exception) {
        }
    }
}

/**
 * Метрики карточки для [cli] из кэша с учётом [profileHash] (этап 1
 * волны 2): приоритет у записи совпадающего профиля, иначе — последняя
 * не-stale ([StrategyCache.getAny]); null — нет CLI/записи. Ошибки кэша
 * не бросает (getAny возвращает null), вызывающий код только логирует.
 */
internal suspend fun bestMetricsFromCache(
    cache: StrategyCache,
    cli: String?,
    profileHash: String,
): BestMetrics? {
    val bestCli = cli ?: return null
    val entry = cache.getAny(bestCli, profileHash) ?: return null
    return BestMetrics(https = entry.result.https, videoStart = entry.result.videoStart)
}
