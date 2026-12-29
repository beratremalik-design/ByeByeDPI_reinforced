package io.github.romanvht.byedpi.generator.service

import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.ui.BestMetrics
import io.github.romanvht.byedpi.generator.ui.GeneratorUiReducer
import io.github.romanvht.byedpi.generator.ui.GeneratorUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Хранилище состояния сессии генератора ВНЕ ViewModel (K5a, этап 7):
 * синглтон-процессное состояние переживает пересоздание Activity/ViewModel
 * и доступно экрану, пока сессия идёт в foreground-сервисе
 * ([io.github.romanvht.byedpi.services.GeneratorService]).
 *
 * ЕДИНСТВЕННЫЙ писатель состояния — сервис (корутина сессии применяет
 * события через [applyEvent]); ViewModel/Activity — только читатели и
 * инициаторы действий ([pinResult]/[discard]/[clearPinMessage]).
 *
 * JVM-тестируемость: интерфейс [Store] внедряется в ViewModel (тесты —
 * фейк над MutableStateFlow), сам синглтон — чистая редукция без Android.
 */
interface GeneratorStateStore {

    /** Текущее состояние экрана (StateFlow — рендер подписан на него). */
    val state: StateFlow<GeneratorUiState>

    /** Применить редукцию к состоянию (потокобезопасно). */
    fun apply(reduce: (GeneratorUiState) -> GeneratorUiState)
}

object GeneratorSessionState : GeneratorStateStore {

    private val _state = MutableStateFlow(GeneratorUiReducer.initial())

    /** Состояние экрана — единственный источник рендера (§8). */
    override val state: StateFlow<GeneratorUiState> = _state.asStateFlow()

    /** Применить редукцию к состоянию (ViewModel-действия; потокобезопасно). */
    override fun apply(reduce: (GeneratorUiState) -> GeneratorUiState) {
        _state.update(reduce)
    }

    val isRunning: Boolean get() = _state.value.isRunning

    /** Событие сессии → состояние (сервис — единственный писатель событий). */
    fun applyEvent(event: GenerationEvent) {
        _state.update { GeneratorUiReducer.reduce(it, event) }
    }

    /** Страховка: корутина сессии прервана без терминала (идемпотентно). */
    fun sessionEnded() {
        _state.update { GeneratorUiReducer.sessionEnded(it) }
    }

    /** Дисклеймер батареи §8 (при старте). */
    fun markBattery(level: Int) {
        _state.update { GeneratorUiReducer.markBattery(it, level) }
    }

    /** Прогресс-бары карточки — метрики лучшей стратегии из кэша (после терминала). */
    fun setBestMetrics(metrics: BestMetrics?) {
        _state.update { GeneratorUiReducer.setBestMetrics(it, metrics) }
    }

    /** «Закрепить» → OwnList.add (дедуп готов, грилинг A5). */
    fun pinResult(cli: String, added: Boolean) {
        _state.update { GeneratorUiReducer.pinResult(it, cli, added) }
    }

    /** «Отбросить» — удаление строки из локальной таблицы топ-5. */
    fun discard(cli: String) {
        _state.update { GeneratorUiReducer.discard(it, cli) }
    }

    /** Сброс сообщения действия (показано — скрыть). */
    fun clearPinMessage() {
        _state.update { GeneratorUiReducer.clearPinMessage(it) }
    }

    /** Полный сброс (тесты; боевая сброска — событие Started). */
    fun reset() {
        _state.value = GeneratorUiReducer.initial()
    }
}
