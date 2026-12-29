package io.github.romanvht.byedpi.generator.search

import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.x2.X2Result

/**
 * Конфигурация эволюционного поиска (master-promt_v2 «АРХИТЕКТУРА» §5).
 * Границы из §5 проверяются [require]'ами — выход за них является ошибкой
 * вызывающего кода (Шаг 6 подключает префы byedpi_gen_*; здесь — чистая
 * конфигурация с эталонными значениями, тестируемая без Android).
 *
 * @param populationSize размер популяции (12, границы 8..16);
 * @param generations число поколений (10, границы 5..15);
 * @param mutationRate доля слотов поколения, замещаемых мутантами
 *        (0.2, границы 0.1..0.3);
 * @param crossoverRate доля слотов поколения, замещаемых потомками
 *        кроссовера (0.3, границы 0.1..0.5);
 * @param elitism число элиты — лучших стратегий, переносимых в следующее
 *        поколение без изменений (2, границы 1..4);
 * @param targetFitness целевой fitness: поиск останавливается, как только
 *        лучшая стратегия достигает его (0.85);
 * @param concurrency максимум ПАРАЛЛЕЛЬНЫХ X2-прогонов (1, границы 1..4 —
 *        зарезервированы). ЭТАП 2 (K1a): дефолт = 1 — нативная сессия
 *        (`:native`-процесс) обслуживает ОДНОГО клиента; параллельные
 *        прогоны к одному NativeSession ломают друг друга (ответы уходят
 *        последнему клиенту, остальные падают по таймауту). Реальный
 *        параллелизм вернётся ТОЛЬКО после пула независимых движков
 *        (отдельные порты/процессы); Android-фасад дополнительно
 *        сериализует прогоны общим мьютексом ([io.github.romanvht
 *        .byedpi.generator.orchestrator.FacadeX2Runner]) и зажимает
 *        concurrency в 1;
 * @param seedStrategies начальные стратегии: пак S №1..№22, OwnList,
 *        «история» из кэша (cli-строки → fromCli; сборка — Шаг 6).
 *        Валидные (ConstraintEngine) идут в популяцию первыми в порядке
 *        списка, с дедупликацией по каноническому CLI; недостающее —
 *        sampleWeighted().
 */
data class SearchConfig(
    val populationSize: Int = DEFAULT_POPULATION,
    val generations: Int = DEFAULT_GENERATIONS,
    val mutationRate: Double = DEFAULT_MUTATION,
    val crossoverRate: Double = DEFAULT_CROSSOVER,
    val elitism: Int = DEFAULT_ELITISM,
    val targetFitness: Float = DEFAULT_TARGET,
    val concurrency: Int = DEFAULT_CONCURRENCY,
    val seedStrategies: List<Strategy> = emptyList(),
) {
    init {
        require(populationSize in POP_MIN..POP_MAX) {
            "populationSize $populationSize вне границ $POP_MIN..$POP_MAX (master-promt §5)"
        }
        require(generations in GEN_MIN..GEN_MAX) {
            "generations $generations вне границ $GEN_MIN..$GEN_MAX (master-promt §5)"
        }
        require(mutationRate in MUT_MIN..MUT_MAX) {
            "mutationRate $mutationRate вне границ $MUT_MIN..$MUT_MAX (master-promt §5)"
        }
        require(crossoverRate in CRX_MIN..CRX_MAX) {
            "crossoverRate $crossoverRate вне границ $CRX_MIN..$CRX_MAX (master-promt §5)"
        }
        require(elitism in ELITE_MIN..ELITE_MAX) {
            "elitism $elitism вне границ $ELITE_MIN..$ELITE_MAX (master-promt §5)"
        }
        require(targetFitness in 0f..1f) { "targetFitness $targetFitness вне [0..1]" }
        require(concurrency in CONC_MIN..CONC_MAX) {
            "concurrency $concurrency вне границ $CONC_MIN..$CONC_MAX (master-promt §5)"
        }
        require(elitism < populationSize) {
            "elitism ($elitism) должен быть меньше populationSize ($populationSize)"
        }
    }

    companion object {
        const val DEFAULT_POPULATION = 12
        const val DEFAULT_GENERATIONS = 10
        const val DEFAULT_MUTATION = 0.2
        const val DEFAULT_CROSSOVER = 0.3
        const val DEFAULT_ELITISM = 2
        const val DEFAULT_TARGET = 0.85f

        /**
         * Дефолтный максимум параллельных X2-прогонов (этап 2, K1a): 1 —
         * одна нативная сессия на процесс обслуживает одного клиента.
         * Параллелизм включится только после пула независимых движков
         * (см. KDoc [SearchConfig]).
         */
        const val DEFAULT_CONCURRENCY = 1

        // Границы master-promt §5.
        const val POP_MIN = 8
        const val POP_MAX = 16
        const val GEN_MIN = 5
        const val GEN_MAX = 15
        const val MUT_MIN = 0.1
        const val MUT_MAX = 0.3
        const val CRX_MIN = 0.1
        const val CRX_MAX = 0.5
        const val ELITE_MIN = 1
        const val ELITE_MAX = 4
        const val CONC_MIN = 1
        const val CONC_MAX = 4
    }
}

/**
 * Итог одного X2-прогона стратегии (через фасад Шага 6): структурный
 * результат + закладка x2TestId (грилинг B7 — имя папки отчёта X2, если
 * прогон шёл через полный X2).
 *
 * @param result разбор отчёта X2ResultParser (структурный снапшот; rawLog
 *        живёт только в памяти сессии — кэш его не хранит, Шаг 4);
 * @param x2TestId имя папки отчёта, null если фасад его не вернул.
 */
data class X2RunOutcome(val result: X2Result, val x2TestId: String? = null)

/**
 * Фасад X2-прогона для эволюционного поиска (master-promt §5: «кэш →
 * иначе X2 через существующий фасад»; §9: «X2 вызывать ТОЛЬКО через
 * существующий фасад… не переписывать, не менять сигнатуры»).
 *
 * РЕАЛЬНАЯ реализация подключается на Шаге 6 (GeneratorOrchestrator)
 * поверх существующего фасада DiagnosticsEngine/runX2Single — здесь
 * интерфейс и инъекция, чтобы поиск тестируем моком на JVM (критерий
 * приёмки №1). Фасад НЕ меняется.
 *
 * @param cli канонизированная CLI-строка стратегии (toCli) — та же, что
 *        и ключ кэша.
 */
fun interface X2Runner {
    /**
     * X2-прогон стратегии. null — ошибка/таймаут прогона: fitness 0.0,
     * поиск продолжается (нюансы п. 0.4, master-promt §9). Вызов идёт
     * внутри withContext(Dispatchers.IO) и Semaphore(concurrency);
     * отмена корутины — cooperative: реализация обязана отвечать на
     * отмену между внутренними шагами (нюансы п. 9/13, Шаг 6).
     */
    suspend fun run(cli: String): X2RunOutcome?
}

/**
 * Статус оценки особи (P4, этап 12): ошибки X2 перестают быть
 * неотличимы от плохой стратегии (fitness 0.0) — статус доходит до
 * [SearchResult]/статистики/UI, ошибки НЕ искажают важности параметров.
 */
enum class EvaluationStatus {
    /** Успешный X2-прогон. */
    OK,

    /** Fitness взят из кэша (прогон X2 не выполнялся). */
    FROM_CACHE,

    /** Прогон не дал балла чекера (https == null / total ≤ 0). */
    PARSE_ERROR,

    /** Ошибка/занятость движка (включая EngineBusyException). */
    ENGINE_ERROR,

    /** Стартовый таймаут движка (EngineStartTimeoutException). */
    TIMEOUT,

    /** Отказ скан-бюджета (остановка поиска — отдельный исход). */
    BUDGET_STOP,
}

/**
 * Ошибка оценки X2-прогона с классификацией (P4, этап 12): типизированные
 * исключения вместо неотличимого null. [status] — классификация для
 * [EvaluationStatus]. НЕ подкласс CancellationException: ошибка прогона —
 * не отмена пользователя (этап 4).
 */
open class X2EvaluationException(
    message: String,
    val status: EvaluationStatus,
) : Exception(message)

/** Отчёт/результат бенчмарка без валидного балла чекера → PARSE_ERROR. */
class X2ParseException(message: String) : X2EvaluationException(message, EvaluationStatus.PARSE_ERROR)

/**
 * Особь популяции: стратегия + канонический CLI + fitness.
 *
 * @param fromCache true — fitness взят из кэша (прогон X2 не выполнялся).
 * @param status статус оценки (P4, этап 12; OK — по умолчанию для
 *        особей, перенесённых без переоценки — элита/выжившие).
 */
data class Individual(
    val strategy: Strategy,
    val cli: String,
    val fitness: Float,
    val fromCache: Boolean = false,
    val status: EvaluationStatus = EvaluationStatus.OK,
)

/** Причина остановки поиска. */
enum class TerminationReason {
    /** Достигнут targetFitness (best ≥ target). */
    TARGET_REACHED,

    /** Исчерпаны поколения (generations). */
    GENERATIONS_DONE,

    /** Отмена корутины — нормальный сценарий (нюансы п. 9/13). */
    CANCELLED,

    /**
     * Отказ скан-бюджета ([io.github.romanvht.byedpi.utility
     * .ScanBudgetStoppedException], K3/K4, этап 4): поиск остановлен по
     * лимиту диагностических соединений — НЕ отмена пользователя;
     * сессия возвращает накопленный результат как Error с partialResult.
     */
    BUDGET_STOPPED,

    /**
     * Порог ошибок X2 (P4, этап 12): доля ошибок в поколении > 50 % (при
     * ≥ 4 оценках) или 4 ошибки подряд — поиск остановлен с накопленным
     * результатом; сессия отдаёт Error с partialResult и понятной
     * диагностикой (не «успешные нули»).
     */
    ERROR_THRESHOLD,

    /**
     * Смена сети в ходе сессии (P2, этап 15): отпечаток не совпал —
     * накопленный топ сохраняется, новые оценки под старым отпечатком
     * не пишутся; сессия отдаёт Error с partialResult и понятным текстом.
     */
    NETWORK_CHANGED,
}

/**
 * Итог поиска: лучшая стратегия, топ, финальные важности и причина
 * остановки. Отмена возвращает НАКОПЛЕННОЕ (partial) — master-promt §5
 * «возвращает cancelled=true с накопленным», нюансы п. 13.
 *
 * @param best лучшая особь финальной популяции (null — поиск не успел
 *        оценить ни одной стратегии, возможен только при мгновенной отмене);
 * @param top финальная популяция, отсортированная по убыванию fitness
 *        (UI Шага 7 берёт первые 5 — «таблица топ-5»);
 * @param generations число ВЫПОЛНЕННЫХ оценок поколений (0 — цель
 *        достигнута сразу на посевной популяции);
 * @param importance важности последней оценки
 *        (ParameterImportanceEstimator.ImportanceReport.importance);
 *        пусто, если оценка не выполнялась (n < 2);
 * @param frozen параметры, «замороженные» при importance < 0.05 три
 *        поколения подряд (§6); мутация их не трогает;
 * @param x2Runs фактические X2-прогоны за сессию (без попаданий кэша);
 * @param cacheHits попаданий в кэш за сессию.
 */
data class SearchResult(
    val best: Individual?,
    val top: List<Individual>,
    val generations: Int,
    val reason: TerminationReason,
    val importance: Map<String, Double>,
    val importanceLowConfidence: Boolean,
    val frozen: Set<String>,
    val x2Runs: Int,
    val cacheHits: Int,
    /** Число ошибочных оценок за сессию (P4, этап 12; статусы ≠ OK/FROM_CACHE). */
    val errorCount: Int = 0,
    /** Время поиска, мс (от вызова search до результата). */
    val durationMs: Long = 0,
    /** Распределение статусов оценок (P4; пусто — оценок не было). */
    val statusCounts: Map<EvaluationStatus, Int> = emptyMap(),
    /** Последняя ошибка оценки (человекочитаемая, для диагностики). */
    val lastError: String? = null,
)

/**
 * Слушатель прогресса поколений (для Flow-контракта Шага 6: после
 * каждого оценённого поколения оркестратор транслирует в
 * GenerationCompleted). Вызывается в корутине поиска; должен быть
 * быстрым и неблокирующим.
 */
fun interface GenerationListener {
    /**
     * @param generation номер завершённого поколения (0 — посевная
     *        популяция после первой оценки);
     * @param best лучшая особь поколения;
     * @param importance важности на этот момент (может быть пусто);
     * @param lowConfidence флаг доверия оценки (n < 2·population).
     */
    fun onGeneration(
        generation: Int,
        best: Individual,
        importance: Map<String, Double>,
        lowConfidence: Boolean,
    )
}
