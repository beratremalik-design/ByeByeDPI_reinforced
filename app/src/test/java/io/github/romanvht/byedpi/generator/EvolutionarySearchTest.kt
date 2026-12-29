package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.constraints.ValidationResult
import io.github.romanvht.byedpi.generator.search.EvolutionarySearch
import io.github.romanvht.byedpi.generator.search.FrozenTracker
import io.github.romanvht.byedpi.generator.search.CheckpointListener
import io.github.romanvht.byedpi.generator.search.EvaluationStatus
import io.github.romanvht.byedpi.generator.search.CheckpointSnapshot
import io.github.romanvht.byedpi.generator.search.GenerationListener
import io.github.romanvht.byedpi.generator.search.ResumeState
import io.github.romanvht.byedpi.generator.search.Individual
import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.search.X2RunOutcome
import io.github.romanvht.byedpi.generator.search.X2Runner
import io.github.romanvht.byedpi.generator.sampler.StrategySampler
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.x2.X2Result
import io.github.romanvht.byedpi.utility.ScanBudgetStoppedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

/**
 * Тесты EvolutionarySearch (Шаг 5, master-promt §5) на моке X2:
 * КРИТЕРИЙ ПРИЁМКИ №1 — «мок X2 (2–3 «хороших» параметра из 15):
 * находка fitness ≥ target за ≤ 10 поколений при population 12»;
 * посев/валидация; кэш; ошибка X2 → 0.0; отмена (cooperative);
 * мутация одного вхождения; кроссовер per-параметр; заморозка.
 *
 * МОК (критерий приёмки): fitness = 0.45·(proto) + 0.45·(fake-ttl-rand) +
 * 0.1·(pool-random) — ТРИ «хороших» параметра среди имён, присутствующих
 * в паке S (22 имени); max 1.0; target 0.85 требует proto+fake-ttl-rand
 * (0.9). В сидах №1..№12 (посев — первые 12) proto есть в №1/4/5/6/12,
 * fake-ttl-rand в №9/10, НО НИ ОДИН сид не содержит их ВМЕСТЕ
 * (попарная непересекаемость проверена при подготовке сессии) — цель
 * недостижима посевом (max посевного 0.45 < 0.85), поиск обязан найти её
 * эволюцией (рекомбинация кроссовером/мутацией). Равные веса 0.45/0.45 —
 * оба носителя в topHalf поколения 0, кроссовер обязан связать их.
 * pool-random в сидах №15/19 — вообще вне начальной популяции
 * (бонус-сигнал; в важности попадает только через мутации).
 */
class EvolutionarySearchTest {

    // ---------------------------------------------------------- мок X2

    /** Мок фасада X2: fitness по наличию «хороших» параметров в CLI. */
    private class MockX2Runner(
        private val fitnessOf: (String) -> Float?,
        private val delayMs: Long = 0,
        private val onStart: (() -> Unit)? = null,
    ) : X2Runner {
        val calls = AtomicInteger()
        val called: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override suspend fun run(cli: String): X2RunOutcome? {
            calls.incrementAndGet()
            called.add(cli)
            onStart?.invoke()
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            val f = fitnessOf(cli) ?: return null // ошибка X2 → null (fitness 0.0)
            return X2RunOutcome(
                result = X2Result(
                    https = f,
                    videoStart = null,
                    dnsMedianMs = null,
                    latencyMs = 0L, // без λ-штрафа — fitness == f
                    pass1 = null,
                    pass2 = null,
                    stability = null,
                    rawLog = "mock: $cli",
                ),
                x2TestId = "mock-folder",
            )
        }
    }

    // ----------------------------------------------------- вспомогательное

    /** Сиды: пак S №1..№22 — decode производственного блоба (вопрос №2). */
    private fun packSeeds(): List<Strategy> =
        TestSupport.packS22.mapNotNull { (_, cli) -> TestSupport.space.fromCli(cli) }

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

    /** Мок-фитнес: 0.5·proto + 0.4·fake-ttl-rand + 0.1·pool-random. */
    private fun mockFitness(cli: String): Float {
        val n = namesOf(cli)
        var f = 0f
        if ("proto" in n) f += 0.45f
        if ("fake-ttl-rand" in n) f += 0.45f
        if ("pool-random" in n) f += 0.1f
        return f
    }

    private fun sampler(seed: Long) =
        StrategySampler(TestSupport.space, TestSupport.engine, Random(seed))

    private fun searchFactory(
        runner: X2Runner,
        seed: Long,
        cache: StrategyCache? = null,
        onGeneration: GenerationListener? = null,
        onCheckpoint: CheckpointListener? = null,
    ) = EvolutionarySearch(
        space = TestSupport.space,
        engine = TestSupport.engine,
        sampler = sampler(seed),
        runner = runner,
        cache = cache,
        log = { },
        onGeneration = onGeneration,
        onCheckpoint = onCheckpoint,
        random = Random(seed),
    )

    // --------------------------------------------- КРИТЕРИЙ ПРИЁМКИ №1

    @Test
    fun `критерий приёмки 1 - мок X2 находит fitness не ниже target за 10 поколений`() =
        runBlocking {
            val seeds = packSeeds()
            assertTrue("сиды пака S должны парситься", seeds.size == 22)
            // Контроль дизайна мока: ни один сид №1..№12 не содержит
            // proto+fake-ttl-rand вместе (иначе цель достигалась бы посевом).
            for (i in 0 until 12) {
                val n = namesOf(TestSupport.space.toCli(seeds[i]))
                assertTrue(
                    "сид №${i + 1} не должен содержать оба хороших параметра",
                    !("proto" in n && "fake-ttl-rand" in n),
                )
            }

            val generations = mutableListOf<Int>()
            val runner = MockX2Runner(::mockFitness)
            val search = searchFactory(runner, seed = 42, onGeneration = { gen, _, _, _ ->
                synchronized(generations) { generations.add(gen) }
            })
            val result = search.search(
                SearchConfig(seedStrategies = seeds), // population 12, generations 10, target 0.85
                "fp-accept",
            )

            assertEquals(TerminationReason.TARGET_REACHED, result.reason)
            assertNotNull(result.best)
            assertTrue(
                "best fitness ${result.best!!.fitness} должен быть >= 0.85",
                result.best!!.fitness >= 0.85f,
            )
            assertTrue(
                "найдено за ${result.generations} поколений (лимит 10)",
                result.generations <= 10,
            )
            assertEquals("события поколений 0..N по порядку", (0..result.generations).toList(), generations.toList())
            // Все стратегии финального топа валидны
            assertTrue(
                result.top.all { TestSupport.engine.validate(it.strategy) is ValidationResult.Valid },
            )
        }

    @Test
    fun `важности хороших параметров в топе после поиска`() = runBlocking {
        val seeds = packSeeds()
        val runner = MockX2Runner(::mockFitness)
        val search = searchFactory(runner, seed = 42)
        val result = search.search(SearchConfig(seedStrategies = seeds), "fp-importance")
        val imp = result.importance
        assertTrue("важности должны быть рассчитаны", imp.isNotEmpty())
        val top = imp.entries.sortedByDescending { it.value }.take(3).map { it.key }
        assertTrue(
            "хорошие параметры в топ-3 важностей: $top",
            "proto" in top && "fake-ttl-rand" in top,
        )
    }

    // --------------------------------------------------------- seeding

    @Test
    fun `посев — популяция 12, дедуп, невалидные сиды пропускаются, топ валиден`() = runBlocking {
        val seeds = packSeeds() + packSeeds().take(3) // дубликаты — дедуп по CLI
        val invalidSeed = TestSupport.space.fromCli("--fake-ttl-rand 5:9 -t6") // исключение пары
        val all = listOfNotNull(invalidSeed) + seeds // невалидный — ПЕРВЫМ (дошёл до посева)
        val runner = MockX2Runner(::mockFitness)
        val search = searchFactory(runner, seed = 5)
        val result = search.search(SearchConfig(seedStrategies = all, generations = 5), "fp-seed")
        assertTrue(
            "финальная популяция близка к populationSize (дедуп CLI может дать 11 из 12)",
            result.top.size >= 11,
        )
        assertTrue(
            "все особи валидны (невалидный сид пропущен)",
            result.top.all { TestSupport.engine.validate(it.strategy) is ValidationResult.Valid },
        )
        assertTrue("топ отсортирован по убыванию fitness", isSorted(result.top))
    }

    private fun isSorted(top: List<Individual>): Boolean {
        val fits = top.map { it.fitness }
        return fits.zipWithNext().all { (a, b) -> a >= b }
    }

    // ------------------------------------------------------------- кэш

    @Test
    fun `кэш — повторный прогон с тем же fingerprint переиспользует сильные оценки`() =
        runBlocking {
            val file = File.createTempFile("cache_search", ".json")
            try {
                val cache = StrategyCache(file)
                val seeds = packSeeds()
                val runner1 = MockX2Runner(::mockFitness)
                val first = searchFactory(runner1, seed = 42, cache = cache)
                    .search(SearchConfig(seedStrategies = seeds, generations = 5), "fp-cache")
                assertTrue(first.x2Runs > 0)
                val text = file.readText()
                val strong = text.contains("\"fitness\":0.45") ||
                    text.contains("\"fitness\":0.9") ||
                    text.contains("\"fitness\": 0.45")
                assertTrue("в кэше должны быть сильные записи (> 0.3)", strong)

                val runner2 = MockX2Runner(::mockFitness)
                val second = searchFactory(runner2, seed = 42, cache = cache)
                    .search(SearchConfig(seedStrategies = seeds, generations = 5), "fp-cache")
                assertTrue(
                    "повторный прогон должен иметь попадания кэша (${second.cacheHits})",
                    second.cacheHits > 0,
                )
                assertTrue(
                    "повторный прогон экономит X2-вызовы (${second.x2Runs} vs ${first.x2Runs})",
                    second.x2Runs < first.x2Runs,
                )
            } finally {
                file.delete()
            }
        }

    // --------------------------------------------- ошибка X2 → fitness 0.0

    @Test
    fun `ошибка X2 — fitness 0 и поиск не прерывается`() = runBlocking {
        val seeds = packSeeds()
        val runner = MockX2Runner(fitnessOf = { null }) // все прогоны «падают»
        val result = searchFactory(runner, seed = 11)
            .search(SearchConfig(seedStrategies = seeds, generations = 5), "fp-error")
        assertEquals(TerminationReason.GENERATIONS_DONE, result.reason)
        assertNotNull(result.best)
        assertEquals(0f, result.best!!.fitness, 1e-6f)
        assertTrue(result.x2Runs > 0)
        assertTrue(
            "все особи валидны и после ошибок X2",
            result.top.all { TestSupport.engine.validate(it.strategy) is ValidationResult.Valid },
        )
    }

    // ------------------------------------------------------------ отмена

    @Test
    fun `отмена между поколениями - cancelled с накопленным, повторный запуск работает`() =
        runBlocking {
            val seeds = packSeeds()
            var job: Job? = null
            val runner = MockX2Runner(::mockFitness)
            val search = searchFactory(runner, seed = 3, onGeneration = { gen, _, _, _ ->
                if (gen == 0) job?.cancel() // отмена после оценки поколения 0
            })
            var result: SearchResult? = null
            job = launch { result = search.search(SearchConfig(seedStrategies = seeds), "fp-cancel") }
            job.join()
            val r = result!!
            assertEquals(TerminationReason.CANCELLED, r.reason)
            assertEquals("поколение 0 успело оцениться", 0, r.generations)
            assertNotNull("накопленный best от поколения 0", r.best)
            assertEquals(12, r.x2Runs) // 12 оценок посевной популяции выполнено

            // Повторный запуск после отмены — работает (состояние только локальное)
            val runner2 = MockX2Runner(::mockFitness)
            val again = searchFactory(runner2, seed = 3)
                .search(SearchConfig(seedStrategies = seeds, generations = 5), "fp-cancel2")
            assertTrue(
                again.reason == TerminationReason.GENERATIONS_DONE ||
                    again.reason == TerminationReason.TARGET_REACHED,
            )
        }

    @Test
    fun `отмена во время X2-прогона - быстрое завершение без исключений`() = runBlocking {
        val seeds = packSeeds()
        val started = CompletableDeferred<Unit>()
        val runner = MockX2Runner(::mockFitness, delayMs = 5_000, onStart = { started.complete(Unit) })
        val search = searchFactory(runner, seed = 3)
        val job = launch {
            search.search(SearchConfig(seedStrategies = seeds, generations = 10), "fp-cancel-mid")
        }
        started.await() // первый X2-прогон начался (висит в delay)
        job.cancelAndJoin() // должно завершиться быстро (cooperative cancellation)
        assertTrue("задача отменена", !job.isActive)
    }

    // --------------------------------------------------- мутация/кроссовер

    @Test
    fun `мутация меняет ОДНО вхождение multi-параметра и сохраняет валидность`() {
        val strategy = TestSupport.space.fromCli(
            "-An -f1 -s1+s -s5 -s9+s",
        ) ?: error("стратегия должна парситься")
        val search = searchFactory(MockX2Runner(fitnessOf = { 0f }), seed = 99)
        // Все параметры кроме split заморожены — мутация обязана работать
        // только со split (master-promt §5: multi — ОДНО вхождение).
        val frozen = TestSupport.spec.parameters.map { it.name }.filter { it != "split" }.toSet()
        repeat(50) {
            val mutant = search.mutate(strategy, importance = mapOf("split" to 1.0), frozen = frozen)
            assertTrue(
                "мутант валиден: ${TestSupport.space.toCli(mutant)}",
                TestSupport.engine.validate(mutant) is ValidationResult.Valid,
            )
            val splitCount = mutant.groups.sumOf { g -> g.entries.count { it.name == "split" } }
            assertTrue(
                "одна операция меняет число вхождений не более чем на 1 (было 3, стало $splitCount)",
                splitCount in 2..4,
            )
        }
    }

    @Test
    fun `мутация исключает frozen-параметры`() {
        val strategy = TestSupport.space.fromCli("-An -f1 -s1+s") ?: error("парсинг")
        val search = searchFactory(MockX2Runner(fitnessOf = { 0f }), seed = 17)
        // Всё заморожено, кроме несуществующего в стратегии pool-random:
        // мутация может только добавить его (или ничего).
        val frozen = TestSupport.spec.parameters.map { it.name }.filter { it != "pool-random" }.toSet()
        repeat(20) {
            val mutant = search.mutate(strategy, importance = emptyMap(), frozen = frozen)
            assertTrue(TestSupport.engine.validate(mutant) is ValidationResult.Valid)
            // split не тронут (frozen): то же число вхождений
            assertEquals(1, mutant.groups.sumOf { g -> g.entries.count { it.name == "split" } })
            // fake не тронут: то же значение
            val fakeBefore = strategy.groups.first { it.entries.any { e -> e.name == "fake" } }
                .entries.first { it.name == "fake" }
            val fakeAfter = mutant.groups.first { it.entries.any { e -> e.name == "fake" } }
                .entries.first { it.name == "fake" }
            assertEquals(fakeBefore.value, fakeAfter.value)
        }
    }

    @Test
    fun `кроссовер - потомок из параметров родителей и валиден`() {
        val a = TestSupport.space.fromCli(TestSupport.packS22[0].second)!!
        val b = TestSupport.space.fromCli(TestSupport.packS22[1].second)!!
        val search = searchFactory(MockX2Runner(fitnessOf = { 0f }), seed = 123)
        val namesA = namesOf(TestSupport.space.toCli(a))
        val namesB = namesOf(TestSupport.space.toCli(b))
        repeat(50) {
            val child = search.crossover(a, b)
            assertNotNull("при валидных родителях кроссовер обязан дать потомка", child)
            assertTrue(TestSupport.engine.validate(child!!) is ValidationResult.Valid)
            val childNames = namesOf(TestSupport.space.toCli(child))
            val union = namesA + namesB
            val extra = childNames - union
            assertTrue("потомок содержит посторонние параметры: $extra", extra.isEmpty())
        }
    }

    // -------------------------------------------------------- заморозка

    @Test
    fun `заморозка - importance ниже порога три поколения подряд`() {
        val tracker = FrozenTracker()
        tracker.update(mapOf("quiet" to 0.04, "active" to 0.5))
        assertTrue(tracker.frozen().isEmpty())
        tracker.update(mapOf("quiet" to 0.03, "active" to 0.5))
        assertTrue(tracker.frozen().isEmpty())
        tracker.update(mapOf("quiet" to 0.01, "active" to 0.4))
        assertEquals(setOf("quiet"), tracker.frozen())
        // восстановление важности снимает заморозку (счётчик сброшен)
        tracker.update(mapOf("quiet" to 0.5))
        assertTrue(tracker.frozen().isEmpty())
        // два подряд после сброса — ещё не заморожен
        tracker.update(mapOf("quiet" to 0.02))
        tracker.update(mapOf("quiet" to 0.01))
        assertTrue(tracker.frozen().isEmpty())
        tracker.update(mapOf("quiet" to 0.01))
        assertEquals(setOf("quiet"), tracker.frozen())
        // пропущенное поколение (нет имени в отчёте) не сбрасывает счётчик
        tracker.update(mapOf("other" to 0.9))
        assertEquals(setOf("quiet"), tracker.frozen())
    }

    // ------------------------------------- K3 (этап 4): отмена ≠ ошибки ≠ бюджет

    /**
     * Раннер, бросающий исключение [factory] с N-го вызова (первые
     * [successFirst] вызовов возвращают валидный результат).
     */
    private class ThrowingX2Runner(
        private val successFirst: Int,
        private val factory: () -> Exception,
    ) : X2Runner {
        val calls = AtomicInteger()

        override suspend fun run(cli: String): X2RunOutcome? {
            if (calls.incrementAndGet() > successFirst) throw factory()
            return X2RunOutcome(
                result = X2Result(
                    https = 0.5f, videoStart = null, dnsMedianMs = null,
                    latencyMs = 0L, pass1 = null, pass2 = null,
                    stability = null, rawLog = "mock: $cli",
                ),
            )
        }
    }

    @Test
    fun `таймаут раннера - fitness 0 статус ERROR_THRESHOLD при массовых сбоях`() = runBlocking {
        // K3 + P4 (этапы 4/12): стартовый таймаут движка — ошибка ОЦЕНКИ
        // (fitness 0.0), НЕ отмена («Остановлено» нет); при МАССОВЫХ сбоях
        // (все 8 кандидатов поколения) поиск останавливается с
        // ERROR_THRESHOLD и накопленным (пустым по fitness) топом.
        val runner = ThrowingX2Runner(successFirst = 0) { IllegalStateException("Native engine startup timed out") }
        val result = searchFactory(runner, seed = 7).search(
            SearchConfig(populationSize = 8, generations = 5, targetFitness = 0.85f,
                seedStrategies = packSeeds()),
            "fp-k3-timeout",
        )
        assertEquals("массовые ошибки → ERROR_THRESHOLD (не CANCELLED)",
            TerminationReason.ERROR_THRESHOLD, result.reason)
        assertEquals("все стратегии с fitness 0.0", 0.0f, result.best!!.fitness, 1e-6f)
        assertTrue("топ накоплен (особи-ошибки видны)", result.top.isNotEmpty())
        assertTrue("ошибки посчитаны", result.errorCount >= 4)
        assertTrue("статусы дошли до результата (TIMEOUT/ENGINE_ERROR)",
            result.statusCounts.containsKey(EvaluationStatus.TIMEOUT) ||
                result.statusCounts.containsKey(EvaluationStatus.ENGINE_ERROR))
        assertTrue("последняя ошибка не пуста", !result.lastError.isNullOrBlank())
    }

    /** Раннер, падающий [failCalls] первых вызовов подряд, далее — успех. */
    private class FailFirstRunner(private val failCalls: Int) : X2Runner {
        val calls = AtomicInteger()

        override suspend fun run(cli: String): X2RunOutcome? {
            if (calls.incrementAndGet() <= failCalls) {
                throw IllegalStateException("engine hiccup #$calls")
            }
            return X2RunOutcome(
                result = X2Result(
                    https = 0.5f, videoStart = null, dnsMedianMs = null,
                    latencyMs = 0L, pass1 = null, pass2 = null,
                    stability = null, rawLog = "mock: $cli",
                ),
            )
        }
    }

    @Test
    fun `одна ошибка движка - fitness 0 сессия продолжается до цели`() = runBlocking {
        // P4 (этап 12): кандидат, у которого И повтор не удался (2 сбоя
        // подряд — X2_EVALUATION_ATTEMPTS), получает fitness 0.0 со статусом
        // ENGINE_ERROR; сессия продолжается и завершается штатно (порог
        // ошибок не достигнут), ошибка не попадает в важности.
        val runner = FailFirstRunner(failCalls = 2)
        val result = searchFactory(runner, seed = 42).search(
            SearchConfig(populationSize = 8, generations = 5, targetFitness = 0.85f,
                seedStrategies = packSeeds()),
            "fp-k3-single-error",
        )
        assertEquals(TerminationReason.GENERATIONS_DONE, result.reason)
        assertTrue("сбой (с повтором) посчитан одной ошибкой",
            result.errorCount >= 1)
        assertTrue("успешные оценки дали fitness > 0", result.best!!.fitness > 0f)
        assertTrue("статус ошибки дошел до результата",
            (result.statusCounts[EvaluationStatus.ENGINE_ERROR] ?: 0) >= 1)
        // Retry сработал: первый кандидат потребовал 2 вызова runner.
        assertTrue("повтор — фактические вызовы runner", runner.calls.get() >= 9)
    }

    @Test
    fun `скан-бюджет - BUDGET_STOPPED с накопленным частичным топом`() = runBlocking {
        // K3/K4: отказ скан-бюджета — НЕ отмена: поиск завершается
        // reason=BUDGET_STOPPED с непустым накопленным топом (частичные
        // оценки поколения сохраняются).
        val runner = ThrowingX2Runner(successFirst = 3) { ScanBudgetStoppedException("scan budget: stopped") }
        val result = searchFactory(runner, seed = 42).search(
            SearchConfig(populationSize = 8, generations = 5, targetFitness = 0.85f,
                seedStrategies = packSeeds()),
            "fp-k3-budget",
        )
        assertEquals(TerminationReason.BUDGET_STOPPED, result.reason)
        assertTrue("накопленный топ не пуст (частичные оценки сохранены)",
            result.top.isNotEmpty())
        assertTrue("лучший fitness — из успешных оценок до отказа бюджета",
            result.best!!.fitness > 0f)
        assertEquals(0.5f, result.best!!.fitness, 1e-6f)
    }

    @Test
    fun `чужой CancellationException при активной корутине - оценка ошибкой не отмена`() =
        runBlocking {
            // K3: раннер бросает CancellationException, пока корутина поиска
            // АКТИВНА — это ошибка оценки (fitness 0.0), сессия продолжается
            // и завершается штатным терминалом, а не CANCELLED.
            val runner = ThrowingX2Runner(successFirst = 0) {
                CancellationException("foreign cancellation (timeout/budget mishandled upstream)")
            }
            val result = searchFactory(runner, seed = 7).search(
                SearchConfig(populationSize = 8, generations = 5, targetFitness = 0.85f,
                    seedStrategies = packSeeds()),
                "fp-k3-foreign-ce",
            )
            // P4 (этап 12): чужая CE — ошибки оценок; при массовых сбоях
            // поиск останавливается с ERROR_THRESHOLD (не CANCELLED).
            assertEquals(TerminationReason.ERROR_THRESHOLD, result.reason)
            assertEquals(0.0f, result.best!!.fitness, 1e-6f)
        }

    // ------------------------------------ K5b (этап 8): возобновление сессии

    @Test
    fun `возобновление - популяция не переоценивается X2 вызовов меньше`() = runBlocking {
        // Прерванная сессия: 3 поколения завершены — чекпоинт-снимок.
        val freshRunner = MockX2Runner(::mockFitness)
        val config = SearchConfig(
            populationSize = 8, generations = 5, targetFitness = 0.85f,
            seedStrategies = packSeeds(),
        )
        val fresh = searchFactory(freshRunner, seed = 42).search(config, "fp-resume")

        // Возобновление с поколения 2: популяция — топ прерванной сессии
        // (fitness ≥ 0 — уже оценены), поиск продолжается до 5 поколений.
        val resumeRunner = MockX2Runner(::mockFitness)
        val resumed = searchFactory(resumeRunner, seed = 7).search(
            config, "fp-resume",
            ResumeState(
                seedDerived = 1000L,
                completedGeneration = 2,
                population = fresh.top,
                importance = fresh.importance,
                importanceLowConfidence = fresh.importanceLowConfidence,
                frozen = fresh.frozen,
                x2Runs = fresh.x2Runs,
                cacheHits = fresh.cacheHits,
            ),
        )

        assertEquals("продолжение доведено до исчерпания поколений",
            TerminationReason.GENERATIONS_DONE, resumed.reason)
        assertEquals("generationsDone — до 5 (не с нуля)", 5, resumed.generations)
        assertTrue(
            "возобновлённая сессия вызывает X2 МЕНЬШЕ полной (${resumeRunner.calls.get()} vs ${freshRunner.calls.get()})",
            resumeRunner.calls.get() < freshRunner.calls.get(),
        )
        assertTrue("итог содержит продолжение топа", resumed.top.isNotEmpty())
    }

    @Test
    fun `чекпоинт-листенер - снимок после каждого поколения`() = runBlocking {
        val snapshots = mutableListOf<CheckpointSnapshot>()
        val runner = MockX2Runner(::mockFitness)
        searchFactory(runner, seed = 42, onCheckpoint = { snapshots.add(it) }).search(
            SearchConfig(populationSize = 8, generations = 5, targetFitness = 0.85f,
                seedStrategies = packSeeds()),
            "fp-cp-listener",
        )
        // Поколение 0 (посев) + по одному на каждое следующее завершённое.
        assertTrue("снимок после каждого поколения", snapshots.size >= 2)
        assertEquals("номера поколений подряд с 0",
            (0 until snapshots.size).toList(), snapshots.map { it.generation })
        assertTrue(snapshots.last().population.all { it.fitness >= 0f && it.cli.isNotEmpty() })
        assertTrue(snapshots.last().x2Runs > 0)
    }
}
