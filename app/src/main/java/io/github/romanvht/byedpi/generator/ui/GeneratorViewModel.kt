package io.github.romanvht.byedpi.generator.ui

import androidx.lifecycle.ViewModel
import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent
import io.github.romanvht.byedpi.generator.orchestrator.GenerationOutcome
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable

/**
 * ViewModel экрана генератора (Шаг 7, master-promt_v2 «АРХИТЕКТУРА» §8):
 * хранит [GeneratorUiState] (StateFlow), редуцирует события сессии
 * [GenerationEvent] (Шаг 6) через [GeneratorUiReducer], выполняет команды
 * экрана: запуск/остановка сессии, «Закрепить»/«Отбросить» в таблице топ-5.
 *
 * СЕССИЯ — suspend-путь [SessionStarter.start] (prod-реализация —
 * GeneratorOrchestrator.run) в СВОЕЙ корутине ViewModel:
 * - событийный мост — колбэк onEvent (несuspend): редукция выполняется
 *   синхронно в потоке событий, поток событий ИДЕНТИЧЕН Flow-варианту
 *   runFlow (контракт Шага 6);
 * - ОСТАНОВКА (§8: «кнопка запуска/остановки (cancel job)»): job.cancel()
 *   → поиск возвращает накопленный результат (CANCELLED, Шаг 5/6) →
 *   терминальное событие Cancelled ДОХОДИТ до редукции (нет suspend-точек
 *   между возвратом поиска и испусканием терминала) — таблица топ-5
 *   заполняется и при остановке кнопкой. Flow-вариант runFlow этого
 *   не даёт (при отмене коллектора терминал теряется — тест Шага 6),
 *   поэтому экран собирает StateFlow состояния, а не runFlow;
 * - сессия переживает поворот экрана (ViewModel), отменяется при
 *   закрытии экрана (onCleared → отмена scope, освобождение ≤ 2 с —
 *   нюансы п. 9/13); генерация НЕ в foreground-сервисе (§8 — UI-слой).
 *
 * ИНЪЕКЦИИ (все зависимости Android — на экране; JVM-тесты — фейки):
 * - [starter] — запуск сессии (GeneratorOrchestrator.run);
 * - [pinCommand] — «Закрепить» → OwnList.add (дедуп по тексту готов,
 *   грилинг A5); false — строка не прошла валидацию;
 * - [snapshotProvider] — метрики лучшей стратегии из кэша (Шаг 4:
 *   StrategyCache.get(cli, fingerprint) → X2Snapshot) для прогресс-баров
 *   карточки §8; загружается ПОСЛЕ терминала (NonCancellable — корутина
 *   может быть уже отменена кнопкой, но топ дошел и бары досчитаются);
 * - [batteryLevel] — заряд батареи в процентах (BatteryManager;
 *   < 0 — недоступен, предупреждение не показывается);
 * - [sessionDispatcher] — диспетчер сессионной корутины
 *   (Main.immediate в prod; JVM-тесты — Unconfined).
 */
class GeneratorViewModel(
    private val starter: SessionStarter,
    private val pinCommand: (cli: String) -> Boolean = { false },
    private val snapshotProvider: suspend (cli: String, fingerprint: String) -> BestMetrics? =
        { _, _ -> null },
    private val batteryLevel: () -> Int = { -1 },
    sessionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {

    /**
     * Точка запуска сессии (инъекция для JVM-тестов; prod — метод run
     * GeneratorOrchestrator: та же сигнатура (params, onEvent) → итог).
     */
    fun interface SessionStarter {
        suspend fun start(
            params: GenerationParams,
            onEvent: (GenerationEvent) -> Unit,
        ): GenerationOutcome
    }

    private val _uiState = MutableStateFlow(GeneratorUiReducer.initial())

    /** Состояние экрана — единственный источник рендера (§8: GeneratorUiState). */
    val uiState: StateFlow<GeneratorUiState> = _uiState.asStateFlow()

    /** Сессия генерации (запускается [start], гасится [stop] или onCleared). */
    private var sessionJob: Job? = null

    /** Scope сессии: SupervisorJob — крах сессии не отменяет другие задачи
     *  ViewModel; диспетчер — инъекция (Main.immediate на устройстве). */
    private val sessionScope = CoroutineScope(SupervisorJob() + sessionDispatcher)

    /** Идёт ли сессия (для быстрой проверки кнопкой без рендера). */
    val isRunning: Boolean get() = _uiState.value.isRunning

    /**
     * Запуск новой сессии генерации. Повторный вызов при активной сессии —
     * no-op (повторный запуск возможен только после терминала/остановки —
     * состояние сессии только локальное, Шаг 6). Перед стартом состояние
     * пересобирается (сброс прошлой сессии) и проверяется батарея (§8:
     * дисклеймер при заряде < 20 %).
     */
    fun start(params: GenerationParams = GenerationParams()) {
        if (sessionJob?.isActive == true) return
        _uiState.update { GeneratorUiReducer.markBattery(GeneratorUiReducer.initial(), batteryLevel()) }
        sessionJob = sessionScope.launch {
            var outcome: GenerationOutcome? = null
            try {
                outcome = starter.start(params) { event ->
                    _uiState.update { GeneratorUiReducer.reduce(it, event) }
                }
            } catch (e: CancellationException) {
                throw e // структурная отмена — нормальный сценарий остановки
            } finally {
                // Идемпотентная страховка (терминал мог не дойти — отмена
                // до Started); suspend-часть — только под NonCancellable.
                _uiState.update { GeneratorUiReducer.sessionEnded(it) }
                loadBestMetrics(outcome)
            }
        }
    }

    /**
     * Остановка сессии (кнопка «Остановить» — §8): отмена job'а → сессия
     * гасится кооперативно ≤ 2 с (нюансы п. 9/13); накопленный топ приходит
     * терминальным событием Cancelled (см. документацию класса).
     */
    fun stop() {
        sessionJob?.cancel()
    }

    /**
     * «Закрепить» (§8 → грилинг A5): OwnList.add — дедуп по тексту готов;
     * дубликат — тихий no-op с сообщением «Закреплено». Только после
     * терминала ([GeneratorUiState.canPinTop]) — во время сессии таблица
     * ещё пересобирается.
     */
    fun pin(cli: String) {
        if (!_uiState.value.canPinTop) return
        val added = pinCommand(cli)
        _uiState.update { GeneratorUiReducer.pinResult(it, cli, added) }
    }

    /** «Отбросить» (§8): удаление строки из локальной таблицы топ-5. */
    fun discard(cli: String) {
        if (!_uiState.value.canPinTop) return
        _uiState.update { GeneratorUiReducer.discard(it, cli) }
    }

    /** Сообщение действия показано — сброс (чтобы не висело до конца сессии). */
    fun clearPinMessage() {
        _uiState.update { GeneratorUiReducer.clearPinMessage(it) }
    }

    /**
     * Прогресс-бары карточки (§8: https/video) — после терминала метрики
     * лучшей стратегии читаются из кэша (Шаг 4). NonCancellable: корутина
     * сессии может быть отменена кнопкой (топ-5 уже доставлен редукции
     * терминальным событием) — чтение кэша короткое (локальный JSON),
     * задержка отмены несопоставима с гарантией ≤ 2 с.
     */
    private suspend fun loadBestMetrics(outcome: GenerationOutcome?) {
        val state = _uiState.value
        val cli = outcome.let { o ->
            when (o) {
                is GenerationOutcome.Completed -> o.result.best?.cli
                is GenerationOutcome.Cancelled -> o.result.best?.cli
                else -> null
            }
        } ?: state.bestCli ?: return
        val fingerprint = state.networkFingerprint
        if (fingerprint.isEmpty()) return
        val metrics = withContext(NonCancellable) { snapshotProvider(cli, fingerprint) }
        if (metrics != null) {
            _uiState.update { GeneratorUiReducer.setBestMetrics(it, metrics) }
        }
    }

    /** Закрытие экрана: сессия отменяется (генерация — UI-слой, не сервис;
     *  ресурсы освобождаются ≤ 2 с, нюансы п. 9/13). */
    override fun onCleared() {
        sessionScope.cancel()
        super.onCleared()
    }
}
