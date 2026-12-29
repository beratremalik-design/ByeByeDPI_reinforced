package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.search.Individual
import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.ui.BestMetrics
import io.github.romanvht.byedpi.generator.ui.GeneratorUiReducer
import io.github.romanvht.byedpi.generator.ui.GeneratorUiState
import io.github.romanvht.byedpi.generator.ui.PinMessage
import io.github.romanvht.byedpi.generator.ui.SessionMessage
import io.github.romanvht.byedpi.generator.ui.UiStrategyRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Редукции событий Шага 6 → GeneratorUiState (Шаг 7, §8) — чистые JVM-
 * тесты (чек-лист §7 п.5: «ViewModel/UiState-редукции событий на JVM»).
 * Полный сценарий: Started → (GenerationCompleted → StrategyFound)+ →
 * Completed | Cancelled | Error (контракт GenerationEvents.kt Шага 6).
 */
class GeneratorUiReducerTest {

    private fun individual(
        cli: String,
        fitness: Float,
        fromCache: Boolean = false,
    ) = Individual(Strategy(emptyList()), cli, fitness, fromCache)

    private fun result(
        bestCli: String?,
        bestFitness: Float,
        top: List<Individual>,
        reason: TerminationReason = TerminationReason.GENERATIONS_DONE,
        importance: Map<String, Double> = emptyMap(),
        lowConfidence: Boolean = false,
    ) = SearchResult(
        best = bestCli?.let { individual(it, bestFitness) },
        top = top,
        generations = top.size,
        reason = reason,
        importance = importance,
        importanceLowConfidence = lowConfidence,
        frozen = emptySet(),
        x2Runs = top.size,
        cacheHits = 0,
    )

    private fun started(state: GeneratorUiState = GeneratorUiReducer.initial()): GeneratorUiState =
        GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Started(
                populationSize = 12,
                generations = 10,
                targetFitness = 0.85f,
                seedsSupplied = 22,
                cacheEntries = 5,
                networkFingerprint = "fp-A",
            ),
        )

    // -------------------------------------------------- полный сценарий

    @Test
    fun `initial state has sensible defaults`() {
        val state = GeneratorUiReducer.initial()
        assertFalse(state.isRunning)
        assertEquals(0, state.currentGeneration)
        assertEquals(0, state.totalGenerations)
        assertEquals(-1f, state.bestFitness)
        assertNull(state.bestCli)
        assertNull(state.bestHttps)
        assertNull(state.bestVideo)
        assertTrue(state.topStrategies.isEmpty())
        assertTrue(state.importantParams.isEmpty())
        assertFalse(state.importanceLowConfidence)
        assertNull(state.error)
        assertFalse(state.batteryWarning)
        assertFalse(state.canPinTop)
    }

    @Test
    fun `Started resets previous session and captures plan`() {
        val dirty = GeneratorUiState(
            isRunning = false,
            bestFitness = 0.7f,
            bestCli = "old",
            error = "old error",
            canPinTop = true,
            sessionMessage = SessionMessage.GENERATIONS_DONE,
        )
        val state = started(dirty)
        assertTrue(state.isRunning)
        assertEquals(0, state.currentGeneration)
        assertEquals(10, state.totalGenerations)
        assertEquals(-1f, state.bestFitness)
        assertNull(state.bestCli)
        assertNull(state.bestHttps)
        assertNull(state.bestVideo)
        assertTrue(state.topStrategies.isEmpty())
        assertTrue(state.importantParams.isEmpty())
        assertNull(state.error)
        assertFalse(state.canPinTop)
        assertEquals(SessionMessage.RUNNING, state.sessionMessage)
        assertEquals("fp-A", state.networkFingerprint)
    }

    @Test
    fun `full completed session keeps UI contract`() {
        var state = started()

        // Поколение 0: важности отсортированы, прогресс 1/10, карточку
        // ведёт ТОЛЬКО StrategyFound (строгое улучшение сессии).
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.GenerationCompleted(
                generation = 0,
                bestFitness = 0.2f,
                bestCli = "cli-0",
                importance = mapOf("split" to 0.5, "fake-sni" to 0.9),
                importanceLowConfidence = true,
            ),
        )
        assertEquals(1, state.currentGeneration)
        assertEquals(listOf("fake-sni", "split"), state.importantParams.map { it.name })
        assertTrue(state.importanceLowConfidence)
        assertEquals(-1f, state.bestFitness)
        assertNull(state.bestCli)
        assertTrue(state.isRunning)

        // StrategyFound: строгое улучшение — карточка обновляется.
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(0, 0.2f, "cli-0", fromCache = false),
        )
        assertEquals(0.2f, state.bestFitness)
        assertEquals("cli-0", state.bestCli)
        assertFalse(state.bestFromCache)

        // Повторный SF с тем же fitness — НЕ изменение (строгое улучшение).
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(0, 0.2f, "cli-other", fromCache = true),
        )
        assertEquals("cli-0", state.bestCli)
        assertFalse(state.bestFromCache)

        // Новое улучшение из кэша.
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(1, 0.3f, "cli-best", fromCache = true),
        )
        assertEquals(0.3f, state.bestFitness)
        assertEquals("cli-best", state.bestCli)
        assertTrue(state.bestFromCache)

        // Терминал Completed: топ-5 (из 7), финальные важности, canPinTop.
        val top = (1..7).map { individual("cli-$it", 0.1f * (7 - it)) }
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Completed(
                result(
                    bestCli = "cli-best",
                    bestFitness = 0.3f,
                    top = top,
                    reason = TerminationReason.GENERATIONS_DONE,
                    importance = mapOf("ttl" to 0.1, "split" to 0.8, "fake-sni" to 0.6),
                    lowConfidence = false,
                ),
            ),
        )
        assertFalse(state.isRunning)
        assertTrue(state.canPinTop)
        assertNull(state.error)
        assertEquals(SessionMessage.GENERATIONS_DONE, state.sessionMessage)
        assertEquals(5, state.topStrategies.size)
        assertEquals((1..5).toList(), state.topStrategies.map { it.position })
        assertEquals(top.take(5).map { it.cli }, state.topStrategies.map { it.cli })
        assertEquals(listOf("split", "fake-sni", "ttl"), state.importantParams.map { it.name })
        assertFalse(state.importanceLowConfidence)
        assertEquals(0.3f, state.bestFitness)
        assertEquals("cli-best", state.bestCli)
    }

    @Test
    fun `target reached terminal message`() {
        var state = started()
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Completed(
                result("cli", 0.9f, listOf(individual("cli", 0.9f)), TerminationReason.TARGET_REACHED),
            ),
        )
        assertEquals(SessionMessage.TARGET_REACHED, state.sessionMessage)
        assertFalse(state.isRunning)
        assertTrue(state.canPinTop)
    }

    @Test
    fun `cancelled terminal keeps partial top and card`() {
        var state = started()
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(0, 0.25f, "cli-partial", fromCache = false),
        )
        val top = (1..3).map { individual("cli-p$it", 0.05f * (3 - it)) }
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Cancelled(
                result(
                    bestCli = "cli-partial",
                    bestFitness = 0.25f,
                    top = top,
                    reason = TerminationReason.CANCELLED,
                ),
            ),
        )
        assertFalse(state.isRunning)
        assertTrue(state.canPinTop)
        assertEquals(SessionMessage.STOPPED, state.sessionMessage)
        assertEquals(3, state.topStrategies.size)
        assertEquals("cli-partial", state.bestCli)
        assertEquals(0.25f, state.bestFitness)
        assertNull(state.error)
    }

    @Test
    fun `terminal with empty best keeps previous card`() {
        var state = started()
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(0, 0.4f, "cli-keep", fromCache = false),
        )
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Cancelled(result(null, -1f, emptyList(), TerminationReason.CANCELLED)),
        )
        // Мгновенная отмена (best=null) — карточка и важности не теряются.
        assertEquals("cli-keep", state.bestCli)
        assertEquals(0.4f, state.bestFitness)
        assertTrue(state.topStrategies.isEmpty())
        assertFalse(state.isRunning)
    }

    @Test
    fun `terminal empty importance does not wipe previous`() {
        var state = started()
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.GenerationCompleted(
                0, 0.1f, "cli-0",
                importance = mapOf("split" to 0.5), importanceLowConfidence = true,
            ),
        )
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Cancelled(
                result("cli-0", 0.1f, listOf(individual("cli-0", 0.1f)), lowConfidence = false),
            ),
        )
        // Финальные важности пусты (n < 2 — оценка не выполнялась) —
        // последние посчитанные сохраняются; флаг доверия — финальный
        // (терминал говорит, что оценка достигла доверия).
        assertEquals(listOf("split"), state.importantParams.map { it.name })
        assertFalse(state.importanceLowConfidence)
    }

    @Test
    fun `error terminal stops session without pin access`() {
        var state = started()
        state = GeneratorUiReducer.reduce(state, GenerationEvent.Error("конфиг вне границ"))
        assertFalse(state.isRunning)
        assertEquals("конфиг вне границ", state.error)
        assertFalse(state.canPinTop)
        // P5.3 (этапы 6/12): статус ERROR — не «Генерация идёт» и не «Остановлено».
        assertEquals(SessionMessage.ERROR, state.sessionMessage)
    }

    @Test
    fun `error with partialResult fills top and allows pin`() {
        // K3/K4 (этап 6): Error с partialResult (скан-бюджет) показывает
        // накопленный топ и позволяет закрепить.
        var state = started()
        val partial = result(
            bestCli = "best -s 1",
            bestFitness = 0.6f,
            top = listOf(individual("best -s 1", 0.6f), individual("second -s 2", 0.4f)),
            reason = TerminationReason.BUDGET_STOPPED,
        )
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Error("лимит диагностических соединений", partialResult = partial),
        )
        assertFalse(state.isRunning)
        assertEquals(SessionMessage.ERROR, state.sessionMessage)
        assertTrue("частичный топ доступен для закрепления", state.canPinTop)
        assertEquals(2, state.topStrategies.size)
        assertEquals("best -s 1", state.topStrategies.first().cli)
        assertEquals(0.6f, state.bestFitness, 1e-6f)
        assertEquals("best -s 1", state.bestCli)
        assertTrue(state.error!!.contains("лимит"))
    }

    @Test
    fun `error without partialResult keeps previous top without pin`() {
        var state = started()
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(0, 0.5f, "kept -s 1", fromCache = false),
        )
        state = GeneratorUiReducer.reduce(state, GenerationEvent.Error("preflight: VPN активен"))
        assertFalse(state.isRunning)
        assertEquals(SessionMessage.ERROR, state.sessionMessage)
        assertFalse("без частичного итога закрепление недоступно", state.canPinTop)
        // Карточка best не затирается (пользователь видит, что было найдено).
        assertEquals("kept -s 1", state.bestCli)
        assertEquals(0.5f, state.bestFitness, 1e-6f)
    }

    // ------------------------------------------------- вне-событийные

    @Test
    fun `progress updates counters without resetting best and top`() {
        // P5 (этап 12): Progress обновляет счётчики живого прогресса;
        // карточка best/топ не сбрасываются.
        var state = started()
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.StrategyFound(0, 0.5f, "best-cli", fromCache = false),
        )
        state = GeneratorUiReducer.reduce(
            state,
            GenerationEvent.Progress(
                generation = 1, evaluatedInGeneration = 5, totalInGeneration = 12,
                evaluatedTotal = 17, cacheHits = 3, x2Runs = 14,
                errorCount = 2, bestFitness = 0.5f, elapsedMs = 65_000L,
            ),
        )
        assertTrue(state.isRunning)
        assertEquals(17, state.evaluatedCandidates)
        assertEquals(3, state.cacheHits)
        assertEquals(2, state.x2Errors)
        assertEquals(65_000L, state.elapsedMs)
        assertEquals("карточка best не сброшена", "best-cli", state.bestCli)
        assertEquals(0.5f, state.bestFitness, 1e-6f)
        assertEquals(12 * 11, state.totalCandidates)
    }

    @Test
    fun `sessionEnded interrupts running session only`() {
        var state = started()
        state = GeneratorUiReducer.sessionEnded(state)
        assertFalse(state.isRunning)
        assertEquals(SessionMessage.INTERRUPTED, state.sessionMessage)

        // Терминал уже пришел — страховка ничего не меняет.
        val done = state.copy(isRunning = false, sessionMessage = SessionMessage.STOPPED)
        val untouched = GeneratorUiReducer.sessionEnded(done)
        assertEquals(SessionMessage.STOPPED, untouched.sessionMessage)
        assertFalse(untouched.isRunning)
    }

    @Test
    fun `battery disclaimer applies below 20 percent`() {
        var state = GeneratorUiReducer.markBattery(GeneratorUiReducer.initial(), 19)
        assertTrue(state.batteryWarning)
        state = GeneratorUiReducer.markBattery(state, 20)
        assertFalse(state.batteryWarning)
        state = GeneratorUiReducer.markBattery(state, 0)
        assertTrue(state.batteryWarning)
        // Недоступен (BatteryManager не дал значение) — не предупреждаем.
        state = GeneratorUiReducer.markBattery(state, -1)
        assertFalse(state.batteryWarning)
    }

    @Test
    fun `best metrics fill card progress bars`() {
        val state = GeneratorUiReducer.setBestMetrics(
            GeneratorUiReducer.initial(),
            BestMetrics(https = 0.5f, videoStart = null),
        )
        assertEquals(0.5f, state.bestHttps)
        assertNull(state.bestVideo)
        val cleared = GeneratorUiReducer.setBestMetrics(state, null)
        assertNull(cleared.bestHttps)
        assertNull(cleared.bestVideo)
    }

    @Test
    fun `pin marks matching row and reports failure`() {
        val rows = listOf(
            UiStrategyRow(1, "cli-a", 0.5f),
            UiStrategyRow(2, "cli-b", 0.3f),
        )
        val state = GeneratorUiReducer.initial().copy(topStrategies = rows, canPinTop = true)

        val failed = GeneratorUiReducer.pinResult(state, "cli-a", added = false)
        assertEquals(PinMessage.PIN_FAILED, failed.pinMessage)
        assertFalse(failed.topStrategies[0].pinned)

        val pinned = GeneratorUiReducer.pinResult(state, "cli-b", added = true)
        assertEquals(PinMessage.PINNED, pinned.pinMessage)
        assertFalse(pinned.topStrategies[0].pinned)
        assertTrue(pinned.topStrategies[1].pinned)
    }

    @Test
    fun `discard removes row and renumbers positions`() {
        val rows = listOf(
            UiStrategyRow(1, "cli-a", 0.5f),
            UiStrategyRow(2, "cli-b", 0.3f),
            UiStrategyRow(3, "cli-c", 0.1f),
        )
        val state = GeneratorUiReducer.initial().copy(topStrategies = rows, canPinTop = true)
        val after = GeneratorUiReducer.discard(state, "cli-b")
        assertEquals(PinMessage.DISCARDED, after.pinMessage)
        assertEquals(listOf("cli-a", "cli-c"), after.topStrategies.map { it.cli })
        assertEquals(listOf(1, 2), after.topStrategies.map { it.position })

        // Нет такой строки — без изменений.
        val noop = GeneratorUiReducer.discard(after, "cli-z")
        assertEquals(after.topStrategies, noop.topStrategies)
    }

    @Test
    fun `clear pin message`() {
        val state = GeneratorUiReducer.initial().copy(pinMessage = PinMessage.PINNED)
        assertNull(GeneratorUiReducer.clearPinMessage(state).pinMessage)
    }
}
