package io.github.romanvht.byedpi.generator.ui

import androidx.lifecycle.ViewModel
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.service.GeneratorStateStore
import io.github.romanvht.byedpi.generator.service.GeneratorSessionState
import kotlinx.coroutines.flow.StateFlow

/**
 * ViewModel экрана генератора (Шаг 7 + K5a, этап 7): ТОЛЬКО читатель
 * состояния сервиса и маршрутизатор команд — сессия генерации выполняется
 * foreground-сервисом ([io.github.romanvht.byedpi.services.GeneratorService]).
 *
 * ИЗМЕНЕНИЕ ЭТАПА 7 (осознанное изменение контракта — идея.md K5a):
 * прежде сессия жила в собственном `viewModelScope` ViewModel — уход с
 * экрана/сворачивание/Doze убивали многочасовую генерацию. Теперь:
 * - состояние — [GeneratorSessionState] (синглтон [GeneratorStateStore]):
 *   переживает пересоздание Activity/ViewModel, подписка — StateFlow;
 * - [start]/[stop] — команды маршрутизатора (prod — интенты сервиса
 *   ACTION_START/ACTION_STOP), НЕ запуск корутины; `onCleared()` сессию
 *   НЕ отменяет (отменять нечего — сессии в ViewModel нет);
 * - события редуцирует сервис (единственный писатель состояния);
 * - «Закрепить»/«Отбросить» — локальные действия над таблицей топ-5
 *   через хранилище состояния.
 *
 * ИНЪЕКЦИИ (JVM-тесты — фейки):
 * - [store] — хранилище состояния (prod — [GeneratorSessionState]);
 * - [startCommand] — старт сессии (prod — GeneratorService.start);
 * - [stopCommand] — остановка сессии (prod — GeneratorService.stop);
 * - [pinCommand] — «Закрепить» → OwnList.add; false — валидация не прошла;
 * - [batteryLevel] — заряд батареи в процентах (< 0 — недоступен).
 */
class GeneratorViewModel(
    /** Хранилище состояния (prod — синглтон [GeneratorSessionState]). */
    private val store: GeneratorStateStore = GeneratorSessionState,
    /** Команда старта сессии (prod — GeneratorService.start; K5a;
     *  второй аргумент — «возобновить с чекпоинта», K5b). */
    private val startCommand: (params: GenerationParams, resume: Boolean) -> Unit = { _, _ -> },
    /** Команда остановки сессии (prod — GeneratorService.stop). */
    private val stopCommand: () -> Unit = {},
    /** «Закрепить» → OwnList.add (дедуп по тексту готов, грилинг A5). */
    private val pinCommand: (cli: String) -> Boolean = { false },
    /** Заряд батареи в процентах (BatteryManager; < 0 — недоступен). */
    private val batteryLevel: () -> Int = { -1 },
) : ViewModel() {

    /** Состояние экрана — единственный источник рендера (§8). */
    val uiState: StateFlow<GeneratorUiState> get() = store.state

    /** Идёт ли сессия (сервис/хранилище — источник истины). */
    val isRunning: Boolean get() = uiState.value.isRunning

    /**
     * Запуск новой сессии: повторный вызов при активной сессии — no-op
     * (защита и в ViewModel, и в сервисе — K1a/этап 7). Перед стартом
     * проверяется батарея (§8: дисклеймер при заряде < 20 %); сброс
     * прошлого результата выполняется событием Started (редуктор).
     */
    fun start(params: GenerationParams = GenerationParams(), resume: Boolean = false) {
        if (isRunning) return
        store.apply { GeneratorUiReducer.markBattery(it, batteryLevel()) }
        startCommand(params, resume)
    }

    /** Остановка сессии (кнопка «Остановить»): команда сервису; накопленный
     *  топ придёт терминальным событием Cancelled (контракт Шага 6). */
    fun stop() {
        stopCommand()
    }

    /**
     * «Закрепить» (§8 → грилинг A5): OwnList.add — дедуп по тексту готов;
     * дубликат — тихий no-op с сообщением «Закреплено». Только после
     * терминала ([GeneratorUiState.canPinTop]).
     */
    fun pin(cli: String) {
        if (!uiState.value.canPinTop) return
        val added = pinCommand(cli)
        store.apply { GeneratorUiReducer.pinResult(it, cli, added) }
    }

    /** «Отбросить» (§8): удаление строки из локальной таблицы топ-5. */
    fun discard(cli: String) {
        if (!uiState.value.canPinTop) return
        store.apply { GeneratorUiReducer.discard(it, cli) }
    }

    /** Сообщение действия показано — сброс (чтобы не висело до конца сессии). */
    fun clearPinMessage() {
        store.apply { GeneratorUiReducer.clearPinMessage(it) }
    }

    /**
     * Закрытие экрана: сессия НЕ отменяется (K5a — она в сервисе);
     * ViewModel не держит корутин сессии — освобождать нечего.
     */
    override fun onCleared() {
        super.onCleared()
    }
}
