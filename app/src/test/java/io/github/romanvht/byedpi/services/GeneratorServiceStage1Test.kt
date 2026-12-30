package io.github.romanvht.byedpi.services

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.service.GeneratorSessionState
import io.github.romanvht.byedpi.generator.ui.BestMetrics
import io.github.romanvht.byedpi.generator.x2.X2Result
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import java.io.File

/**
 * Контрактные тесты этапа 1 волны 2 (Android-слой [GeneratorService]):
 * - 1.1 параметры сессии едут в Intent extras (fallback на префы — шаг 3.2);
 * - 1.2 метрики карточки выбираются из кэша с учётом profileHash;
 * - 1.3 текст уведомления-прогресса (поколение + оценённые кандидаты);
 * - 1.4 ACTION_STOP на холодном сервисе вызывает startForeground до стопа.
 *
 * Без сети/X2: только Robolectric + локальный кэш во временной папке.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ru")
class GeneratorServiceStage1Test {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        GeneratorSessionState.reset()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // Очередь запусков сервиса могла остаться от соседнего теста класса.
        while (shadowOf(app).nextStartedService != null) {
            // drain
        }
    }

    @After
    fun tearDown() {
        GeneratorSessionState.reset()
    }

    private fun fullParams() = GenerationParams(
        populationSize = 9,
        generations = 6,
        mutationRate = 0.15,
        crossoverRate = 0.25,
        elitism = 3,
        targetFitness = 0.7f,
        concurrency = 1,
    )

    @Test
    fun start_putsAllParamsExtrasIntoIntent() {
        val params = fullParams()
        GeneratorService.start(app, params, resume = true)

        val intent = shadowOf(app).nextStartedService
        assertNotNull("startForegroundService должен быть вызван", intent)
        intent!!
        assertEquals(GeneratorService.ACTION_START, intent.action)
        assertEquals(GeneratorService::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra(GeneratorService.EXTRA_RESUME, false))
        assertTrue(intent.getBooleanExtra(GeneratorService.EXTRA_PARAMS_PRESENT, false))
        assertEquals(params.populationSize, intent.getIntExtra(GeneratorService.EXTRA_POPULATION, -1))
        assertEquals(params.generations, intent.getIntExtra(GeneratorService.EXTRA_GENERATIONS, -1))
        assertEquals(params.mutationRate, intent.getDoubleExtra(GeneratorService.EXTRA_MUTATION, -1.0), 0.0)
        assertEquals(params.crossoverRate, intent.getDoubleExtra(GeneratorService.EXTRA_CROSSOVER, -1.0), 0.0)
        assertEquals(params.elitism, intent.getIntExtra(GeneratorService.EXTRA_ELITISM, -1))
        assertEquals(params.targetFitness, intent.getFloatExtra(GeneratorService.EXTRA_TARGET, -1f), 0f)
        assertEquals(params.concurrency, intent.getIntExtra(GeneratorService.EXTRA_CONCURRENCY, -1))
        assertEquals(params, GeneratorService.paramsFromIntent(intent))
    }

    @Test
    fun paramsFromIntent_requiresMarkerAndCompleteExtras() {
        assertNull(GeneratorService.paramsFromIntent(null))
        assertNull(GeneratorService.paramsFromIntent(Intent(GeneratorService.ACTION_START)))

        val valid = Intent(GeneratorService.ACTION_START)
            .putExtra(GeneratorService.EXTRA_PARAMS_PRESENT, true)
            .putExtra(GeneratorService.EXTRA_POPULATION, 8)
            .putExtra(GeneratorService.EXTRA_GENERATIONS, 5)
            .putExtra(GeneratorService.EXTRA_MUTATION, 0.1)
            .putExtra(GeneratorService.EXTRA_CROSSOVER, 0.2)
            .putExtra(GeneratorService.EXTRA_ELITISM, 2)
            .putExtra(GeneratorService.EXTRA_TARGET, 0.85f)
            .putExtra(GeneratorService.EXTRA_CONCURRENCY, 1)
        assertEquals(
            GenerationParams(
                populationSize = 8,
                generations = 5,
                mutationRate = 0.1,
                crossoverRate = 0.2,
                elitism = 2,
                targetFitness = 0.85f,
                concurrency = 1,
            ),
            GeneratorService.paramsFromIntent(valid),
        )
        assertNull(
            "Без concurrency — неполный набор extras → fallback на префы",
            GeneratorService.paramsFromIntent(
                Intent(valid).apply { removeExtra(GeneratorService.EXTRA_CONCURRENCY) },
            ),
        )
        assertNull(
            "Маркер false → fallback на префы",
            GeneratorService.paramsFromIntent(
                Intent(valid).putExtra(GeneratorService.EXTRA_PARAMS_PRESENT, false),
            ),
        )
    }

    @Test
    fun notification_showsGenerationAndEvaluatedProgress() {
        val controller = Robolectric.buildService(GeneratorService::class.java).create()
        try {
            val service = controller.get()
            GeneratorSessionState.applyEvent(
                GenerationEvent.Started(
                    populationSize = 8,
                    generations = 5,
                    targetFitness = 0.85f,
                    seedsSupplied = 0,
                    cacheEntries = 0,
                    networkFingerprint = "fp",
                ),
            )
            GeneratorSessionState.applyEvent(
                GenerationEvent.Progress(
                    generation = 0,
                    evaluatedInGeneration = 1,
                    totalInGeneration = 8,
                    evaluatedTotal = 1,
                    cacheHits = 0,
                    x2Runs = 1,
                    errorCount = 0,
                    bestFitness = -1f,
                    elapsedMs = 10,
                ),
            )

            val text = service.notification().extras
                .getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
            assertEquals("Поколение 0 из 5 · оценено 1 из 48", text)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun notification_withoutPlanFallsBackToShortProgress() {
        val controller = Robolectric.buildService(GeneratorService::class.java).create()
        try {
            val text = controller.get().notification().extras
                .getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
            assertEquals("Поколение 0 из 0", text)
            assertEquals(
                "Генерация стратегий",
                controller.get().notification().extras
                    .getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun bestMetricsFromCache_prefersMatchingProfile() = runBlocking {
        var clock = 1_000L
        val cache = StrategyCache(File(tmp.root, "profile-cache.json"), now = { clock })
        val cli = "-s 1+s -f 1"
        assertTrue(
            cache.put(
                cli,
                x2(https = 0.1f, video = 0.2f),
                fitness = 0.4f,
                networkFingerprint = "fp",
                profileHash = "profile-other",
            ),
        )
        clock = 2_000L
        assertTrue(
            cache.put(
                cli,
                x2(https = 0.9f, video = 0.8f),
                fitness = 0.9f,
                networkFingerprint = "fp",
                profileHash = "profile-target",
            ),
        )

        assertEquals(
            BestMetrics(https = 0.9f, videoStart = 0.8f),
            bestMetricsFromCache(cache, cli, "profile-target"),
        )
        assertNull(bestMetricsFromCache(cache, null, "profile-target"))
        assertNull(bestMetricsFromCache(cache, "unknown-cli", "profile-target"))
    }

    @Test
    fun bestMetricsFromCache_withoutProfileMatchFallsBackToLatest() = runBlocking {
        var clock = 1_000L
        val cache = StrategyCache(File(tmp.root, "fallback-cache.json"), now = { clock })
        val cli = "-s 1+s -f 1"
        cache.put(cli, x2(https = 0.1f, video = 0.2f), 0.4f, "fp", profileHash = "p1")
        clock = 2_000L
        cache.put(cli, x2(https = 0.7f, video = 0.6f), 0.7f, "fp", profileHash = "p2")

        assertEquals(
            BestMetrics(https = 0.7f, videoStart = 0.6f),
            bestMetricsFromCache(cache, cli, "p3"),
        )
    }

    @Test
    fun actionStopWithoutSession_entersForegroundBeforeStop() {
        val controller = Robolectric.buildService(GeneratorService::class.java).create()
        try {
            val service = controller.get()
            val result = service.onStartCommand(
                Intent(GeneratorService.ACTION_STOP),
                0,
                1,
            )
            assertEquals(Service.START_NOT_STICKY, result)
            val shadow = shadowOf(service)
            // stopForeground(true) очищает lastForegroundNotification, но id
            // и факт остановки foreground остаются: startForeground вызван.
            assertEquals(
                "ACTION_STOP без сессии обязан вызвать startForeground до stopSelfResult",
                9,
                shadow.lastForegroundNotificationId,
            )
            assertEquals(1, shadow.stopSelfResultId)
            assertTrue(shadow.isForegroundStopped)
            assertTrue(shadow.notificationShouldRemoved)
            assertFalse(GeneratorService.isSessionActive)
        } finally {
            controller.destroy()
        }
    }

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
