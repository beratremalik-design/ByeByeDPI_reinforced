package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.service.GeneratorStateStore
import io.github.romanvht.byedpi.generator.service.GeneratorSessionState
import io.github.romanvht.byedpi.generator.ui.GeneratorUiReducer
import io.github.romanvht.byedpi.generator.ui.GeneratorUiState
import io.github.romanvht.byedpi.generator.ui.GeneratorViewModel
import io.github.romanvht.byedpi.generator.ui.PinMessage
import io.github.romanvht.byedpi.generator.ui.SessionMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ViewModel экрана генератора на JVM (K5a, этап 7 — осознанное изменение
 * контракта, см. KDoc ViewModel):
 * - сессия ВНЕ ViewModel — в foreground-сервисе; ViewModel — читатель
 *   состояния ([GeneratorStateStore]) и маршрутизатор команд
 *   ([startCommand]/[stopCommand]);
 * - [start]/[stop] не запускают корутины — только команды (проверяются
 *   счётчиком вызовов);
 * - «Закрепить»/«Отбросить» — локальные действия через хранилище;
 * - батарея — дисклеймер при < 20 %.
 *
 * Фейк-хранилище — [FakeStore] над MutableStateFlow (prod — синглтон
 * [GeneratorSessionState]).
 */
class GeneratorViewModelTest {

    /** Фейк-хранилище состояния (та же редукция, что в prod). */
    private class FakeStore : GeneratorStateStore {
        private val _state = MutableStateFlow(GeneratorUiReducer.initial())
        override val state: StateFlow<GeneratorUiState> = _state
        override fun apply(reduce: (GeneratorUiState) -> GeneratorUiState) {
            _state.value = reduce(_state.value)
        }
    }

    /** Фейк-сторе с предзапущенной сессией (isRunning=true). */
    private fun runningStore(): FakeStore = FakeStore().also {
        it.apply { s ->
            GeneratorUiReducer.reduce(
                s,
                GenerationEvent.Started(12, 10, 0.85f, 22, 0, "fp"),
            )
        }
    }

    private class Commands {
        var starts = 0
        var stops = 0
        val params = mutableListOf<GenerationParams>()
        val resumes = mutableListOf<Boolean>()
        fun start(p: GenerationParams, resume: Boolean = false) {
            starts++
            params.add(p)
            resumes.add(resume)
        }
        fun stop() { stops++ }
    }

    private fun viewModel(
        store: GeneratorStateStore = FakeStore(),
        pin: (String) -> Boolean = { false },
        battery: () -> Int = { -1 },
        commands: Commands = Commands(),
    ): Pair<GeneratorViewModel, Commands> {
        val vm = GeneratorViewModel(
            store = store,
            startCommand = { p, resume -> commands.start(p, resume) },
            stopCommand = { commands.stop() },
            pinCommand = pin,
            batteryLevel = battery,
        )
        return vm to commands
    }

    // ------------------------------------------------------- команды

    @Test
    fun `start forwards command with params`() {
        val (vm, commands) = viewModel()
        vm.start(GenerationParams(populationSize = 10, generations = 7))
        assertEquals(1, commands.starts)
        assertEquals(10, commands.params.single().populationSize)
        assertEquals(7, commands.params.single().generations)
    }

    @Test
    fun `start default params`() {
        val (vm, commands) = viewModel()
        vm.start()
        assertEquals(GenerationParams(), commands.params.single())
    }

    @Test
    fun `double start is a no-op while session is running`() {
        val store = runningStore()
        val (vm, commands) = viewModel(store = store)
        assertTrue(vm.isRunning)
        vm.start()
        assertEquals("второй старт при активной сессии — no-op", 0, commands.starts)
    }

    @Test
    fun `stop forwards command`() {
        val (vm, commands) = viewModel(store = runningStore())
        vm.stop()
        assertEquals(1, commands.stops)
    }

    @Test
    fun `uiState exposes store state`() {
        val store = FakeStore()
        val (vm, _) = viewModel(store = store)
        assertFalse(vm.uiState.value.isRunning)
        store.apply { GeneratorUiReducer.reduce(it, GenerationEvent.Started(12, 10, 0.85f, 22, 0, "fp")) }
        assertTrue("состояние приходит из хранилища (сервис)", vm.uiState.value.isRunning)
        assertTrue(vm.isRunning)
    }

    // -------------------------------------------------------- батарея

    @Test
    fun `battery warning set at start when level below 20`() {
        val store = FakeStore()
        val (vm, _) = viewModel(store = store, battery = { 15 })
        vm.start()
        assertTrue(store.state.value.batteryWarning)
    }

    @Test
    fun `battery warning absent when level unknown or high`() {
        val store1 = FakeStore()
        viewModel(store1, battery = { -1 }).first.start()
        assertFalse(store1.state.value.batteryWarning)

        val store2 = FakeStore()
        viewModel(store2, battery = { 80 }).first.start()
        assertFalse(store2.state.value.batteryWarning)
    }

    // -------------------------------------------------- таблица топ-5

    @Test
    fun `pin calls OwnList command only after terminal`() {
        val pins = mutableListOf<String>()
        val store = runningStore() // сессия идёт — pin недоступен
        val (vm, _) = viewModel(store = store, pin = { pins.add(it); true })
        vm.pin("cli-1")
        assertEquals("до терминала закрепления нет", 0, pins.size)

        // Терминал (сервис прислал Cancelled с накопленным топом).
        store.apply {
            GeneratorUiReducer.reduce(it, GenerationEvent.Cancelled(terminalResult()))
        }
        vm.pin("cli-2")
        assertEquals(1, pins.size)
        assertEquals("cli-2", pins.single())
        assertEquals(PinMessage.PINNED, vm.uiState.value.pinMessage)
        assertTrue(vm.uiState.value.topStrategies.first { it.cli == "cli-2" }.pinned)
    }

    @Test
    fun `pin failure reports validation message`() {
        val store = FakeStore().also {
            it.apply { s -> GeneratorUiReducer.reduce(s, GenerationEvent.Cancelled(terminalResult())) }
        }
        val (vm, _) = viewModel(store = store, pin = { false })
        vm.pin("cli-1")
        assertEquals(PinMessage.PIN_FAILED, vm.uiState.value.pinMessage)
        assertFalse(vm.uiState.value.topStrategies[0].pinned)
    }

    @Test
    fun `discard removes row from table`() {
        val store = FakeStore().also {
            it.apply { s -> GeneratorUiReducer.reduce(s, GenerationEvent.Cancelled(terminalResult())) }
        }
        val (vm, _) = viewModel(store = store)
        vm.discard("cli-1")
        val state = vm.uiState.value
        assertEquals(PinMessage.DISCARDED, state.pinMessage)
        assertFalse(state.topStrategies.any { it.cli == "cli-1" })
        assertEquals((1..state.topStrategies.size).toList(), state.topStrategies.map { it.position })
    }

    // --------------------------------- GeneratorSessionState (синглтон)

    @Test
    fun `singleton store applies events and sessionEnded`() {
        GeneratorSessionState.reset()
        assertFalse(GeneratorSessionState.isRunning)
        GeneratorSessionState.applyEvent(GenerationEvent.Started(12, 10, 0.85f, 22, 0, "fp"))
        assertTrue(GeneratorSessionState.isRunning)
        assertEquals(SessionMessage.RUNNING, GeneratorSessionState.state.value.sessionMessage)
        // Страховка sessionEnded — isRunning=false, INTERRUPTED.
        GeneratorSessionState.sessionEnded()
        assertFalse(GeneratorSessionState.isRunning)
        assertEquals(SessionMessage.INTERRUPTED, GeneratorSessionState.state.value.sessionMessage)
        GeneratorSessionState.reset()
    }
}

/** Терминальный результат с топом из 3 стратегий (cli-1..cli-3). */
private fun terminalResult(): io.github.romanvht.byedpi.generator.search.SearchResult {
    val top = (1..3).map {
        io.github.romanvht.byedpi.generator.search.Individual(
            io.github.romanvht.byedpi.generator.space.Strategy(emptyList()),
            "cli-$it",
            0.3f / it,
        )
    }
    return io.github.romanvht.byedpi.generator.search.SearchResult(
        best = top.firstOrNull(),
        top = top,
        generations = 1,
        reason = io.github.romanvht.byedpi.generator.search.TerminationReason.CANCELLED,
        importance = emptyMap(),
        importanceLowConfidence = false,
        frozen = emptySet(),
        x2Runs = 3,
        cacheHits = 0,
    )
}
