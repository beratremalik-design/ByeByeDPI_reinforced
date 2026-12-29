package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationOutcome
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.orchestrator.SessionInputs
import io.github.romanvht.byedpi.generator.orchestrator.buildSeeds
import io.github.romanvht.byedpi.generator.orchestrator.generationFlow
import io.github.romanvht.byedpi.generator.orchestrator.runGenerationSession
import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.search.X2RunOutcome
import io.github.romanvht.byedpi.generator.session.CheckpointIndividual as SessionCheckpointIndividual
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpoints
import io.github.romanvht.byedpi.generator.search.X2Runner
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.generator.x2.X2Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

/**
 * Тесты GeneratorOrchestrator — Шаг 6 (master-promt_v2 «АРХИТЕКТУРА» §7,
 * нюансы п. 9/13, ПЛАН §2/S6):
 * - последовательность событий Flow: Started → (GenerationCompleted →
 *   StrategyFound?)+ → Completed|Cancelled|Error;
 * - cold flow: повторный сбор — новая сессия, кэш предыдущей используется;
 * - ОТМЕНА (критерий приёмки №5): cancelled=true с накопленным (partial)
 *   топом, ресурсы освобождены ≤ 2 с, без висячих корутин/X2-прогонов,
 *   повторный запуск после отмены работает;
 * - политика ошибок §9: нарушение границ → Error без исключения;
 *   X2-сбой → fitness 0.0, поиск жив;
 * - сборка сидов (пак S №1..№22 + OwnList + история кэша), невалидные
 *   строки пропускаются;
 * - invalidateStale запускается при старте сессии (решение S4).
 *
 * Тестируется ЧИСТОЕ ядро сессии (runGenerationSession/generationFlow —
 * SessionInputs без Context); Android-слой GeneratorOrchestrator (префы,
 * ассеты, DiagnosticsEngine-фасад) — ручная проверка на устройстве
 * (запись об этом — ЖУРНАЛ Шага 6). Мок X2 — критерий приёмки №1
 * (решение S5): 0.45·proto + 0.45·fake-ttl-rand + 0.1·pool-random.
 */
class GeneratorOrchestratorTest {

    private companion object {
        /** Реальный (не пустой) хэш профиля тестирования для тестов. */
        const val TEST_PROFILE_HASH = "test-profile-hash"
    }

    @get:Rule
    val tmp = TemporaryFolder()

    // ---------------------------------------------------------- мок X2

    private fun namesOf(cli: String): Set<String> {
        val s = TestSupport.space.fromCli(cli) ?: return emptySet()
        val names = HashSet<String>()
        s.globals.forEach { names.add(it.name) }
        s.groups.forEach { g ->
            if (g.autoProfile != null) names.add("auto")
            g.entries.forEach { names.add(it.name) }
        }
        return names
    }

    /** Мок критерия приёмки №1 (S5): 0.45·proto + 0.45·fake-ttl-rand + 0.1·pool-random. */
    private fun mockFitness(cli: String): Float {
        val n = namesOf(cli)
        var f = 0f
        if ("proto" in n) f += 0.45f
        if ("fake-ttl-rand" in n) f += 0.45f
        if ("pool-random" in n) f += 0.1f
        return f
    }

    /**
     * Мок фасада X2: [fitnessOf] возвращает fitness или null (ошибка
     * прогона); [throwException] — имитация краха фасада (§9 → fitness
     * 0.0); [delayMs] — блокирующая работа (для отмены); счётчики вызовов
     * и "в полёте" (проверка «без висячих прогонов»).
     */
    private inner class MockX2(
        private val fitnessOf: (String) -> Float?,
        private val delayMs: Long = 0,
        private val throwException: Boolean = false,
    ) : X2Runner {
        val calls = AtomicInteger()
        val inFlight = AtomicInteger()

        /** Сигнал первого X2-вызова (suspend — НЕ блокирует поток runBlocking,
         *  в отличие от CountDownLatch.await на однопоточном диспетчере). */
        val onFirstCall = CompletableDeferred<Unit>()

        override suspend fun run(cli: String): X2RunOutcome? {
            calls.incrementAndGet()
            inFlight.incrementAndGet()
            try {
                onFirstCall.complete(Unit)
                if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
                if (throwException) throw IllegalStateException("mock X2 crash")
                val f = fitnessOf(cli) ?: return null
                return X2RunOutcome(
                    result = X2Result(
                        https = f, videoStart = null, dnsMedianMs = null,
                        latencyMs = 0L, pass1 = null, pass2 = null,
                        stability = null, rawLog = "mock: $cli",
                    ),
                    x2TestId = "mock-folder",
                )
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    // ------------------------------------------------- входы сессии

    private fun inputs(
        runner: X2Runner,
        fingerprint: String = "test-fingerprint",
        cache: StrategyCache? = null,
        ownList: List<String> = emptyList(),
        profileHash: String = TEST_PROFILE_HASH,
    ) = SessionInputs(
        space = TestSupport.space,
        engine = TestSupport.engine,
        cache = cache,
        runner = runner,
        fitnessConfig = FitnessCalculator.FitnessConfig(),
        networkFingerprint = fingerprint,
        packCommands = TestSupport.packS22.map { it.second },
        ownListCommands = ownList,
        log = { },
        profileHash = profileHash,
    )

    /** Сиды по умолчанию — пак S №1..№22 (критерий №1 — посев из пака). */
    private fun packClis(): List<String> = TestSupport.packS22.map { it.second }

    private fun tempCache(): StrategyCache =
        StrategyCache(File(tmp.root, "gen_cache_${System.nanoTime()}.json"))

    // --------------------------------------------------------------- 1

    @Test
    fun `последовательность событий - Started прогресс и Completed до цели`() = runBlocking {
        val events = mutableListOf<GenerationEvent>()
        val mock = MockX2(::mockFitness)
        val outcome = runGenerationSession(
            inputs(mock), GenerationParams(), randomSeed = 42L,
            onEvent = { events.add(it) },
        )

        assertTrue("сессия должна завершиться Completed", outcome is GenerationOutcome.Completed)
        val result = (outcome as GenerationOutcome.Completed).result
        assertEquals(TerminationReason.TARGET_REACHED, result.reason)
        assertTrue("best ≥ target", result.best!!.fitness >= 0.85f)

        // Started — первым, с полями конфигурации.
        val started = events.first() as? GenerationEvent.Started
            ?: error("первое событие должно быть Started")
        assertEquals(12, started.populationSize)
        assertEquals(10, started.generations)
        assertEquals(0.85f, started.targetFitness, 1e-6f)
        assertEquals(22, started.seedsSupplied)
        assertEquals(0, started.cacheEntries)
        assertEquals("test-fingerprint", started.networkFingerprint)

        // Поколения — по возрастанию с 0, подряд; best монотонно не убывает.
        val completions = events.filterIsInstance<GenerationEvent.GenerationCompleted>()
        assertTrue("поколений ≥ 3 (посев + поиск)", completions.size >= 3)
        assertEquals(completions.map { it.generation }, (0 until completions.size).toList())
        val bests = completions.map { it.bestFitness }
        assertEquals("best монотонно не убывает", bests, bests.sorted())

        // StrategyFound — сразу после улучшившего GenerationCompleted,
        // fitness строго возрастает; последний совпадает с итоговым best.
        val founds = events.filterIsInstance<GenerationEvent.StrategyFound>()
        assertTrue("хотя бы одно StrategyFound", founds.isNotEmpty())
        assertEquals(founds.map { it.fitness }, founds.map { it.fitness }.sorted())
        assertEquals(founds.map { it.fitness }.toSet().size, founds.size)
        assertEquals(
            "последний found == итоговый best",
            founds.last().fitness, result.best!!.fitness, 1e-6f,
        )
        var prevGcBest = -1f
        var currentGcBest = -1f
        for (ev in events) {
            when (ev) {
                is GenerationEvent.GenerationCompleted -> {
                    prevGcBest = currentGcBest
                    currentGcBest = ev.bestFitness
                }
                is GenerationEvent.StrategyFound -> {
                    assertEquals(
                        "SF сопровождает свой GC (тот же best)",
                        ev.fitness, currentGcBest, 1e-6f,
                    )
                    assertTrue(
                        "SF строго больше best предыдущего поколения",
                        ev.fitness > prevGcBest,
                    )
                }
                else -> {}
            }
        }

        // Терминал — последним, без Cancelled/Error.
        assertTrue(
            "последнее событие — Completed",
            events.last() is GenerationEvent.Completed,
        )
        assertTrue(events.none { it is GenerationEvent.Cancelled })
        assertTrue(events.none { it is GenerationEvent.Error })

        // Мок: все прогоны завершились, none в полёте.
        assertEquals(0, mock.inFlight.get())
        assertTrue("X2 вызывался", mock.calls.get() > 0)
    }

    // --------------------------------------------------------------- 2

    @Test
    fun `cold flow - повторный сбор переиспользует кэш предыдущего`() = runBlocking {
        val cache = tempCache()
        val mock = MockX2(::mockFitness)
        val ins = inputs(mock, cache = cache)
        val params = GenerationParams()

        val run1 = mutableListOf<GenerationEvent>()
        generationFlow(ins, params).collect { run1.add(it) }
        val outcome1 = run1.last() as GenerationEvent.Completed
        assertTrue(
            "первый сбор делал X2-прогоны",
            outcome1.result.x2Runs > 0,
        )
        val entriesAfterRun1 = cache.all().size
        assertTrue("кэш заполнен первым сбором", entriesAfterRun1 >= 12)

        val run2 = mutableListOf<GenerationEvent>()
        generationFlow(ins, params).collect { run2.add(it) }
        val outcome2 = run2.last() as GenerationEvent.Completed

        // Посевная популяция повторного сбора — те же сиды пака S: их
        // fitness > 0.3 (proto-носители №1/4/5/6/12, fake-ttl-rand №9/10)
        // переиспользуются из кэша — критерий приёмки №4.
        assertTrue(
            "повторный сбор должен иметь попадания кэша (≥ 7), было ${outcome2.result.cacheHits}",
            outcome2.result.cacheHits >= 7,
        )
        assertTrue("повторный сбор завершился терминалом", run2.last() is GenerationEvent.Completed)
        val started2 = run2.first() as GenerationEvent.Started
        assertEquals("cacheEntries в Started — записи после первого сбора",
            entriesAfterRun1, started2.cacheEntries)
    }

    // --------------------------------------------------------------- 3

    @Test
    fun `отмена run между поколениями - cancelled с накопленным топом быстрее 2 секунд`() =
        runBlocking {
            val mock = MockX2(::mockFitness, delayMs = 100)
            val gen0Done = CompletableDeferred<Unit>()
            var outcome: GenerationOutcome? = null
            val job = launch {
                outcome = runGenerationSession(
                    inputs(mock), GenerationParams(), randomSeed = 42L,
                    onEvent = { ev ->
                        if (ev is GenerationEvent.GenerationCompleted && ev.generation == 0) {
                            gen0Done.complete(Unit)
                        }
                    },
                )
            }
            gen0Done.await()

            val t0 = System.nanoTime()
            job.cancel()
            val joined = withTimeoutOrNull(2_000) { job.join() }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000

            assertNotNull("join должен уложиться в 2 с (критерий №5)", joined)
            assertTrue("фактическое время освобождения ${elapsedMs} мс < 2 с", elapsedMs < 2_000)
            val cancelled = outcome as? GenerationOutcome.Cancelled
                ?: error("итог отменённой сессии должен быть Cancelled, был $outcome")
            assertTrue("cancelled=true", cancelled.cancelled)
            assertEquals(TerminationReason.CANCELLED, cancelled.result.reason)
            assertTrue(
                "накопленный топ после поколения 0 не пуст",
                cancelled.result.top.isNotEmpty(),
            )
            assertEquals("без висячих X2-прогонов", 0, mock.inFlight.get())
        }

    @Test
    fun `отмена run во время X2-прогонов - немедленное освобождение`() = runBlocking {
        val mock = MockX2(::mockFitness, delayMs = 200)
        var outcome: GenerationOutcome? = null
        val job = launch {
            outcome = runGenerationSession(
                inputs(mock), GenerationParams(), randomSeed = 42L,
                onEvent = { },
            )
        }
        // Ждём первого X2-вызова, отменяем прямо во время прогонов.
        val started = withTimeoutOrNull(5_000) { mock.onFirstCall.await() }
        assertNotNull("мок должен начать прогоны", started)
        val t0 = System.nanoTime()
        job.cancel()
        val joined = withTimeoutOrNull(2_000) { job.join() }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000

        assertNotNull("join ≤ 2 с", joined)
        assertTrue("фактическое время ${elapsedMs} мс < 2 с", elapsedMs < 2_000)
        assertTrue((outcome as GenerationOutcome).cancelled)
        assertEquals("без висячих прогонов", 0, mock.inFlight.get())
    }

    // --------------------------------------------------------------- 4

    @Test
    fun `повторный запуск после отмены работает`() = runBlocking {
        val slow = MockX2(::mockFitness, delayMs = 100)
        val ins = inputs(slow)
        val gen0Done = CompletableDeferred<Unit>()
        val job1 = launch {
            runGenerationSession(ins, GenerationParams(), randomSeed = 42L, onEvent = { ev ->
                if (ev is GenerationEvent.GenerationCompleted && ev.generation == 0) {
                    gen0Done.complete(Unit)
                }
            })
        }
        gen0Done.await()
        job1.cancel()
        withTimeoutOrNull(2_000) { job1.join() }
        assertTrue("все прогоны отменённой сессии завершились", slow.inFlight.get() == 0)

        // Повторный запуск — та же SessionInputs, состояние сессии только
        // локальное (нюанс 13): полная сессия до терминала.
        val events = mutableListOf<GenerationEvent>()
        val fast = MockX2(::mockFitness)
        val ins2 = inputs(
            fast,
            cache = ins.cache,
            ownList = ins.ownListCommands,
        )
        val outcome = runGenerationSession(
            ins2, GenerationParams(), randomSeed = 7L,
            onEvent = { events.add(it) },
        )
        assertTrue(outcome is GenerationOutcome.Completed)
        assertTrue(events.first() is GenerationEvent.Started)
        assertTrue(events.last() is GenerationEvent.Completed)
        assertEquals(0, fast.inFlight.get())
    }

    // --------------------------------------------------------------- 5

    @Test
    fun `отмена flow-сбора - join быстрее 2 секунд без терминального события`() = runBlocking {
        val mock = MockX2(::mockFitness, delayMs = 100)
        val events = Collections.synchronizedList(mutableListOf<GenerationEvent>())
        val gen0Seen = CompletableDeferred<Unit>()
        val job = launch {
            generationFlow(inputs(mock), GenerationParams()).collect { ev ->
                events.add(ev)
                if (ev is GenerationEvent.GenerationCompleted && ev.generation == 0) {
                    gen0Seen.complete(Unit)
                }
            }
        }
        gen0Seen.await()

        val t0 = System.nanoTime()
        val joined = withTimeoutOrNull(2_000) { job.cancelAndJoin() }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000

        assertNotNull("cancelAndJoin ≤ 2 с (критерий №5)", joined)
        assertTrue("фактическое время ${elapsedMs} мс < 2 с", elapsedMs < 2_000)
        assertEquals(0, mock.inFlight.get())
        // Терминальное событие не доставлено (коллектор отменён раньше;
        // после GC(0) мог успеть дойти SF(0) — гоночное окно, не проверяем).
        assertTrue(events.none { it is GenerationEvent.Completed })
        assertTrue(events.none { it is GenerationEvent.Cancelled })
        assertTrue(
            "поколение 0 доставлено до отмены",
            events.any { it is GenerationEvent.GenerationCompleted && it.generation == 0 },
        )
    }

    // --------------------------------------------------------------- 6

    @Test
    fun `нарушение границ параметров - Error без исключения`() = runBlocking {
        val events = mutableListOf<GenerationEvent>()
        val mock = MockX2(::mockFitness)
        val outcome = runGenerationSession(
            inputs(mock),
            GenerationParams(generations = SearchConfig.GEN_MIN - 1),
            randomSeed = 42L,
            onEvent = { events.add(it) },
        )

        assertTrue(outcome is GenerationOutcome.Error)
        assertTrue(
            "сообщение об ошибке не пустое",
            (outcome as GenerationOutcome.Error).message.isNotBlank(),
        )
        assertTrue("событие Error доставлено", events.single() is GenerationEvent.Error)
        assertNull("Started при ошибке конфигурации не испускается",
            events.firstOrNull() as? GenerationEvent.Started)
        assertEquals("X2 не запускался", 0, mock.calls.get())
    }

    // --------------------------------------------------------------- 7

    @Test
    fun `buildSeeds - чередование пака OwnList кэша дедуп невалидные пропускаются`() = runBlocking {
        val cache = tempCache()
        val legacy = TestSupport.legacy30
        // Строки legacy, НЕ пересекающиеся с паком S по каноническому CLI
        // (паки частично совпадают — выбираем динамически).
        val packCanonical = packClis().mapNotNull { TestSupport.space.fromCli(it) }
            .map { TestSupport.space.toCli(it) }
        fun nonPackLegacy(index: Int): String {
            val cli = legacy[index].second
            val canonical = TestSupport.space.toCli(TestSupport.space.fromCli(cli)!!)
            assertTrue("подготовка теста: legacy[$index] не должна совпадать с паком S", canonical !in packCanonical)
            return cli
        }
        val cacheTrustedCli = nonPackLegacy(10)   // доверенная запись
        val cacheWeakCli = nonPackLegacy(20)      // слабая запись (не сид)
        val ownFirstCli = nonPackLegacy(2)
        val ownSniCli = nonPackLegacy(14)         // B5 — строка с {sni}
        // Кэш: ДВЕ записи — доверенная (0.5, та же сеть) и слабая (0.1 —
        // в сиды не попадает, P2).
        cache.put(
            cli = cacheTrustedCli,
            result = X2Result(0.5f, null, null, 0L, null, null, null, "seed"),
            fitness = 0.5f,
            networkFingerprint = "test-fingerprint",
            profileHash = TEST_PROFILE_HASH,
        )
        cache.put(
            cli = cacheWeakCli,
            result = X2Result(0.1f, null, null, 0L, null, null, null, "weak"),
            fitness = 0.1f,
            networkFingerprint = "test-fingerprint",
            profileHash = TEST_PROFILE_HASH,
        )
        val own = listOf(
            ownFirstCli,                         // валидная пользовательская
            "это точно не стратегия ##!!",       // битая — пропуск
            ownSniCli,                           // строка с {sni}: сидируется
        )
        val seeds = buildSeeds(
            inputs(MockX2(::mockFitness), cache = cache, ownList = own),
        )

        val seedsCanonical = seeds.map { TestSupport.space.toCli(it) }

        // ЧЕРЕДОВАНИЕ round-robin [пак → OwnList → кэш] (P2): одна итерация
        // берёт по одному из каждого непустого источника. Источники: пак 22,
        // OwnList 2, доверенный кэш 1 → [пак0, own0, кэш0, пак1, own1, пак2…].
        assertEquals(22 + 2 + 1, seedsCanonical.size)
        assertEquals("первый сид — пак №1", packCanonical[0], seedsCanonical[0])
        assertEquals("второй сид — OwnList №1 (чередование)",
            TestSupport.space.toCli(TestSupport.space.fromCli(ownFirstCli)!!),
            seedsCanonical[1])
        assertEquals("третий сид — доверенный кэш-сид (round-robin)",
            TestSupport.space.toCli(TestSupport.space.fromCli(cacheTrustedCli)!!),
            seedsCanonical[2])
        assertEquals("четвёртый сид — пак №2", packCanonical[1], seedsCanonical[3])
        assertEquals("пятый сид — OwnList №2 ({sni} сидируется)",
            TestSupport.space.toCli(TestSupport.space.fromCli(ownSniCli)!!),
            seedsCanonical[4])
        // Все 22 пака в сидах.
        assertTrue(seedsCanonical.containsAll(packCanonical))
        // Слабая запись кэша (0.1 ≤ порога) в сиды НЕ включена (P2).
        assertFalse(
            "слабая запись кэша — не доверенный сид",
            seedsCanonical.contains(TestSupport.space.toCli(TestSupport.space.fromCli(cacheWeakCli)!!)),
        )
    }

    @Test
    fun `buildSeeds - чужой fingerprint или слабая запись кэша не доверенный сид`() = runBlocking {
        val cache = tempCache()
        val legacy = TestSupport.legacy30
        // Чужая сеть + чужой профиль + слабый fitness — все три не сидируются.
        cache.put(legacy[4].second, X2Result(0.9f, null, null, 0L, null, null, null, "a"),
            0.9f, networkFingerprint = "other-network", profileHash = TEST_PROFILE_HASH)
        cache.put(legacy[6].second, X2Result(0.9f, null, null, 0L, null, null, null, "b"),
            0.9f, networkFingerprint = "test-fingerprint", profileHash = "other-profile")
        cache.put(legacy[8].second, X2Result(0.2f, null, null, 0L, null, null, null, "c"),
            0.2f, networkFingerprint = "test-fingerprint", profileHash = TEST_PROFILE_HASH)
        val seedsCanonical = buildSeeds(inputs(MockX2(::mockFitness), cache = cache))
            .map { TestSupport.space.toCli(it) }
        val packCanonical = packClis().mapNotNull { TestSupport.space.fromCli(it) }
            .map { TestSupport.space.toCli(it) }
        // Только пак S (22): ни одна недоверенная запись кэша не сидируется.
        assertEquals(packCanonical, seedsCanonical)
    }

    // --------------------------------------------------------------- 8

    @Test
    fun `invalidateStale запускается при старте сессии`() = runBlocking {
        val cache = tempCache()
        val legacy = TestSupport.legacy30
        val weakCli = legacy[0].second   // fitness 0.2 < 0.3 → stale при смене сети
        val strongCli = legacy[2].second // fitness 0.8 ≥ 0.3 → переживает смену
        cache.put(weakCli, X2Result(0.2f, null, null, 0L, null, null, null, "w"), 0.2f, "fp-old")
        cache.put(strongCli, X2Result(0.8f, null, null, 0L, null, null, null, "s"), 0.8f, "fp-old")

        val events = mutableListOf<GenerationEvent>()
        val mock = MockX2(::mockFitness)
        val outcome = runGenerationSession(
            inputs(mock, fingerprint = "fp-new", cache = cache),
            GenerationParams(populationSize = 8, generations = 5),
            randomSeed = 42L,
            onEvent = { events.add(it) },
        )
        assertTrue(outcome is GenerationOutcome.Completed)
        val started = events.first() as GenerationEvent.Started
        assertEquals("cacheEntries в Started — до инвалидации", 2, started.cacheEntries)

        val after = cache.all()
        assertTrue(after.any { it.cli == weakCli && it.stale })
        assertTrue(after.any { it.cli == strongCli && !it.stale })
    }

    // --------------------------------------------------------------- 9

    @Test
    fun `постоянный фитнес - StrategyFound один раз поколение 0 и GENERATIONS_DONE`() =
        runBlocking {
            val mock = MockX2({ 0.5f })
            val events = mutableListOf<GenerationEvent>()
            val outcome = runGenerationSession(
                inputs(mock),
                GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
                randomSeed = 11L,
                onEvent = { events.add(it) },
            )

            assertTrue(outcome is GenerationOutcome.Completed)
            val result = (outcome as GenerationOutcome.Completed).result
            assertEquals(TerminationReason.GENERATIONS_DONE, result.reason)
            assertEquals(0.5f, result.best!!.fitness, 1e-6f)

            // 6 оценённых поколений (0..5), одно StrategyFound (первый best).
            assertEquals(6, events.filterIsInstance<GenerationEvent.GenerationCompleted>().size)
            val founds = events.filterIsInstance<GenerationEvent.StrategyFound>()
            assertEquals("новый best не появляется — StrategyFound один", 1, founds.size)
            assertEquals(0, founds.single().generation)
            assertTrue(events.last() is GenerationEvent.Completed)
        }

    // --------------------------------------------------------------- 10

    @Test
    fun `крах фасада X2 - fitness 0 ошибки классифицированы порог останавливает`() = runBlocking {
        // P4 (этап 12): системный крах фасада — все прогоны fitness 0.0 со
        // статусом ENGINE_ERROR; при 100 % ошибок поколения поиск
        // останавливается с Error и накопленным (частичным) результатом —
        // не «успешный нулевой Completed».
        val mock = MockX2({ 0.9f }, throwException = true)
        val events = mutableListOf<GenerationEvent>()
        val outcome = runGenerationSession(
            inputs(mock),
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 3L,
            onEvent = { events.add(it) },
        )

        assertTrue("массовый крах → Error (не Completed-нули)",
            outcome is GenerationOutcome.Error)
        val error = outcome as GenerationOutcome.Error
        assertNotNull("partialResult с накопленным топом", error.partialResult)
        assertTrue(error.partialResult!!.top.isNotEmpty())
        assertTrue("сообщение содержит диагностику ошибок",
            error.message.contains("ошибок X2"))
        assertTrue(mock.calls.get() >= 8)
        assertTrue("событие Error доставлено", events.any { it is GenerationEvent.Error })
        assertTrue(events.none { it is GenerationEvent.Cancelled })
        assertEquals(0, mock.inFlight.get())
    }

    @Test
    fun `смена сети в ходе сессии - NETWORK_CHANGED с частичным топом`() = runBlocking {
        // P2 (этап 15): отпечаток сменился после поколения 0 — сессия
        // останавливается, накопленный топ сохраняется, Error с partialResult.
        val mock = MockX2(::mockFitness, delayMs = 5)
        val gen0Done = CompletableDeferred<Unit>()
        var switched = false
        val inputs = SessionInputs(
            space = TestSupport.space,
            engine = TestSupport.engine,
            cache = null,
            runner = mock,
            fitnessConfig = FitnessCalculator.FitnessConfig(),
            networkFingerprint = "fp-session",
            packCommands = packClis(),
            ownListCommands = emptyList(),
            log = { },
            fingerprintProvider = {
                // После первого события GenerationCompleted сеть «сменилась».
                if (!switched) {
                    if (gen0Done.isCompleted) switched = true
                    "fp-session"
                } else {
                    "fp-other-network"
                }
            },
        )
        val events = mutableListOf<GenerationEvent>()
        val outcome = runGenerationSession(
            inputs,
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 42L,
            onEvent = { ev ->
                if (ev is GenerationEvent.GenerationCompleted && ev.generation == 0) {
                    gen0Done.complete(Unit)
                }
                events.add(ev)
            },
        )
        assertTrue("смена сети → Error с частичным результатом",
            outcome is GenerationOutcome.Error)
        val error = outcome as GenerationOutcome.Error
        assertNotNull(error.partialResult)
        assertTrue("накопленный топ сохранён", error.partialResult!!.top.isNotEmpty())
        assertTrue("сообщение о смене сети",
            error.message.contains("Сеть изменилась"))
        assertTrue(events.none { it is GenerationEvent.Cancelled })
        assertEquals(0, mock.inFlight.get())
    }

    @Test
    fun `прогресс - события Progress обновляют счётчики до терминала`() = runBlocking {
        val mock = MockX2(::mockFitness, delayMs = 5)
        val events = mutableListOf<GenerationEvent>()
        runGenerationSession(
            inputs(mock),
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 42L,
            onEvent = { events.add(it) },
        )
        val progresses = events.filterIsInstance<GenerationEvent.Progress>()
        assertTrue("есть события Progress внутри поколений", progresses.isNotEmpty())
        // Оценено всего монотонно растёт; последнее ≤ populationSize*(gen+1).
        val totals = progresses.map { it.evaluatedTotal }
        assertEquals("монотонный рост оценок", totals, totals.sorted())
        assertTrue(totals.last() >= 8)
        // Порядок контракта: Started первым, терминал последним.
        assertTrue(events.first() is GenerationEvent.Started)
        assertTrue(events.last() is GenerationEvent.Completed)
    }

    // ------------------------------------------------------ 11 (K3/K4, этап 4)

    @Test
    fun `скан-бюджет - Error с partialResult а не Cancelled`() = runBlocking {
        // K3/K4: отказ скан-бюджета (ScanBudgetStoppedException от фасада)
        // — НЕ отмена пользователя: сессия завершается Error с накопленным
        // (partial) результатом, UI получает сохранённый топ.
        val evaluated = AtomicInteger()
        val runner = X2Runner { cli ->
            if (evaluated.incrementAndGet() > 3) {
                throw io.github.romanvht.byedpi.utility.ScanBudgetStoppedException(
                    "scan budget: остановлен пользователем или истёк таймаут",
                )
            }
            X2RunOutcome(
                result = X2Result(
                    https = 0.5f, videoStart = null, dnsMedianMs = null,
                    latencyMs = 0L, pass1 = null, pass2 = null,
                    stability = null, rawLog = "mock: $cli",
                ),
            )
        }
        val events = mutableListOf<GenerationEvent>()
        val outcome = runGenerationSession(
            inputs(runner),
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 42L,
            onEvent = { events.add(it) },
        )

        assertTrue("скан-бюджет даёт Error, а не Cancelled", outcome is GenerationOutcome.Error)
        assertFalse(outcome.cancelled)
        val partial = (outcome as GenerationOutcome.Error).partialResult
        assertNotNull("partialResult передан (накопленный результат)", partial)
        assertTrue("накопленный топ не пуст", partial!!.top.isNotEmpty())
        assertEquals(0.5f, partial.best!!.fitness, 1e-6f)

        val errorEvent = events.filterIsInstance<GenerationEvent.Error>().single()
        assertNotNull("событие Error несёт partialResult", errorEvent.partialResult)
        assertTrue("сообщение пользователю о лимите соединений",
            errorEvent.message.contains("лимит"))
        assertTrue(events.none { it is GenerationEvent.Cancelled })
    }

    // --------------------------------------------- чекпоинты (K5b, этап 8)

    /** Фейк-хранилище чекпоинтов (сохранения/удаления со счётчиками). */
    private class FakeCheckpoints : SessionCheckpoints {
        val saves = mutableListOf<SessionCheckpoint>()
        var deletes = 0
        override fun save(checkpoint: SessionCheckpoint): Boolean {
            saves.add(checkpoint)
            return true
        }
        override fun delete(): Boolean {
            deletes++
            return true
        }
    }

    @Test
    fun `чекпоинты - сохраняются по поколениям и удаляются при Completed`() = runBlocking {
        val checkpoints = FakeCheckpoints()
        val mock = MockX2(::mockFitness)
        val outcome = runGenerationSession(
            inputs(mock),
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 42L,
            onEvent = { },
            checkpoints = checkpoints,
        )
        assertTrue(outcome is GenerationOutcome.Completed)
        // Чекпоинт после КАЖДОГО завершённого поколения (0..последнего) —
        // завершение по target может оборвать раньше; минимум 1.
        assertTrue("чекпоинты сохраняются по поколениям", checkpoints.saves.isNotEmpty())
        assertEquals("штатное завершение удаляет чекпоинт", 1, checkpoints.deletes)
        val last = checkpoints.saves.last()
        assertEquals("популяция в чекпоинте — CLI + fitness",
            last.population.size, last.population.count { it.cli.isNotEmpty() })
        assertEquals("fingerprint сессии — в чекпоинте",
            "test-fingerprint", last.networkFingerprint)
        assertEquals("реальный profileHash сессии — в чекпоинте",
            TEST_PROFILE_HASH, last.profileHash)
    }

    @Test
    fun `чекпоинт при отмене сохраняется для продолжения`() = runBlocking {
        val checkpoints = FakeCheckpoints()
        val mock = MockX2(::mockFitness, delayMs = 20)
        val gen0Done = CompletableDeferred<Unit>()
        val job = launch {
            runGenerationSession(
                inputs(mock),
                GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
                randomSeed = 42L,
                onEvent = { ev ->
                    if (ev is GenerationEvent.GenerationCompleted && ev.generation == 0) {
                        gen0Done.complete(Unit)
                    }
                },
                checkpoints = checkpoints,
            )
        }
        // Детерминированная точка: поколение 0 завершено (чекпоинт сохранён),
        // сессия ещё идёт — отменяем.
        gen0Done.await()
        job.cancel()
        withTimeoutOrNull(2_000) { job.join() }
        assertTrue("чекпоинт поколения 0 сохранён до отмены", checkpoints.saves.isNotEmpty())
        assertEquals("при отмене чекпоинт НЕ удаляется (продолжение возможно)",
            0, checkpoints.deletes)
        assertEquals("чекпоинт отмены хранит реальный profileHash",
            TEST_PROFILE_HASH, checkpoints.saves.last().profileHash)
    }

    @Test
    fun `возобновление - совместимый чекпоинт не переоценивает популяцию`() = runBlocking {
        // Чекпоинт: 1 завершённое поколение с популяцией из пака S (оценены).
        val population = TestSupport.packS22.take(8).mapNotNull { (_, cli) ->
            TestSupport.space.fromCli(cli)?.let {
                SessionCheckpointIndividual(TestSupport.space.toCli(it), 0.5f, fromCache = false)
            }
        }
        val checkpoint = SessionCheckpoint(
            createdAt = 0L, updatedAt = 0L,
            params = GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            networkFingerprint = "test-fingerprint",
            profileHash = TEST_PROFILE_HASH,
            randomSeed = 42L,
            generation = 1,
            population = population,
            importance = emptyMap(),
            importanceLowConfidence = true,
            frozen = emptySet(),
            x2Runs = 8, cacheHits = 0,
        )
        val mock = MockX2(::mockFitness)
        val events = mutableListOf<GenerationEvent>()
        val outcome = runGenerationSession(
            inputs(mock),
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 999L,
            onEvent = { events.add(it) },
            resume = checkpoint,
        )
        assertTrue(outcome is GenerationOutcome.Completed)
        val started = events.first() as GenerationEvent.Started
        assertEquals(8, started.populationSize)
        // Посевная популяция (8 особей чекпоинта) переоценки не требует:
        // X2-вызовов меньше, чем в полной сессии (8 × 6 поколений).
        assertTrue(
            "после возобновления X2-вызовов меньше полной сессии (${mock.calls.get()})",
            mock.calls.get() < 8 * 6,
        )
    }

    @Test
    fun `возобновление - несовместимый чекпоинт игнорируется сессией с нуля`() = runBlocking {
        val population = listOf(
            SessionCheckpointIndividual("cli-from-checkpoint", 0.9f, fromCache = false),
        )
        val checkpoint = SessionCheckpoint(
            createdAt = 0L, updatedAt = 0L,
            params = GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            networkFingerprint = "OTHER-NETWORK", // чужая сеть
            profileHash = TEST_PROFILE_HASH,
            randomSeed = 42L,
            generation = 1,
            population = population,
            importance = emptyMap(),
            importanceLowConfidence = true,
            frozen = emptySet(),
            x2Runs = 8, cacheHits = 0,
        )
        val mock = MockX2(::mockFitness)
        runGenerationSession(
            inputs(mock), // fingerprint "test-fingerprint" — не совпадает
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 42L,
            onEvent = { },
            resume = checkpoint,
        )
        assertTrue("сессия с нуля: посевная популяция оценивается полностью",
            mock.calls.get() >= 8)
    }

    @Test
    fun `возобновление - чекпоинт с другим profileHash игнорируется`() = runBlocking {
        val population = TestSupport.packS22.take(8).mapNotNull { (_, cli) ->
            TestSupport.space.fromCli(cli)?.let {
                SessionCheckpointIndividual(TestSupport.space.toCli(it), 0.5f, fromCache = false)
            }
        }
        val checkpoint = SessionCheckpoint(
            createdAt = 0L, updatedAt = 0L,
            params = GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            networkFingerprint = "test-fingerprint",
            profileHash = "other-profile", // профиль не совпадает с inputs
            randomSeed = 42L,
            generation = 1,
            population = population,
            importance = emptyMap(),
            importanceLowConfidence = true,
            frozen = emptySet(),
            x2Runs = 8, cacheHits = 0,
        )
        val mock = MockX2(::mockFitness)
        runGenerationSession(
            inputs(mock),
            GenerationParams(populationSize = 8, generations = 5, targetFitness = 0.85f),
            randomSeed = 42L,
            onEvent = { },
            resume = checkpoint,
        )
        assertTrue("несовместимый профиль — сессия с нуля (оценка популяции заново)",
            mock.calls.get() >= 8)
    }
}
