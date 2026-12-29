package io.github.romanvht.byedpi.generator.ui

import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.orchestrator.GenerationEvent

/**
 * Чистая редукция событий сессии Шага 6 в состояние экрана (Шаг 7, §8).
 * Без Android и без корутин — тестируется на JVM (GeneratorUiReducerTest).
 *
 * Семантика обновления карточки «Лучшая стратегия»:
 * - [GenerationEvent.GenerationCompleted] двигает ТОЛЬКО прогресс поколений
 *   и блок «Важные параметры» (важности финальных оценок);
 * - [GenerationEvent.StrategyFound] — строгое улучшение best СЕССИИ
 *   (контракт Шага 6) — обновляет карточку (fitness/cli/из кэша);
 * - терминальные события несут [SearchResult] — наполняют таблицу «Топ-5»
 *   ([SearchResult.top], первые 5) и финализируют карточку значением
 *   [SearchResult.best].
 *
 * Отдельные операции (не события): [sessionEnded] — страховка ViewModel
 * (корутина сессии прервана без терминала); [markBattery] — дисклеймер
 * батареи §8; [setBestMetrics] — прогресс-бары карточки из кэша;
 * [pinResult]/[discard] — действия над таблицей топ-5.
 */
object GeneratorUiReducer {

    /** Начальное состояние (до первой сессии). */
    fun initial(): GeneratorUiState = GeneratorUiState()

    /** Основная редукция: событие сессии → новое состояние. */
    fun reduce(state: GeneratorUiState, event: GenerationEvent): GeneratorUiState = when (event) {
        is GenerationEvent.Started -> state.copy(
            isRunning = true,
            currentGeneration = 0,
            totalGenerations = event.generations,
            evaluatedCandidates = 0,
            totalCandidates = event.populationSize * (event.generations + 1),
            cacheHits = 0,
            x2Errors = 0,
            elapsedMs = 0L,
            bestFitness = -1f,
            bestCli = null,
            bestFromCache = false,
            bestHttps = null,
            bestVideo = null,
            topStrategies = emptyList(),
            importantParams = emptyList(),
            importanceLowConfidence = false,
            error = null,
            canPinTop = false,
            sessionMessage = SessionMessage.RUNNING,
            pinMessage = null,
            networkFingerprint = event.networkFingerprint,
        )

        is GenerationEvent.Progress -> state.copy(
            // P5 (этап 12): счётчики живого прогресса; best/топ НЕ сбрасываются.
            evaluatedCandidates = event.evaluatedTotal,
            cacheHits = event.cacheHits,
            x2Errors = event.errorCount,
            elapsedMs = event.elapsedMs,
        )

        is GenerationEvent.GenerationCompleted -> state.copy(
            currentGeneration = event.generation + 1,
            importantParams = topImportance(event.importance),
            importanceLowConfidence = event.importanceLowConfidence,
        )

        is GenerationEvent.StrategyFound ->
            if (event.fitness > state.bestFitness) state.copy(
                bestFitness = event.fitness,
                bestCli = event.cli,
                bestFromCache = event.fromCache,
            ) else state

        is GenerationEvent.Completed -> terminal(state, event.result) {
            when (event.result.reason) {
                TerminationReason.TARGET_REACHED -> SessionMessage.TARGET_REACHED
                else -> SessionMessage.GENERATIONS_DONE
            }
        }

        is GenerationEvent.Cancelled -> terminal(state, event.result) { SessionMessage.STOPPED }

        is GenerationEvent.Error -> {
            // P5.3 (этапы 6/12): ошибка сессии — isRunning=false, статус
            // ERROR (не «Генерация идёт» и не «Остановлено»); при частичном
            // итоге (скан-бюджет — Error с partialResult, этап 4) таблица
            // топ-5/карточка заполняются накопленным результатом, «Закрепить»
            // доступно по непустому топу.
            val partial = event.partialResult
            val best = partial?.best
            state.copy(
                isRunning = false,
                canPinTop = partial?.top?.isNotEmpty() == true,
                error = event.message,
                sessionMessage = SessionMessage.ERROR,
                currentGeneration = partial?.generations ?: state.currentGeneration,
                bestFitness = best?.fitness ?: state.bestFitness,
                bestCli = best?.cli ?: state.bestCli,
                bestFromCache = best?.fromCache ?: state.bestFromCache,
                topStrategies = partial?.top?.take(TOP_TABLE_SIZE)
                    ?.mapIndexed { i, individual ->
                        UiStrategyRow(position = i + 1, cli = individual.cli, fitness = individual.fitness)
                    }
                    ?: state.topStrategies,
                importantParams = partial?.importance
                    ?.let { topImportance(it) }
                    ?.ifEmpty { state.importantParams }
                    ?: state.importantParams,
            )
        }
    }

    /**
     * Терминальные события (Completed/Cancelled) — общий ход: сессия не идёт,
     * таблица топ-5 из [SearchResult.top] (первые 5), важности — финальные,
     * карточка — по [SearchResult.best]. Пустые финальные важности НЕ
     * затирают предыдущие (оценка могла не выполняться при n < 2).
     */
    private inline fun terminal(
        state: GeneratorUiState,
        result: SearchResult,
        message: () -> SessionMessage,
    ): GeneratorUiState {
        val best = result.best
        return state.copy(
            isRunning = false,
            canPinTop = true,
            currentGeneration = result.generations,
            bestFitness = best?.fitness ?: state.bestFitness,
            bestCli = best?.cli ?: state.bestCli,
            bestFromCache = best?.fromCache ?: state.bestFromCache,
            topStrategies = result.top.take(TOP_TABLE_SIZE)
                .mapIndexed { i, individual ->
                    UiStrategyRow(position = i + 1, cli = individual.cli, fitness = individual.fitness)
                },
            importantParams = topImportance(result.importance)
                .ifEmpty { state.importantParams },
            importanceLowConfidence = result.importanceLowConfidence,
            sessionMessage = message(),
        )
    }

    /** Важности — сортировка по убыванию, топ-5 (§6: «UI — топ-5»). */
    private fun topImportance(
        importance: Map<String, Double>,
    ): List<UiParamImportance> = importance.entries
        .map { UiParamImportance(it.key, it.value) }
        .sortedByDescending { it.importance }
        .take(TOP_IMPORTANCE_SIZE)

    /**
     * Страховка ViewModel: корутина сессии прервана (закрытие экрана,
     * отмена job'а до Started) — терминальное событие не придёт. Если
     * терминал уже установлен — ничего не меняет (идемпотентно).
     */
    fun sessionEnded(state: GeneratorUiState): GeneratorUiState =
        if (state.isRunning) state.copy(
            isRunning = false,
            sessionMessage = SessionMessage.INTERRUPTED,
        ) else state

    /** Дисклеймер батареи §8: заряд [0..19] % — предупреждение; недоступен
     *  (< 0) или ≥ 20 % — нет. */
    fun markBattery(state: GeneratorUiState, level: Int): GeneratorUiState =
        state.copy(batteryWarning = level in 0 until BATTERY_WARN_PERCENT)

    /** Прогресс-бары карточки — метрики лучшей стратегии из кэша (Шаг 4).
     *  Загружаются ViewModel ПОСЛЕ терминала; null — бары скрыты. */
    fun setBestMetrics(state: GeneratorUiState, metrics: BestMetrics?): GeneratorUiState =
        state.copy(bestHttps = metrics?.https, bestVideo = metrics?.videoStart)

    /** «Закрепить»: пометка строки и сообщение ( OwnList.add — дедуп готов). */
    fun pinResult(state: GeneratorUiState, cli: String, added: Boolean): GeneratorUiState {
        if (!added) return state.copy(pinMessage = PinMessage.PIN_FAILED)
        return state.copy(
            topStrategies = state.topStrategies.map {
                if (it.cli == cli) it.copy(pinned = true) else it
            },
            pinMessage = PinMessage.PINNED,
        )
    }

    /** «Отбросить»: удаление строки из локальной таблицы, перенумерация. */
    fun discard(state: GeneratorUiState, cli: String): GeneratorUiState {
        val rest = state.topStrategies.filter { it.cli != cli }
        if (rest.size == state.topStrategies.size) return state // нет такой строки
        return state.copy(
            topStrategies = rest.mapIndexed { i, row -> row.copy(position = i + 1) },
            pinMessage = PinMessage.DISCARDED,
        )
    }

    /** Сброс сообщения действия (показано — скрыть при следующем рендере). */
    fun clearPinMessage(state: GeneratorUiState): GeneratorUiState =
        state.copy(pinMessage = null)

    /** Таблица топ-5 (master-promt §8: «таблица "Топ-5"»). */
    private const val TOP_TABLE_SIZE = 5

    /** Блок важных параметров — топ-5 (master-promt §6: «UI — топ-5»). */
    private const val TOP_IMPORTANCE_SIZE = 5

    /** Порог дисклеймера батареи (master-promt §8: «при заряде < 20 %»). */
    private const val BATTERY_WARN_PERCENT = 20
}
