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
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.random.Random

class TestService : Service() {

    companion object {
        private const val TAG = "TestService"
        private const val CHANNEL = "Proxy test"
        private const val RESULTS_FILE = "proxy_test_results.json"
        private const val NOTIFICATION_ID = 4
        /**
         * U5: источник стратегий — только пак 30 (SOURCE_PACK) или свой
         * список пользователя (usercommands). Старый asset-список из 60
         * стратегий оригинального приложения удалён.
         */
        const val SOURCE_PACK = TestSettings.SOURCE_PACK
        const val SOURCE_USER = TestSettings.SOURCE_USER
        const val EXTRA_SOURCE = "extra_source"
        private val mutableState = MutableStateFlow(TestState())
        private val resultsLock = Any()
        val state: StateFlow<TestState> = mutableState.asStateFlow()
        val isRunning: Boolean
            get() = state.value.isRunning

        fun start(context: Context) {
            start(context, null)
        }

        /**
         * @param sourceOverride источник этого прогона (например SOURCE_PACK
         * для автоподбора); не меняет настройки пользователя.
         */
        fun start(context: Context, sourceOverride: String?) {
            if (isRunning) return
            // D-5/2 (план §4): запоминаем Activity, начавшую прогон, —
            // при полном провале диалог «Все стратегии провалились»
            // показывается ТОЛЬКО если прогон запущен с экрана; тихие/
            // программные пути (автозапуск, контекст не Activity) ведут
            // себя как прежде — без диалога.
            AutopilotManager.noteRunActivity(context)
            ServiceManager.refresh(context)
            val previous = state.value
            mutableState.value = previous.copy(
                runId = previous.runId + 1,
                isRunning = true,
                isStopping = false,
                currentStrategy = 0,
                failed = false,
                wasInterrupted = false,
            )
            try {
                val intent = Intent(context, TestService::class.java).setAction(START_ACTION)
                if (sourceOverride != null) intent.putExtra(EXTRA_SOURCE, sourceOverride)
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                mutableState.value = previous.copy(failed = true)
                Log.e(TAG, "Failed to start proxy tests", e)
            }
        }

        fun stop() {
            if (!isRunning) return
            mutableState.value = state.value.copy(isStopping = true)
        }

        suspend fun awaitStopped() {
            state.first { !it.isRunning }
        }

        suspend fun loadResults(context: Context) {
            val previous = state.value
            if (previous.isLoaded || previous.isRunning) return
            val app = context.applicationContext
            val loaded = withContext(Dispatchers.IO) {
                val results = try {
                    synchronized(resultsLock) {
                        AtomicFile(File(app.filesDir, RESULTS_FILE)).openRead().bufferedReader().use { reader ->
                            val type = object : TypeToken<List<StrategyResult>>() {}.type
                            Gson().fromJson<List<StrategyResult>>(reader, type) ?: emptyList()
                        }
                    }
                } catch (_: Exception) {
                    emptyList()
                }
                previous.copy(
                    isLoaded = true,
                    strategies = results,
                    wasInterrupted = app.getPreferences().getBoolean("is_test_running", false),
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (mutableState.compareAndSet(previous, loaded)) {
                    app.getPreferences().edit { putBoolean("is_test_running", false) }
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val engineMutex = Mutex()
    private var engine: NativeEngine? = null
    private var testJob: Job? = null
    private var lastStartId = 0
    private var destroyed = false
    private var notifiedStrategy = -1
    private var notifiedCompleted = -1
    /** Источник стратегий текущего прогона (из intent extra), см. EXTRA_SOURCE. */
    private var sourceOverride: String? = null

    override fun onCreate() {
        super.onCreate()
        registerNotificationChannel(this, CHANNEL, R.string.title_test)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            START_ACTION -> {
                try {
                    sourceOverride = intent?.getStringExtra(EXTRA_SOURCE)
                    startForeground()
                    if (!isRunning) {
                        @Suppress("DEPRECATION")
                        stopForeground(true)
                        stopSelfResult(startId)
                    } else if (testJob == null) {
                        startTesting()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to show proxy test notification", e)
                    if (testJob == null) {
                        mutableState.value = state.value.copy(isRunning = false, isStopping = false, failed = true)
                        stopSelfResult(startId)
                    } else {
                        stop()
                    }
                }
            }
            STOP_ACTION -> {
                stop()
                if (testJob == null) stopSelfResult(startId)
            }
            else -> if (testJob == null) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (testJob != null) stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun startTesting() {
        val previous = state.value.copy(isRunning = false, isStopping = false)
        testJob = scope.launch(start = CoroutineStart.LAZY) {
            val testingJob = coroutineContext.job
            var settings: TestSettings? = null
            var currentStrategy: StrategyResult? = null
            var prepared = false
            var failed = false
            val strategies = mutableListOf<StrategyResult>()
            val stopWatcher = launch {
                try {
                    state.first { it.isStopping }
                    testingJob.cancel()
                } finally {
                    stopEngine()
                }
            }

            try {
                if (state.value.isStopping) {
                    throw CancellationException("Proxy test stopped")
                }
                val options = withContext(Dispatchers.IO) { loadSettings() }
                settings = options
                if (options.sites.isEmpty()) {
                    Toast.makeText(this@TestService, R.string.test_settings_domain_empty, Toast.LENGTH_LONG).show()
                    return@launch
                }
                Log.i(TAG, "Proxy test source=${options.source}, strategies=${options.commands.size}, sites=${options.sites.size}")
                strategies.addAll(options.commands.mapIndexed { index, command ->
                    StrategyResult(command = command, code = options.codes.getOrNull(index))
                })
                prepared = true
                getPreferences().edit(commit = true) { putBoolean("is_test_running", true) }
                publish(strategies, 0)
                ServiceManager.waitStop()
                val configurations = withContext(Dispatchers.IO) {
                    options.commands.map { command ->
                        runCatching { testConfiguration(this@TestService, command, options.host, options.port) }
                    }
                }

                for ((index, strategy) in strategies.withIndex()) {
                    ensureActive()
                    // D-4/2 (план §6): скан-бюджет — порог 1500 соединений
                    // диагностики за час требует подтверждения продолжения;
                    // «Остановить» завершает прогон корректно — результаты
                    // сохраняются, pickBest по отсканированному (§1.1)
                    if (!ScanBudget.gate(applicationContext)) break
                    currentStrategy = strategy
                    strategy.totalRequests = options.sites.size * options.requestsCount
                    publish(strategies, index + 1)
                    val configuration = configurations[index].getOrNull()
                    if (configuration == null || !checkStrategy(strategy, strategies, configuration, options)) {
                        resetStrategyResult(strategy, options)
                    }
                    strategy.isCompleted = true
                    publish(strategies)
                    saveResults(strategies)
                    stopEngine()
                    currentStrategy = null
                    delay(options.delaySec * 500L)
                    // D-4/2 (план §6): паузы 3–10 с случайно между стратегиями
                    // скана — default ON (тумблер «Паузы между стратегиями
                    // скана»); живой кейс скан-бана 40-стратегийного теста
                    // (план §1.4). Эталонная диагностика идёт мимо (см. ниже)
                    if (index < strategies.lastIndex &&
                        getPreferences().getBoolean(ScanBudget.KEY_SCAN_PAUSES, true)
                    ) {
                        delay(Random.nextLong(ScanBudget.PAUSE_MIN_MS, ScanBudget.PAUSE_MAX_EXCLUSIVE_MS))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to run proxy tests", e)
                failed = true
            } finally {
                stopWatcher.cancel()
                withContext(NonCancellable) {
                    mutableState.value = state.value.copy(isStopping = true)
                    settings?.let { options ->
                        currentStrategy?.takeIf { !it.isCompleted }?.let {
                            resetStrategyResult(it, options)
                            it.isCompleted = true
                        }
                    }
                    stopEngine()
                    if (prepared) {
                        try {
                            saveResults(strategies)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to save proxy test results", e)
                            failed = true
                        }
                        getPreferences().edit(commit = true) { putBoolean("is_test_running", false) }
                    }
                    testJob = null
                    // W-fix1 (смартфон-тест 30.11): сброс состояния делаем ДО
                    // автоподбора. Прежний порядок (сброс в самом конце)
                    // приводил к тому, что колбэк автоподбора ->
                    // connectAfterRun -> ServiceManager.handleAction выходил
                    // по guard'у «TestService.isRunning» и включение VPN
                    // после автоподбора молча терялось: «тест, окончание —
                    // и всё».
                    mutableState.value = if (prepared) TestState(
                        runId = previous.runId,
                        isLoaded = true,
                        strategies = snapshot(strategies),
                        failed = failed,
                    ) else previous.copy(failed = failed)
                    // D2/W5: по завершении прогона — автоподбор лучшей
                    // стратегии; полный контур (кнопка «Автоподбор»)
                    // заканчивается включением VPN/Proxy.
                    // D-2 (план v7.2 §1.1): колбэк завершения — при ЛЮБОМ
                    // источнике прогона (пак или свой список). Раньше гейт
                    // «source == SOURCE_PACK» при включённом тумблере «свой
                    // список стратегий» молча глушил весь контур: профиль
                    // сети не писался, флаг автоподбора не обновлялся, VPN
                    // не включался. Вызов идёт ДО stopForeground:
                    // TestService ещё foreground — окно FGS-старта для
                    // сервиса движка открыто (Android 12+). Одиночный X2 и
                    // Проба идут мимо TestService — профиль не пишут (как и
                    // прежде, контроль здоровья ≠ подбор).
                    if (prepared) {
                        try {
                            AutopilotManager.onTestRunCompleted(
                                this@TestService, snapshot(strategies), settings?.source ?: SOURCE_PACK,
                            )
                        } catch (e: Exception) {
                            Log.e(TAG, "Autopilot failed to apply results", e)
                        }
                    }
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                    stopSelfResult(lastStartId)
                }
            }
        }
        testJob?.start()
    }

    private suspend fun checkStrategy(
        strategy: StrategyResult,
        strategies: List<StrategyResult>,
        configuration: Configuration,
        settings: TestSettings,
    ): Boolean {
        return try {
            val current = startEngine(configuration)
            supervisorScope {
                val engineExit = async { current.awaitExit() }
                val check = async {
                    delay(settings.delaySec * 500L)
                    val host = when (configuration.host) {
                        "0.0.0.0" -> "127.0.0.1"
                        "::", "[::]" -> "::1"
                        else -> configuration.host
                    }
                    SiteCheckUtils(host, configuration.port).checkSitesAsync(
                        sites = settings.sites,
                        requestsCount = settings.requestsCount,
                        requestTimeout = settings.requestTimeout,
                        concurrentRequests = settings.requestLimit,
                        fullLog = true,
                        onSiteChecked = { site, successCount, countRequests ->
                            // D-4/2 (план §6): учёт соединений диагностики —
                            // скан-бюджет 1500/час распространяется на все
                            // прогоны диагностики (W-R4)
                            ScanBudget.add(this@TestService, countRequests)
                            withContext(Dispatchers.Main.immediate) {
                                strategy.currentProgress += countRequests
                                strategy.successCount += successCount
                                strategy.siteResults.add(SiteResult(site, successCount, countRequests))
                                publish(strategies)
                            }
                        }
                    )
                    true
                }
                try {
                    select {
                        engineExit.onAwait { false }
                        check.onAwait { it }
                    }
                } finally {
                    engineExit.cancel()
                    check.cancel()
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (state.value.isStopping) throw CancellationException("Proxy test stopped")
            Log.e(TAG, "Proxy test engine failed", e)
            Toast.makeText(this, getString(R.string.failed_to_start, Sender.Proxy.name), Toast.LENGTH_SHORT).show()
            false
        }
    }

    private suspend fun startEngine(configuration: Configuration): NativeEngine {
        if (state.value.isStopping) throw CancellationException("Proxy test stopped")
        val current = NativeEngine(applicationContext, Mode.Proxy, foreground = false)
        engine = current
        current.start(configuration)
        return current
    }

    private suspend fun stopEngine() = withContext(NonCancellable) {
        engineMutex.withLock {
            val current = engine ?: return@withLock
            var stopFailed = false
            while (true) {
                try {
                    current.stop()
                    engine = null
                    break
                } catch (e: Exception) {
                    if (!stopFailed) Log.e(TAG, "Failed to stop proxy test engine", e)
                    stopFailed = true
                    delay(500)
                }
            }
        }
    }

    private fun loadSettings(): TestSettings {
        val prefs = getPreferences()
        val userCommands = prefs.getBoolean("byedpi_proxytest_usercommands", false)
        // U5: только пак 30 или свой список пользователя; asset-список
        // старых стратегий удалён.
        // D-2 (план v7.2 §1.1): при включённом тумблере «свой список»
        // ЛЮБОЙ прогон (включая кнопку «Автоподбор», чья intent-метка
        // SOURCE_PACK) идёт по своему списку — и это теперь штатный путь,
        // а не тихий сбой: контур завершения (профиль / флаг автоподбора /
        // автоподключение) работает при любом источнике — см. колбэк
        // [AutopilotManager.onTestRunCompleted] в finally-блоке прогона.
        val source = if (userCommands) SOURCE_USER else (sourceOverride ?: SOURCE_PACK)
        val sniValue = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val content = when (source) {
            // D-5/2 (план §4): свой список читается из OwnList (ключ
            // byedpi_own_list: только ВКЛЮЧЕННЫЕ записи; миграция со
            // старого ключа при первом чтении, fallback-чтение — защита
            // кривых апгрейдов). {sni} подставляется ниже, как раньше.
            SOURCE_USER -> OwnList.effectiveCommands(prefs)
            else -> DefaultStrategyPack.PACK.joinToString("\n")
        }
        val commands = content.replace("{sni}", "\"${sniValue}\"").lines().map { it.trim() }.filter { it.isNotEmpty() }
        // U5: коды пака (A1..C10) присваиваются по индексу — сопоставлением
        // строк больше не занимаемся (см. StrategyCodes.displayFor).
        val codes = when (source) {
            SOURCE_PACK -> commands.map { substituted ->
                // U5: прямое совпадение (стратегии без {sni}), затем
                // восстановление плейсхолдера (стратегии с {sni}).
                val index = DefaultStrategyPack.PACK.indexOf(substituted)
                    .takeIf { it >= 0 }
                    ?: DefaultStrategyPack.PACK.indexOf(substituted.replace("\"$sniValue\"", "{sni}"))
                index.takeIf { it >= 0 }?.let { StrategyCodes.codeFor(it) }
            }
            else -> List(commands.size) { null }
        }
        val host = prefs.getStringNotNull("byedpi_proxy_ip", "127.0.0.1")
        val port = prefs.getIntStringNotNull("byedpi_proxy_port", 1080)
        val delaySec = prefs.getIntStringNotNull("byedpi_proxytest_delay", 1).coerceAtLeast(0)
        val requestsCount = prefs.getIntStringNotNull("byedpi_proxytest_requests", 1).coerceAtLeast(1)
        val requestTimeout = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5).coerceAtLeast(1)
        val requestLimit = prefs.getIntStringNotNull("byedpi_proxytest_limit", 20).coerceAtLeast(1)
        DomainListUtils.syncLists(this)
        return TestSettings(DomainListUtils.getActiveDomains(this).toList(), commands, codes, host, port,
            delaySec, requestsCount, requestTimeout, requestLimit, source)
    }

    private fun resetStrategyResult(strategy: StrategyResult, settings: TestSettings) {
        strategy.successCount = 0
        strategy.currentProgress = 0
        strategy.siteResults.clear()
        strategy.siteResults.addAll(settings.sites.map { SiteResult(it, 0, settings.requestsCount) })
    }

    private fun snapshot(strategies: List<StrategyResult>): List<StrategyResult> =
        strategies.map { it.copy(siteResults = it.siteResults.toMutableList()) }

    private suspend fun saveResults(strategies: List<StrategyResult>) {
        val results = snapshot(strategies)
        withContext(Dispatchers.IO) {
            synchronized(resultsLock) {
                val file = AtomicFile(File(filesDir, RESULTS_FILE))
                val output = file.startWrite()
                try {
                    output.write(gson.toJson(results).toByteArray(Charsets.UTF_8))
                    file.finishWrite(output)
                } catch (e: Exception) {
                    file.failWrite(output)
                    throw e
                }
            }
        }
    }

    private fun publish(strategies: List<StrategyResult>, currentStrategy: Int = state.value.currentStrategy) {
        mutableState.value = state.value.copy(isLoaded = true, strategies = snapshot(strategies), currentStrategy = currentStrategy)
        val completed = strategies.count { it.isCompleted }
        if (!destroyed && (notifiedStrategy != currentStrategy || notifiedCompleted != completed)) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
            notifiedStrategy = currentStrategy
            notifiedCompleted = completed
        }
    }

    private fun notification(): Notification {
        val value = state.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.title_test))
            .setContentText(getString(R.string.test_process, value.currentStrategy, value.strategies.size))
            .setProgress(value.strategies.size, value.strategies.count { it.isCompleted }, value.currentStrategy == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, TestActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, getString(R.string.test_stop), PendingIntent.getService(this, 0,
                Intent(this, TestService::class.java).setAction(STOP_ACTION), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    private fun startForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
        notifiedStrategy = state.value.currentStrategy
        notifiedCompleted = state.value.strategies.count { it.isCompleted }
    }
}
