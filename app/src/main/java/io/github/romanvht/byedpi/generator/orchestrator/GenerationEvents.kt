package io.github.romanvht.byedpi.generator.orchestrator

import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.search.SearchResult

/**
 * Параметры сессии генерации, управляемые вызывающим кодом (UI Шага 7).
 * Значения по умолчанию — эталонные границы master-promt_v2 §5; их
 * проверка выполняется [SearchConfig.require]'ами при сборке конфигурации
 * внутри сессии: нарушение границ НЕ бросает исключение наружу, а
 * завершает сессию событием [GenerationEvent.Error] и итогом
 * [GenerationOutcome.Error] (политика ошибок §9 — UI получает понятное
 * сообщение, а не стек-трейс).
 *
 * Веса fitness и конфигурация кэша здесь НЕ задаются: они читаются
 * из префов byedpi_gen_* (FitnessCalculator.PREF_*, StrategyCache.PREF_CACHE_*)
 * Android-слоем GeneratorOrchestrator — единственный источник этих
 * настроек, как решено в S3/S4.
 */
data class GenerationParams(
    /** Размер популяции (12, границы 8..16). */
    val populationSize: Int = SearchConfig.DEFAULT_POPULATION,
    /** Число поколений (10, границы 5..15). */
    val generations: Int = SearchConfig.DEFAULT_GENERATIONS,
    /** Доля слотов поколения под мутантов (0.2, границы 0.1..0.3). */
    val mutationRate: Double = SearchConfig.DEFAULT_MUTATION,
    /** Доля слотов поколения под потомков кроссовера (0.3, границы 0.1..0.5). */
    val crossoverRate: Double = SearchConfig.DEFAULT_CROSSOVER,
    /** Элита — переносится в следующее поколение без изменений (2, 1..4). */
    val elitism: Int = SearchConfig.DEFAULT_ELITISM,
    /** Целевой fitness: поиск останавливается при best ≥ target (0.85). */
    val targetFitness: Float = SearchConfig.DEFAULT_TARGET,
    /**
     * Максимум ПАРАЛЛЕЛЬНЫХ X2-прогонов (1; границы 1..4 зарезервированы).
     * ЭТАП 2 (K1a): дефолт и фактический рабочий режим — 1. Android-слой
     * [GeneratorOrchestrator] дополнительно ЗАЖИМАЕТ значение в 1 (с записью
     * в лог) и сериализует прогоны общим на процесс мьютексом
     * (FacadeX2Runner.X2_GATE): нативная сессия `:native`-процесса
     * обслуживает ОДНОГО клиента, параллельные прогоны к одному
     * NativeSession не поддерживаются. Значения > 1 допустимы в чистом
     * ядре (JVM-тесты с моком-раннером); на устройстве они не влияют —
     * фасад выполняет вызовы последовательно. Реальный параллелизм
     * вернётся после пула независимых движков (см. KDoc [SearchConfig
     * .DEFAULT_CONCURRENCY]).
     */
    val concurrency: Int = SearchConfig.DEFAULT_CONCURRENCY,
) {

    companion object {

        // Ключи префов настроек генератора (P5, этап 14): default-
        // SharedPreferences, значения — строки (паттерн проекта); битое/
        // отсутствующее значение → дефолт, вне границ — зажим в границы
        // SearchConfig (§5).
        const val PREF_POPULATION = "byedpi_gen_population"
        const val PREF_GENERATIONS = "byedpi_gen_generations"
        const val PREF_MUTATION = "byedpi_gen_mutation"
        const val PREF_CROSSOVER = "byedpi_gen_crossover"
        const val PREF_ELITISM = "byedpi_gen_elitism"
        const val PREF_TARGET = "byedpi_gen_target"

        /**
         * Чистая сборка параметров из (ключ → значение-строка): границы
         * §5 проверяются зажимом, битые значения → дефолт. Android-обёртка
         * — [io.github.romanvht.byedpi.generator.orchestrator
         * .GeneratorOrchestrator] (prefs.getString); JVM-тесты передают
         * лямбду напрямую.
         */
        fun fromPrefs(get: (String) -> String?): GenerationParams = GenerationParams(
            populationSize = get(PREF_POPULATION)?.toIntOrNull()
                ?.coerceIn(SearchConfig.POP_MIN, SearchConfig.POP_MAX)
                ?: SearchConfig.DEFAULT_POPULATION,
            generations = get(PREF_GENERATIONS)?.toIntOrNull()
                ?.coerceIn(SearchConfig.GEN_MIN, SearchConfig.GEN_MAX)
                ?: SearchConfig.DEFAULT_GENERATIONS,
            mutationRate = get(PREF_MUTATION)?.toDoubleOrNull()
                ?.coerceIn(SearchConfig.MUT_MIN, SearchConfig.MUT_MAX)
                ?: SearchConfig.DEFAULT_MUTATION,
            crossoverRate = get(PREF_CROSSOVER)?.toDoubleOrNull()
                ?.coerceIn(SearchConfig.CRX_MIN, SearchConfig.CRX_MAX)
                ?: SearchConfig.DEFAULT_CROSSOVER,
            elitism = get(PREF_ELITISM)?.toIntOrNull()
                ?.coerceIn(SearchConfig.ELITE_MIN, SearchConfig.ELITE_MAX)
                ?: SearchConfig.DEFAULT_ELITISM,
            targetFitness = get(PREF_TARGET)?.toFloatOrNull()
                ?.coerceIn(0f, 1f)
                ?: SearchConfig.DEFAULT_TARGET,
        )
    }
}

/**
 * События генерации (Flow-контракт, master-promt_v2 «АРХИТЕКТУРА» §7):
 * `runFlow(...) → Flow<GenerationEvent>` — COLD flow; каждый сбор =
 * новая сессия генерации. Порядок событий одной сессии:
 *
 * ```
 * Started → (GenerationCompleted → StrategyFound?)+ →
 *   Completed | Cancelled | Error
 * ```
 *
 * Отмена — через отмену собирающей корутины (job.cancel()); после отмены
 * событие [Cancelled] доставляется ТОЛЬКО если сбор ещё активен (emit в
 * отмененный коллектор бросает CancellationException — нормальное
 * завершение UI-джоба, без «ошибки» в UI; нюансы п. 13). Полный итог
 * отменённой сессии доступен через [GeneratorOrchestrator.run] —
 * [GenerationOutcome.Cancelled] с накопленным топом (master-promt §5).
 */
sealed class GenerationEvent {

    /**
     * Сессия началась: конфигурация собрана, префы прочитаны, сиды
     * подготовлены (событие испускается ДО первого X2-прогона).
     *
     * @param seedsSupplied число сидов, поданных в поиск (пак S + OwnList +
     *        история кэша, до дедупа/валидации внутри посева — итоговое
     *        население может быть меньше);
     * @param cacheEntries записей в кэше на момент старта (до
     *        invalidateStale);
     * @param networkFingerprint отпечаток сети сессии (Шаг 4; политика
     *        кэша; только sha256-хэш — компоненты не входят).
     */
    data class Started(
        val populationSize: Int,
        val generations: Int,
        val targetFitness: Float,
        val seedsSupplied: Int,
        val cacheEntries: Int,
        val networkFingerprint: String,
    ) : GenerationEvent()

    /**
     * Прогресс ВНУТРИ поколения (P4/P5, этап 12): после оценки КАЖДОГО
     * кандидата (успех, кэш-попадание или ошибка). Порядок контракта:
     * `Started → (Progress* → GenerationCompleted → StrategyFound?)* →
     * терминал`. UI обновляет счётчики, НЕ сбрасывая карточку best/топ.
     */
    data class Progress(
        val generation: Int,
        val evaluatedInGeneration: Int,
        val totalInGeneration: Int,
        val evaluatedTotal: Int,
        val cacheHits: Int,
        val x2Runs: Int,
        val errorCount: Int,
        val bestFitness: Float,
        /** Прошло с начала сессии, мс. */
        val elapsedMs: Long,
    ) : GenerationEvent()

    /**
     * Поколение оценено (включая поколение 0 — посевная популяция;
     * мост от GenerationListener Шага 5). Прогресс UI по поколениям.
     *
     * @param generation номер завершённого поколения (0 — посевное);
     * @param bestFitness лучший fitness поколения;
     * @param bestCli каноническая CLI-строка лучшей стратегии;
     * @param importance важности параметров на этот момент (может быть
     *        пусто при n < 2);
     * @param importanceLowConfidence оценка недоверительна (n <
     *        2·population) — блок «важные параметры» UI помечать как
     *        предварительный.
     */
    data class GenerationCompleted(
        val generation: Int,
        val bestFitness: Float,
        val bestCli: String,
        val importance: Map<String, Double>,
        val importanceLowConfidence: Boolean,
    ) : GenerationEvent()

    /**
     * Найдена новая лучшая стратегия сессии (fitness строго больше
     * предыдущего лучшего; включая первое поколение 0). Обновление
     * карточки «Лучшая стратегия» (§8).
     */
    data class StrategyFound(
        val generation: Int,
        val fitness: Float,
        val cli: String,
        /** true — fitness взят из кэша, X2-прогон не выполнялся. */
        val fromCache: Boolean,
    ) : GenerationEvent()

    /** Сессия завершена (TARGET_REACHED или GENERATIONS_DONE). */
    data class Completed(val result: SearchResult) : GenerationEvent()

    /**
     * Сессия отменена пользователем: накопленный (partial) результат —
     * топ на момент отмены не пуст, если успела оцениться хотя бы одна
     * стратегия (нюансы п. 13, master-promt §5).
     */
    data class Cancelled(val result: SearchResult) : GenerationEvent()

    /**
     * Фатальная ошибка сессии (нарушение границ параметров, неожиданное
     * исключение инфраструктуры, отказ скан-бюджета). Ошибки ОТДЕЛЬНЫХ
     * прогонов сюда НЕ попадают: X2-сбой → fitness 0.0 и продолжение
     * (нюансы п. 0.4), ошибка кэша → fallback на X2 (§9), ошибка валидации
     * → пропуск стратегии — всё внутри поиска (Шаг 5).
     *
     * @param partialResult накопленный (partial) результат при остановке
     *        с частичным итогом — [TerminationReason.BUDGET_STOPPED] и
     *        подобные (K3/K4, этап 4); null — ошибка без результата.
     *        Заполнение UI-топа из partialResult — редуктор Шага 7.
     */
    data class Error(
        val message: String,
        val cause: Throwable? = null,
        val partialResult: SearchResult? = null,
    ) : GenerationEvent()
}

/**
 * Итог сессии генерации (возврат [GeneratorOrchestrator.run] — прямой
 * suspend-контракт для ViewModel без Flow; тот же итог, что и последнее
 * событие соответствующего Flow-варианта).
 */
sealed class GenerationOutcome {

    /** Цель достигнута или поколения исчерпаны. */
    data class Completed(val result: SearchResult) : GenerationOutcome()

    /** Отмена: накопленный (partial) результат. */
    data class Cancelled(val result: SearchResult) : GenerationOutcome()

    /**
     * Фатальная ошибка сессии (см. [GenerationEvent.Error]); при остановке
     * с частичным итогом (скан-бюджет и подобные) несёт [partialResult] —
     * накопленный топ сохраняется (K3/K4, этап 4).
     */
    data class Error(
        val message: String,
        val cause: Throwable? = null,
        val partialResult: SearchResult? = null,
    ) : GenerationOutcome()

    /** true — сессия отменена пользователем (GenerationResult(cancelled=true), нюансы п. 13). */
    val cancelled: Boolean get() = this is Cancelled
}
