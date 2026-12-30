package io.github.romanvht.byedpi.services

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.preference.PreferenceManager
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationOutcome
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.orchestrator.GeneratorOrchestrator
import io.github.romanvht.byedpi.generator.search.Individual
import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.service.GeneratorSessionState
import io.github.romanvht.byedpi.generator.session.CheckpointIndividual
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpointStore
import io.github.romanvht.byedpi.generator.session.SessionCheckpoints
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.ui.SessionMessage
import io.github.romanvht.byedpi.generator.x2.X2Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.io.File

/**
 * Robolectric-тесты жизненного цикла [GeneratorService] (этап 3 волны 2):
 * - параметры сессии из Intent и fallback на префы (шаг 1.1);
 * - события → [GeneratorSessionState] + уведомление-прогресс (шаг 1.3);
 * - метрики карточки из профиль-зависимого кэша (шаг 1.2);
 * - отмена ACTION_STOP и доставка терминала Cancelled;
 * - холодный ACTION_STOP с foreground до остановки (шаг 1.4);
 * - удаление чекпоинта при свежем старте и несовместимом/битом resume.
 *
 * Без сети и реального X2: [FakeOrchestrator] подменяет оркестратор через
 * тестовые швы 3.1, диспетчер — [Dispatchers.Unconfined], кэш — во временной
 * папке. Ожидания — только с таймаутом (без Thread.sleep).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ru")
class GeneratorServiceRobolectricTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ServiceController<GeneratorService>>()

    @Before
    fun setUp() {
        GeneratorSessionState.reset()
        ShadowPowerManager.clearWakeLocks()
        val nm = app.getSystemService(NotificationManager::class.java)!!
        nm.cancelAll()
        shadowOf(nm).setNotificationsEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        while (shadowOf(app).nextStartedService != null) {
            // drain: очередь запусков могла остаться от соседнего теста
        }
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        File(app.filesDir, "generator").deleteRecursively()
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.destroy() } }
        controllers.clear()
        runBlocking {
            withTimeoutOrNull(5_000) {
                while (GeneratorService.isSessionActive) delay(10)
            }
        }
        GeneratorSessionState.reset()
        app.getSystemService(NotificationManager::class.java)?.cancelAll()
        ShadowPowerManager.clearWakeLocks()
        File(app.filesDir, "generator").deleteRecursively()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
    }

    // ------------------------------------------------------------ 3.2 тесты

    @Test
    fun start_passesParamsViaIntent() = runBlocking {
        val params = GenerationParams(
            populationSize = 9,
            generations = 6,
            mutationRate = 0.15,
            crossoverRate = 0.25,
            elitism = 3,
            targetFitness = 0.7f,
            concurrency = 1,
        )
        GeneratorService.start(app, params, resume = false)

        val intent = shadowOf(app).nextStartedService
        assertNotNull("startForegroundService должен быть вызван", intent)
        intent!!
        assertEquals(GeneratorService.ACTION_START, intent.action)
        assertFalse(intent.getBooleanExtra(GeneratorService.EXTRA_RESUME, true))
        assertTrue(intent.getBooleanExtra(GeneratorService.EXTRA_PARAMS_PRESENT, false))
        assertEquals(params.populationSize, intent.getIntExtra(GeneratorService.EXTRA_POPULATION, -1))
        assertEquals(params.generations, intent.getIntExtra(GeneratorService.EXTRA_GENERATIONS, -1))
        assertEquals(params.mutationRate, intent.getDoubleExtra(GeneratorService.EXTRA_MUTATION, -1.0), 0.0)
        assertEquals(params.crossoverRate, intent.getDoubleExtra(GeneratorService.EXTRA_CROSSOVER, -1.0), 0.0)
        assertEquals(params.elitism, intent.getIntExtra(GeneratorService.EXTRA_ELITISM, -1))
        assertEquals(params.targetFitness, intent.getFloatExtra(GeneratorService.EXTRA_TARGET, -1f), 0f)
        assertEquals(params.concurrency, intent.getIntExtra(GeneratorService.EXTRA_CONCURRENCY, -1))
        assertEquals(params, GeneratorService.paramsFromIntent(intent))

        val fake = completedFake()
        val service = installService(fake, tempCache())
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
        awaitSessionIdle()

        assertEquals(params, fake.capturedParams)
        assertNull(fake.capturedResume)
        assertEquals(1, shadowOf(service).stopSelfResultId)
        assertFalse(GeneratorService.isSessionActive)
    }

    @Test
    fun start_withoutParamsExtra_fallsBackToPrefs() = runBlocking {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putString(GenerationParams.PREF_POPULATION, "10")
            .putString(GenerationParams.PREF_GENERATIONS, "7")
            .putString(GenerationParams.PREF_MUTATION, "не-число")
            .putString(GenerationParams.PREF_CROSSOVER, "0.4")
            .putString(GenerationParams.PREF_ELITISM, "1")
            .putString(GenerationParams.PREF_TARGET, "0.7")
            .commit()

        val fake = completedFake()
        val service = installService(fake, tempCache())
        val intent = Intent(app, GeneratorService::class.java)
            .setAction(GeneratorService.ACTION_START)
        assertNull(GeneratorService.paramsFromIntent(intent))
        service.onStartCommand(intent, 0, 1)
        awaitSessionIdle()

        assertEquals(
            GenerationParams(
                populationSize = 10,
                generations = 7,
                mutationRate = 0.2,
                crossoverRate = 0.4,
                elitism = 1,
                targetFitness = 0.7f,
                concurrency = 1,
            ),
            fake.capturedParams,
        )
    }

    @Test
    fun eventsUpdateStateAndNotification() = runBlocking {
        val result = searchResult(cli = "cli", fitness = 0.5f, generations = 1)
            .copy(importanceLowConfidence = true)
        val gate = CompletableDeferred<Unit>()
        val fake = FakeOrchestrator(
            context = app,
            events = listOf(
                GenerationEvent.Started(
                    populationSize = 10,
                    generations = 5,
                    targetFitness = 0.85f,
                    seedsSupplied = 0,
                    cacheEntries = 0,
                    networkFingerprint = "fp",
                ),
                GenerationEvent.Progress(
                    generation = 0,
                    evaluatedInGeneration = 1,
                    totalInGeneration = 10,
                    evaluatedTotal = 1,
                    cacheHits = 0,
                    x2Runs = 1,
                    errorCount = 0,
                    bestFitness = -1f,
                    elapsedMs = 10,
                ),
                GenerationEvent.GenerationCompleted(
                    generation = 0,
                    bestFitness = 0.5f,
                    bestCli = "cli",
                    importance = mapOf("split" to 0.7),
                    importanceLowConfidence = true,
                ),
                GenerationEvent.StrategyFound(
                    generation = 0,
                    fitness = 0.5f,
                    cli = "cli",
                    fromCache = false,
                ),
                GenerationEvent.Completed(result),
            ),
            outcome = GenerationOutcome.Completed(result),
            gateAfterIndex = 1,
            gate = gate,
        )
        val service = installService(fake, tempCache())
        service.onStartCommand(startIntent(), 0, 1)

        // Пауза после Progress: состояние и уведомление уже обновлены.
        val mid = GeneratorSessionState.state.value
        assertTrue(mid.isRunning)
        assertEquals(10 * (5 + 1), mid.totalCandidates)
        assertEquals(1, mid.evaluatedCandidates)
        val nm = app.getSystemService(NotificationManager::class.java)!!
        val posted = shadowOf(nm).activeNotifications
            .firstOrNull { it.id == 9 }?.notification
        assertNotNull("уведомление прогресса должно быть опубликовано", posted)
        val text = posted!!.extras
            .getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
        assertEquals("Поколение 0 из 5 · оценено 1 из 60", text)

        gate.complete(Unit)
        awaitSessionIdle()

        val done = GeneratorSessionState.state.value
        assertFalse(done.isRunning)
        assertEquals("cli", done.bestCli)
        assertEquals(0.5f, done.bestFitness, 0f)
        assertEquals(SessionMessage.GENERATIONS_DONE, done.sessionMessage)
        assertTrue(done.canPinTop)
        assertTrue(done.importanceLowConfidence)
        assertTrue(done.importantParams.any { it.name == "split" })
        assertFalse(GeneratorService.isSessionActive)
        val shadow = shadowOf(service)
        assertEquals(9, shadow.lastForegroundNotificationId)
        assertEquals(1, shadow.stopSelfResultId)
        assertTrue(shadow.isForegroundStopped)
    }

    @Test
    fun bestMetrics_usesProfileAwareCache() = runBlocking {
        var clock = 1_000L
        val cache = StrategyCache(File(tmp.newFolder(), "profile-cache.json"), now = { clock })
        val cli = "-s 1+s -f 1"
        // Совпадающий профиль — СТАРШЕ: getAny обязан выбрать его, а не
        // более свежую запись чужого профиля.
        assertTrue(
            cache.put(
                cli,
                x2(https = 0.4f, video = 0.3f),
                fitness = 0.5f,
                networkFingerprint = "fp",
                profileHash = "profile-target",
            ),
        )
        clock = 2_000L
        assertTrue(
            cache.put(
                cli,
                x2(https = 0.9f, video = 0.8f),
                fitness = 0.9f,
                networkFingerprint = "fp",
                profileHash = "profile-other",
            ),
        )

        val result = searchResult(cli = cli, fitness = 0.5f)
        val fake = FakeOrchestrator(
            context = app,
            events = listOf(
                startedEvent(),
                GenerationEvent.StrategyFound(0, 0.5f, cli, false),
                GenerationEvent.Completed(result),
            ),
            outcome = GenerationOutcome.Completed(result),
            profileHash = "profile-target",
        )
        val service = installService(fake, cache)
        service.onStartCommand(startIntent(), 0, 1)
        awaitSessionIdle()

        val state = GeneratorSessionState.state.value
        assertEquals(cli, state.bestCli)
        assertEquals(0.4f, state.bestHttps!!, 0f)
        assertEquals(0.3f, state.bestVideo!!, 0f)
    }

    @Test
    fun stopCommand_cancelsSessionAndDeliversCancelled() = runBlocking {
        val cancelledResult = searchResult(
            cli = "cli-partial",
            fitness = 0.4f,
            reason = TerminationReason.CANCELLED,
        )
        val fake = FakeOrchestrator(
            context = app,
            events = listOf(startedEvent()),
            cancelResult = cancelledResult,
        )
        val service = installService(fake, tempCache())
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(startIntent(), 0, 1))
        assertTrue(GeneratorService.isSessionActive)
        assertTrue(GeneratorSessionState.state.value.isRunning)
        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("WakeLock должен быть взят на время сессии", wakeLock)
        assertTrue(wakeLock!!.isHeld)

        assertEquals(
            Service.START_NOT_STICKY,
            service.onStartCommand(Intent(GeneratorService.ACTION_STOP), 0, 2),
        )
        awaitSessionIdle()

        val state = GeneratorSessionState.state.value
        assertFalse(state.isRunning)
        assertEquals(SessionMessage.STOPPED, state.sessionMessage)
        assertEquals("cli-partial", state.bestCli)
        assertFalse(GeneratorService.isSessionActive)
        assertFalse("WakeLock должен быть снят", wakeLock.isHeld)
        val shadow = shadowOf(service)
        assertEquals(2, shadow.stopSelfResultId)
        assertTrue(shadow.isForegroundStopped)
        assertEquals(9, shadow.lastForegroundNotificationId)
        assertTrue(fake.returnedOutcome is GenerationOutcome.Cancelled)
    }

    @Test
    fun actionStopWithoutSession_entersForegroundBeforeStop() {
        val service = installService(completedFake(), tempCache())
        assertEquals(
            Service.START_NOT_STICKY,
            service.onStartCommand(Intent(GeneratorService.ACTION_STOP), 0, 1),
        )
        val shadow = shadowOf(service)
        assertEquals(9, shadow.lastForegroundNotificationId)
        assertEquals(1, shadow.stopSelfResultId)
        assertTrue(shadow.isForegroundStopped)
        assertTrue(shadow.notificationShouldRemoved)
        assertFalse(GeneratorService.isSessionActive)
    }

    @Test
    fun freshStart_deletesCheckpoint() = runBlocking {
        val checkpointFile = File(app.filesDir, "generator/${SessionCheckpointStore.FILE_NAME}")
        checkpointFile.parentFile?.mkdirs()
        checkpointFile.writeText("{\"stale\":true}", Charsets.UTF_8)
        assertTrue(checkpointFile.exists())

        val fake = completedFake().apply { runProbe = { checkpointFile.exists() } }
        val service = installService(fake, tempCache())
        service.onStartCommand(startIntent(resume = false), 0, 1)
        awaitSessionIdle()

        assertNull(fake.capturedResume)
        assertEquals(false, fake.fileExistedAtRun)
        assertFalse(checkpointFile.exists())
    }

    @Test
    fun incompatibleResume_deletesCheckpointAndStartsFresh() = runBlocking {
        val checkpointFile = File(app.filesDir, "generator/${SessionCheckpointStore.FILE_NAME}")
        val store = SessionCheckpointStore(checkpointFile)
        assertTrue(
            store.save(
                SessionCheckpoint(
                    createdAt = 1_000L,
                    updatedAt = 2_000L,
                    params = GenerationParams(),
                    networkFingerprint = "other-network",
                    profileHash = "other-profile",
                    randomSeed = 42L,
                    generation = 1,
                    population = listOf(CheckpointIndividual("cli-old", 0.4f)),
                    importance = emptyMap(),
                    importanceLowConfidence = false,
                    frozen = emptySet(),
                    x2Runs = 2,
                    cacheHits = 0,
                ),
            ),
        )
        assertTrue(checkpointFile.exists())

        val fake = completedFake(profileHash = "profile-current")
            .apply { runProbe = { checkpointFile.exists() } }
        val service = installService(fake, tempCache())
        service.onStartCommand(startIntent(resume = true), 0, 1)
        awaitSessionIdle()

        assertNull("несовместимый чекпоинт не должен передаваться в run", fake.capturedResume)
        assertEquals(false, fake.fileExistedAtRun)
        assertFalse(checkpointFile.exists())
    }

    @Test
    fun corruptResume_deletesCheckpointAndStartsFresh() = runBlocking {
        val checkpointFile = File(app.filesDir, "generator/${SessionCheckpointStore.FILE_NAME}")
        checkpointFile.parentFile?.mkdirs()
        checkpointFile.writeText("{broken json", Charsets.UTF_8)
        assertTrue(checkpointFile.exists())

        val fake = completedFake().apply { runProbe = { checkpointFile.exists() } }
        val service = installService(fake, tempCache())
        service.onStartCommand(startIntent(resume = true), 0, 1)
        awaitSessionIdle()

        assertNull("битый чекпоинт не должен передаваться в run", fake.capturedResume)
        assertEquals(false, fake.fileExistedAtRun)
        assertFalse("битый файл чекпоинта должен быть удалён", checkpointFile.exists())
    }

    // ------------------------------------------------------------- helpers

    private fun installService(fake: FakeOrchestrator, cache: StrategyCache): GeneratorService {
        val controller = Robolectric.buildService(GeneratorService::class.java).create()
        controllers += controller
        return controller.get().apply {
            orchestratorFactory = { fake }
            cacheProvider = { cache }
            sessionDispatcher = Dispatchers.Unconfined
        }
    }

    private fun tempCache(now: () -> Long = System::currentTimeMillis): StrategyCache =
        StrategyCache(File(tmp.newFolder(), "strategy_cache.json"), now = now)

    private fun startIntent(resume: Boolean? = null): Intent =
        Intent(app, GeneratorService::class.java)
            .setAction(GeneratorService.ACTION_START)
            .apply { if (resume != null) putExtra(GeneratorService.EXTRA_RESUME, resume) }

    private suspend fun awaitSessionIdle() {
        withTimeout(5_000) {
            while (GeneratorService.isSessionActive || GeneratorSessionState.state.value.isRunning) {
                delay(10)
            }
        }
    }

    private fun startedEvent(
        populationSize: Int = 12,
        generations: Int = 10,
    ) = GenerationEvent.Started(
        populationSize = populationSize,
        generations = generations,
        targetFitness = 0.85f,
        seedsSupplied = 0,
        cacheEntries = 0,
        networkFingerprint = "fp",
    )

    private fun searchResult(
        cli: String = "cli",
        fitness: Float = 0.5f,
        reason: TerminationReason = TerminationReason.GENERATIONS_DONE,
        generations: Int = 1,
    ): SearchResult {
        val best = Individual(Strategy(emptyList()), cli, fitness)
        return SearchResult(
            best = best,
            top = listOf(best),
            generations = generations,
            reason = reason,
            importance = emptyMap(),
            importanceLowConfidence = false,
            frozen = emptySet(),
            x2Runs = 1,
            cacheHits = 0,
        )
    }

    private fun completedFake(
        result: SearchResult = searchResult(),
        profileHash: String = "profile-test",
    ): FakeOrchestrator = FakeOrchestrator(
        context = app,
        events = listOf(startedEvent(), GenerationEvent.Completed(result)),
        outcome = GenerationOutcome.Completed(result),
        profileHash = profileHash,
    )

    private fun x2(https: Float, video: Float) = X2Result(
        https = https,
        videoStart = video,
        dnsMedianMs = null,
        latencyMs = null,
        pass1 = null,
        pass2 = null,
        stability = null,
        rawLog = "",
    )
}

/**
 * Фейковый оркестратор для Robolectric-тестов сервиса: эмитит заданные
 * события, при необходимости встаёт на шлюз ([gate]) или ждёт отмену
 * ([cancelResult]) и возвращает заданный итог. Без сети/X2.
 */
private class FakeOrchestrator(
    context: Context,
    var events: List<GenerationEvent> = emptyList(),
    var outcome: GenerationOutcome = GenerationOutcome.Error("fake outcome не задан"),
    var profileHash: String = "profile-test",
    var gateAfterIndex: Int = -1,
    var gate: CompletableDeferred<Unit>? = null,
    var cancelResult: SearchResult? = null,
) : GeneratorOrchestrator(context) {

    @Volatile
    var capturedParams: GenerationParams? = null

    @Volatile
    var capturedResume: SessionCheckpoint? = null

    @Volatile
    var capturedCheckpoints: SessionCheckpoints? = null

    @Volatile
    var returnedOutcome: GenerationOutcome? = null

    @Volatile
    var fileExistedAtRun: Boolean? = null

    var runProbe: (() -> Boolean)? = null

    override suspend fun currentProfileHash(): String = profileHash

    override suspend fun run(
        params: GenerationParams,
        onEvent: (GenerationEvent) -> Unit,
        resume: SessionCheckpoint?,
        checkpoints: SessionCheckpoints?,
    ): GenerationOutcome {
        capturedParams = params
        capturedResume = resume
        capturedCheckpoints = checkpoints
        runProbe?.let { fileExistedAtRun = it() }
        events.forEachIndexed { index, event ->
            onEvent(event)
            if (index == gateAfterIndex) gate?.await()
        }
        val cancelled = cancelResult
        if (cancelled != null) {
            return try {
                awaitCancellation()
            } catch (_: CancellationException) {
                onEvent(GenerationEvent.Cancelled(cancelled))
                GenerationOutcome.Cancelled(cancelled).also { returnedOutcome = it }
            }
        }
        returnedOutcome = outcome
        return outcome
    }
}
