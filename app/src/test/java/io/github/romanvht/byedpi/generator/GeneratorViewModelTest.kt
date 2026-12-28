package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationOutcome
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.search.Individual
import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.ui.BestMetrics
import io.github.romanvht.byedpi.generator.ui.GeneratorViewModel
import io.github.romanvht.byedpi.generator.ui.PinMessage
import io.github.romanvht.byedpi.generator.ui.SessionMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ViewModel экрана генератора на JVM (чек-лист §7 п.5: «ViewModel/UiState-
 * редукции событий на JVM (колбэк Flow — фиктивный сбор runFlow)»):
 * - сессия — suspend-путь [GeneratorViewModel.SessionStarter] (фейк
 *   повторяет контракт GeneratorOrchestrator.run: события через колбэк,
 *   итог — GenerationOutcome);
 * - остановка кнопкой → Cancelled-событие с накопленным топом ДОХОДИТ до
 *   редукции (ключевое свойство suspend-пути — см. KDoc ViewModel Шага 7;
 *   Flow-вариант runFlow теряет терминал при отмене коллектора — тест Шага 6);
 * - диспетчер сессии — Dispatchers.Unconfined (инъекция; Main на JVM нет);
 *   runBlocking — паттерн тестов Шагов 5–6 (kotlinx-coroutines-test не
 *   добавляется — зависимости не расширяются).
 */
class GeneratorViewModelTest {

    private val fp = FP_TEST

    /**
     * Фейк сессии: Started → блокировка на [gate] (если задана) →
     * при отмене — Cancelled с накопленным топом (поведение EvolutionarySearch
     * Шага 5: ловит CancellationException и возвращает partial).
     */
    private class FakeStarter(
        private val gate: CompletableDeferred<Unit>? = null,
        val snapshot: BestMetrics? = null,
    ) : GeneratorViewModel.SessionStarter {
        val paramsLog = mutableListOf<GenerationParams>()

        override suspend fun start(
            params: GenerationParams,
            onEvent: (GenerationEvent) -> Unit,
        ): GenerationOutcome {
            paramsLog.add(params)
            onEvent(startedEvent(FP_TEST))
            onEvent(
                GenerationEvent.GenerationCompleted(
                    0, 0.1f, "cli-1", mapOf("split" to 0.7), false,
                ),
            )
            onEvent(GenerationEvent.StrategyFound(0, 0.1f, "cli-1", fromCache = false))
            if (gate != null) {
                try {
                    gate.await()
                } catch (e: CancellationException) {
                    // Эволюционный поиск возвращает накопленное (Шаг 5).
                    onEvent(GenerationEvent.Cancelled(result(3, TerminationReason.CANCELLED)))
                    return GenerationOutcome.Cancelled(result(3, TerminationReason.CANCELLED))
                }
            }
            onEvent(GenerationEvent.Completed(result(3)))
            return GenerationOutcome.Completed(result(3))
        }
    }

    private fun viewModel(
        starter: GeneratorViewModel.SessionStarter,
        pin: (String) -> Boolean = { false },
        battery: () -> Int = { -1 },
        snapshotProvider: suspend (String, String) -> BestMetrics? = { _, _ -> null },
    ) = GeneratorViewModel(
        starter = starter,
        pinCommand = pin,
        snapshotProvider = snapshotProvider,
        batteryLevel = battery,
        sessionDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
    )

    // ------------------------------------------------------- полная сессия

    @Test
    fun `start reduces events to completed state`() = runBlocking {
        val starter = FakeStarter()
        val vm = viewModel(starter)

        assertFalse(vm.uiState.value.isRunning)
        vm.start()
        val state = vm.uiState.value
        assertFalse(state.isRunning)
        assertTrue(state.canPinTop)
        assertEquals(10, state.totalGenerations)
        assertEquals(fp, state.networkFingerprint)
        assertEquals(SessionMessage.GENERATIONS_DONE, state.sessionMessage)
        assertEquals(3, state.topStrategies.size)
        // best терминала — SearchResult.best (cli-1, fitness 0.2), он же финальный.
        assertEquals(0.2f, state.bestFitness)
        assertEquals("cli-1", state.bestCli)
        assertNull(state.error)
        // Важности события GenerationCompleted дошли до блока.
        assertEquals(0.7, state.importantParams.firstOrNull()?.importance ?: 0.0, 1e-9)
    }

    @Test
    fun `snapshot metrics loaded after terminal`() = runBlocking {
        val starter = FakeStarter(snapshot = BestMetrics(https = 0.7f, videoStart = 0.5f))
        val vm = viewModel(starter, snapshotProvider = { _, _ -> requireNotNull(starter.snapshot) })
        vm.start()
        assertEquals(0.7f, vm.uiState.value.bestHttps)
        assertEquals(0.5f, vm.uiState.value.bestVideo)
    }

    @Test
    fun `battery warning set at start when level below 20`() = runBlocking {
        val vm = viewModel(FakeStarter(), battery = { 15 })
        vm.start()
        assertTrue(vm.uiState.value.batteryWarning)
    }

    @Test
    fun `battery warning absent when level unknown or high`() = runBlocking {
        val vm = viewModel(FakeStarter(), battery = { -1 })
        vm.start()
        assertFalse(vm.uiState.value.batteryWarning)

        val vm2 = viewModel(FakeStarter(), battery = { 80 })
        vm2.start()
        assertFalse(vm2.uiState.value.batteryWarning)
    }

    @Test
    fun `double start is a no-op while session is running`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val starter = FakeStarter(gate = gate)
        val vm = viewModel(starter)
        vm.start(GenerationParams(populationSize = 10))
        vm.start(GenerationParams(populationSize = 16))
        assertEquals("второй старт проигнорирован", 1, starter.paramsLog.size)
        vm.stop()
    }

    // ---------------------------------------------------------- остановка

    @Test
    fun `stop delivers Cancelled terminal with accumulated top`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val starter = FakeStarter(gate = gate)
        val vm = viewModel(starter)
        vm.start()
        assertTrue(vm.uiState.value.isRunning)

        vm.stop() // cancel job → search возвращает partial → Cancelled-событие
        val state = vm.uiState.value
        assertFalse(state.isRunning)
        assertTrue(state.canPinTop)
        assertEquals(SessionMessage.STOPPED, state.sessionMessage)
        assertEquals("накопленный топ доставлен редукции", 3, state.topStrategies.size)
        assertEquals("cli-1", state.bestCli)
        assertNull(state.error)
    }

    @Test
    fun `restart works after stop`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val starter = FakeStarter(gate = gate)
        val vm = viewModel(starter)
        vm.start()
        vm.stop()
        assertFalse(vm.uiState.value.isRunning)

        // Состояние сессии только локальное (Шаг 6) — новый запуск — полная сессия.
        val starter2 = FakeStarter()
        val vm2 = viewModel(starter2)
        vm2.start()
        assertTrue(vm2.uiState.value.canPinTop)
        assertFalse(vm2.uiState.value.isRunning)
        assertEquals(1, starter2.paramsLog.size)
    }

    // -------------------------------------------------- таблица топ-5

    @Test
    fun `pin calls OwnList command only after terminal`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val pins = mutableListOf<String>()
        val vm = viewModel(FakeStarter(gate = gate), pin = {
            pins.add(it); true
        })
        vm.start()
        // Сессия идёт — pin недоступен.
        vm.pin("cli-1")
        assertEquals("до терминала закрепления нет", 0, pins.size)
        vm.stop()

        vm.pin("cli-2")
        assertEquals(1, pins.size)
        assertEquals("cli-2", pins.single())
        assertEquals(PinMessage.PINNED, vm.uiState.value.pinMessage)
        assertTrue(vm.uiState.value.topStrategies.first { it.cli == "cli-2" }.pinned)
    }

    @Test
    fun `pin failure reports validation message`() = runBlocking {
        val vm = viewModel(FakeStarter(), pin = { false })
        vm.start()
        vm.pin("cli-1")
        assertEquals(PinMessage.PIN_FAILED, vm.uiState.value.pinMessage)
        assertFalse(vm.uiState.value.topStrategies[0].pinned)
    }

    @Test
    fun `discard removes row from table`() = runBlocking {
        val vm = viewModel(FakeStarter())
        vm.start()
        vm.discard("cli-1")
        val state = vm.uiState.value
        assertEquals(PinMessage.DISCARDED, state.pinMessage)
        assertFalse(state.topStrategies.any { it.cli == "cli-1" })
        assertEquals((1..state.topStrategies.size).toList(), state.topStrategies.map { it.position })
    }
}

// Общие константы/хелперы (топ-уровень — доступны вложенному FakeStarter).
private const val FP_TEST = "fp-test"

private fun startedEvent(fingerprint: String) = GenerationEvent.Started(
    populationSize = 12, generations = 10, targetFitness = 0.85f,
    seedsSupplied = 22, cacheEntries = 0, networkFingerprint = fingerprint,
)

private fun result(
    topCount: Int,
    reason: TerminationReason = TerminationReason.GENERATIONS_DONE,
): SearchResult {
    val top = (1..topCount).map {
        Individual(Strategy(emptyList()), "cli-$it", 0.1f * (topCount - it))
    }
    return SearchResult(
        best = top.firstOrNull(),
        top = top,
        generations = 1,
        reason = reason,
        importance = mapOf("split" to 0.7),
        importanceLowConfidence = false,
        frozen = emptySet(),
        x2Runs = topCount,
        cacheHits = 0,
    )
}
