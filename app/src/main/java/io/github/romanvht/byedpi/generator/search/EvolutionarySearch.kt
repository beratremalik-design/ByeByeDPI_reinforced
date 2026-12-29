package io.github.romanvht.byedpi.generator.search

import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.constraints.ValidationResult
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.importance.ParameterImportanceEstimator
import io.github.romanvht.byedpi.generator.sampler.StrategySampler
import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.ParamEntry
import io.github.romanvht.byedpi.generator.space.ParamSpec
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.Scope
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.services.EngineBusyException
import io.github.romanvht.byedpi.services.EngineStartTimeoutException
import io.github.romanvht.byedpi.utility.ScanBudgetStoppedException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.Random
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt

/** Пол веса важности при мутации (§6: «mutation ∝ importance с минимальным полом»). */
private const val IMPORTANCE_FLOOR = 0.05

/**
 * EvolutionarySearch (master-promt_v2 «АРХИТЕКТУРА» §5, нюансы_v2.md
 * п. 12/13/14): эволюционный поиск стратегий с адаптивной оценкой
 * важности параметров.
 *
 * ЭТАПЫ (порядок §5; поколение = selection → mutation → crossover →
 * evaluation):
 * 1. SEEDING — валидные [SearchConfig.seedStrategies] (пак S №1..№22,
 *    OwnList, история кэша; дедуп по каноническому CLI, порядок списка
 *    сохраняется) + [StrategySampler.sampleWeighted] до populationSize;
 * 2. EVALUATION — по каждой особи: кэш (ключ sha256(toCli), политика §4)
 *    → иначе X2 через инъекцию [X2Runner] (фасад Шага 6) под
 *    Semaphore(concurrency), вызов — withContext(Dispatchers.IO)
 *    (блокирующий JNI фасада Шага 6); ошибка X2 → fitness 0.0, поиск НЕ
 *    прерывается (нюансы п. 0.4); успех → запись в кэш (ошибка кэша
 *    игнорируется — «ошибка кэша → fallback на X2-прогон», §9);
 * 3. SELECTION — сортировка по fitness; элита [SearchConfig.elitism]
 *    переносится без изменений; родители мутаций/кроссовера — верхняя
 *    половина отсортированной популяции;
 * 4. MUTATION — доля слотов поколения [SearchConfig.mutationRate]: выбор
 *    1–2 ПАРАМЕТРОВ с весом = importance (пол [IMPORTANCE_FLOOR], frozen
 *    исключены); операция: изменить значение вхождения (resample
 *    [StrategySampler.sampleValue] — те же практичные диапазоны, что и
 *    посев) / добавить вхождение / удалить вхождение; multi-параметр:
 *    мутирует ОДНО вхождение (добавить/удалить/изменить элемент parts[],
 *    master-promt §5); после сборки — validate, до 3 попыток, иначе
 *    родитель без изменений;
 * 5. CROSSOVER — доля слотов поколения [SearchConfig.crossoverRate]:
 *    два родителя из верхней половины; потомок собирается per-параметр:
 *    имя параметра целиком (все его вхождения) берётся от родителя A
 *    или B с вероятностью 0.5 (скелет групп — случайный родитель,
 *    профили -A со скелетом); валидация — до 3 попыток, иначе копия
 *    родителя A;
 * 6. TERMINATION — best ≥ targetFitness / исчерпаны поколения / отмена.
 *
 * ВАЖНОСТИ (§6): после каждого поколения [ParameterImportanceEstimator]
 * оценивается по ВСЕЙ накопленной выборке сессии (уникальные cli —
 * «в памяти сессии», п. 12); lowConfidence при n < 2·populationSize;
 * параметр FROZEN при importance < [FROZEN_THRESHOLD] (0.05) ТРИ
 * поколения ПОДРЯД (счётчик сбрасывается при importance ≥ порога).
 * РЕШЕНИЕ: заморозка учитывается только при доверительной оценке
 * (!lowConfidence) — при n < 2·population ранги шумные, замораживать по
 * шуму преждевременно; мутационные веса importance работают всегда
 * (с полом). Зафиксировано в ЖУРНАЛЕ S5.
 *
 * ОТМЕНА (cooperative, нюансы п. 9/13): isActive между X2-вызовами и
 * между поколениями; CancellationException ЛОВИТСЯ ТОЛЬКО при реальной
 * отмене корутины (!isActive — K3, этап 4: чужой CancellationException при
 * активной корутине — ошибка оценки, а не «Остановлено») и возвращает
 * [SearchResult] с reason=CANCELLED и накопленным топом (master-promt
 * §5: «возвращает cancelled=true с накопленным»; без исключений в UI).
 * Отказ скан-бюджета ([ScanBudgetStoppedException]) — отдельный исход:
 * reason=BUDGET_STOPPED с накопленным (partial) топом — НЕ отмена.
 * Повторный запуск после отмены работает (search — состояние только
 * локальное).
 *
 * ДЕТЕРМИНИЗМ: [Random] инъекция (юнит-тесты — фиксированный seed).
 * Данные сессии (важности/заморозки/выборка) живут внутри [search] —
 * между сессиями не сохраняются (п. 12).
 */
class EvolutionarySearch(
    private val space: StrategyParamSpace,
    private val engine: StrategyConstraintEngine,
    private val sampler: StrategySampler,
    /** Фасад X2-прогона (Шаг 6 поверх существующего фасада; тесты — мок). */
    private val runner: X2Runner,
    /** Кэш оценок (Шаг 4); null — без кэша (все особи через X2). */
    private val cache: StrategyCache? = null,
    private val fitnessConfig: FitnessCalculator.FitnessConfig =
        FitnessCalculator.FitnessConfig(),
    /** Приёмник логов (Log недоступен в JVM-тестах). */
    private val log: (String) -> Unit = {},
    /** Слушатель прогресса поколений (Flow-контракт Шага 6). */
    private val onGeneration: GenerationListener? = null,
    /** Приёмник чекпоинтов (K5b, этап 8) — после каждого поколения. */
    private val onCheckpoint: CheckpointListener? = null,
    /** Слушатель прогресса ОЦЕНОК (P4, этап 12) — после каждого кандидата. */
    private val onProgress: ProgressListener? = null,
    /**
     * Провайдер АКТУАЛЬНОГО отпечатка сети (P2, этап 15): проверяется перед
     * каждым поколением; несовпадение с отпечатком сессии → остановка с
     * NETWORK_CHANGED (оценки не смешиваются между сетями). null — проверка
     * выключена (JVM-тесты/отпечаток константен).
     */
    private val fingerprintProvider: (() -> String)? = null,
    private val random: Random = Random(SecureRandom().nextLong()),
) {

    /**
     * Поиск (одна сессия генерации). Отмена — через отмену корутины
     * вызова; возвращает накопленный результат (reason=CANCELLED).
     *
     * @param config конфигурация (границы — см. [SearchConfig]);
     * @param networkFingerprint отпечаток сети (Шаг 4) — политика кэша;
     * @param resume состояние возобновления (K5b, этап 8; null — новая
     *        сессия): посев/оценка завершённых поколений не повторяются,
     *        поиск продолжается с resume.completedGeneration + 1.
     */
    suspend fun search(
        config: SearchConfig,
        networkFingerprint: String,
        resume: ResumeState? = null,
        profileHash: String = "",
    ): SearchResult {
        val state = SessionState(
            config = config,
            fingerprint = networkFingerprint,
            profileHash = profileHash,
            estimator = ParameterImportanceEstimator(space.spec),
            fitnessConfig = fitnessConfig,
        )
        if (resume != null) restoreResume(state, resume)
        return try {
            if (resume == null) runSearch(state) else runSearchResumed(state, resume)
        } catch (e: NetworkChangedSignal) {
            // P2 (этап 15): смена сети в ходе сессии — накопленный топ
            // сохраняется, новые оценки под старым отпечатком не пишутся.
            log("поиск остановлен: сеть сменилась в ходе сессии (fingerprint mismatch)")
            state.result(TerminationReason.NETWORK_CHANGED)
        } catch (e: ErrorThresholdSignal) {
            // P4 (этап 12): порог ошибок X2 — остановка с накопленным
            // результатом (не «успешные нули»); сессия отдаст Error с
            // partialResult и диагностикой.
            log("поиск остановлен по порогу ошибок X2 после ${state.generationsDone} поколений " +
                "(ошибок ${state.errorCount}, последняя: ${state.lastError ?: "-"})")
            state.result(TerminationReason.ERROR_THRESHOLD)
        } catch (e: ScanBudgetStoppedException) {
            // K3/K4 (этап 4): отказ скан-бюджета — НЕ отмена пользователя:
            // накопленный результат с причиной BUDGET_STOPPED; сессия
            // переведёт это в Error с partialResult (не «Остановлено»).
            log("поиск остановлен скан-бюджетом после ${state.generationsDone} поколений (x2Runs=${state.x2Runs})")
            state.result(TerminationReason.BUDGET_STOPPED)
        } catch (e: CancellationException) {
            // K3 (этап 4): отмена — НОРМАЛЬНЫЙ сценарий (нюансы п. 13) ТОЛЬКО
            // при реальной отмене корутины; чужой CancellationException при
            // активной корутине пробрасывается (не маскировать «Остановлено»).
            if (!currentCoroutineContext().isActive) {
                log("поиск отменён после ${state.generationsDone} поколений (x2Runs=${state.x2Runs})")
                state.result(TerminationReason.CANCELLED)
            } else {
                throw e
            }
        }
    }

    /** Восстановление состояния сессии из чекпоинта (K5b, этап 8). */
    private fun restoreResume(state: SessionState, resume: ResumeState) {
        state.generationsDone = resume.completedGeneration
        state.x2Runs = resume.x2Runs
        state.cacheHits = resume.cacheHits
        state.lastImportance = resume.importance
        state.lastLowConfidence = resume.importanceLowConfidence
        state.lastPopulation = resume.population
        state.frozenTracker.restore(resume.frozen)
        // Восстановление выборки важностей из популяции чекпоинта:
        // estimator получает те же (cli → фичи, fitness) образцы, что были
        // накоплены к моменту прерывания (дедуп по unique CLI — п. 12).
        for (individual in resume.population) {
            if (individual.cli.isEmpty()) continue
            if (state.sampledClis.add(individual.cli)) {
                state.samples.add(
                    ParameterImportanceEstimator.Sample(
                        features = state.estimator.extractFeatures(individual.strategy),
                        fitness = individual.fitness.toDouble(),
                    ),
                )
            }
        }
        log("сессия возобновлена с поколения ${resume.completedGeneration} " +
            "(популяция ${resume.population.size}, x2Runs=${resume.x2Runs})")
    }

    private suspend fun runSearch(state: SessionState): SearchResult {
        val config = state.config

        // --- SEEDING: валидные seed'ы (дедуп по CLI, порядок списка) +
        //     sampleWeighted до populationSize.
        val seeded = seed(config).map { Individual(it, cli = "", fitness = NOT_EVALUATED) }
        // --- EVALUATION поколения 0 (посевная популяция).
        state.currentGeneration = 0
        state.currentPopulationSize = seeded.size
        state.evaluatedInGeneration = 0
        val population = evaluate(seeded, state)
        state.generationsDone = 0
        updateImportance(population, state)
        emitGeneration(state, population, generation = 0)
        if (population.best().fitness >= config.targetFitness) {
            return state.result(TerminationReason.TARGET_REACHED)
        }

        for (generation in 1..config.generations) {
            if (!currentCoroutineContext().isActive) {
                return state.result(TerminationReason.CANCELLED)
            }
            checkFingerprint(state)
            val next = evolveGeneration(population, state, generation)
            if (next.best().fitness >= config.targetFitness) {
                return state.result(TerminationReason.TARGET_REACHED)
            }
        }
        return state.result(TerminationReason.GENERATIONS_DONE)
    }

    /**
     * Возобновлённый поиск (K5b, этап 8): популяция из чекпоинта уже
     * оценена (fitness ≥ 0 — переоценки/новых X2 нет), продолжение —
     * с поколения resume.completedGeneration + 1. Точное совпадение
     * траектории с непрерывной сессией не гарантируется (состояние Random
     * не сериализуется), но поведение детерминировано при одинаковом
     * чекпоинте (seed продолжения — Random(seed + поколение)).
     */
    private suspend fun runSearchResumed(state: SessionState, resume: ResumeState): SearchResult {
        val config = state.config
        val population = state.lastPopulation
        if (population.isEmpty()) {
            // Чекпоинт без популяции — возобновлять нечего: новая сессия.
            log("чекпоинт без популяции — поиск с нуля")
            return runSearch(state)
        }
        state.currentGeneration = resume.completedGeneration
        state.currentPopulationSize = population.size
        emitGeneration(state, population, generation = resume.completedGeneration)
        if (population.best().fitness >= config.targetFitness) {
            return state.result(TerminationReason.TARGET_REACHED)
        }
        for (generation in (resume.completedGeneration + 1)..config.generations) {
            if (!currentCoroutineContext().isActive) {
                return state.result(TerminationReason.CANCELLED)
            }
            checkFingerprint(state)
            val next = evolveGeneration(population, state, generation)
            if (next.best().fitness >= config.targetFitness) {
                return state.result(TerminationReason.TARGET_REACHED)
            }
        }
        return state.result(TerminationReason.GENERATIONS_DONE)
    }

    /**
     * Одно поколение поиска (SELECTION → MUTATION → CROSSOVER →
     * EVALUATION → важности → события) — общий код новой и возобновлённой
     * сессий. Возвращает новую популяцию.
     */
    private suspend fun evolveGeneration(
        population: List<Individual>,
        state: SessionState,
        generation: Int,
    ): List<Individual> {
        val config = state.config

        // --- SELECTION: сортировка; элита; родители — верхняя половина.
        val sorted = population.sortedByDescending { it.fitness }
        val elites = sorted.take(config.elitism)
        val topHalf = sorted.take(max(config.elitism, config.populationSize / 2))

        // --- MUTATION: доля слотов поколения; вес параметра = importance.
        //     P2 (этап 10): клоны родителя (mutate не изменил стратегию) НЕ
        //     добавляются — до 3 попыток, затем добор sampleWeighted; дедуп
        //     по каноническому CLI внутри поколения.
        val slots = config.populationSize - elites.size
        val seen = HashSet<String>().also { seen ->
            elites.forEach { seen.add(space.toCli(it.strategy)) }
        }
        val nMutants = (config.mutationRate * slots).roundToInt()
        val mutants = ArrayList<Individual>(nMutants)
        repeat(nMutants) {
            var child = pickUniqueChild(seen, state) {
                val parent = pickParent(topHalf) ?: return@pickUniqueChild null
                val candidate = mutate(parent.strategy, state.lastImportance, state.frozen())
                if (candidate === parent.strategy) null else candidate
            }
            if (child == null) {
                child = sampleUnique(seen, state) ?: return@repeat
            }
            mutants += child
        }

        // --- CROSSOVER: доля слотов поколения; top-half родители.
        //     P2: потомок-клон родителя A (crossover → null) НЕ добавляется —
        //     до 3 попыток на другую пару, затем добор sampleWeighted.
        val nChildren = (config.crossoverRate * slots).roundToInt()
        val children = ArrayList<Individual>(nChildren)
        repeat(nChildren) {
            var child = pickUniqueChild(seen, state) {
                val a = pickParent(topHalf) ?: return@pickUniqueChild null
                val b = pickParent(topHalf.filter { it !== a }) ?: return@pickUniqueChild null
                val candidate = crossover(a.strategy, b.strategy)
                if (candidate == null || candidate === a.strategy) null else candidate
            }
            if (child == null) {
                child = sampleUnique(seen, state) ?: return@repeat
            }
            children += child
        }

        // --- Выжившие: верхняя половина без изменений (заполнение
        //     остатка слотов; fitness перенесён — переоценки нет).
        //     СЛУЧАЙНЫЙ выбор из верхней половины (а не первые по рангу):
        //     детерминированное заполнение выживших теряет особи хвоста
        //     topHalf каждый раз — генетический материал ранга
        //     populationSize/2 (носители редких ценных признаков)
        //     вымирал бы после первого поколения (проверено
        //     диагностикой S5 — поиск стагнировал на посевном best).
        //     P2: добор ИСКЛЮЧАЕТ уже добавленных в next (раньше мог добавить
        //     дубликат элиты/выжившего).
        val next = ArrayList<Individual>(config.populationSize)
        next.addAll(elites)
        next.addAll(mutants)
        next.addAll(children)
        val survivors = topHalf.filter { space.toCli(it.strategy) !in seen }.toMutableList()
        while (next.size < config.populationSize && survivors.isNotEmpty()) {
            val pick = survivors.removeAt(random.nextInt(survivors.size))
            next.add(pick)
            seen.add(space.toCli(pick.strategy))
        }

        state.currentGeneration = generation
        state.currentPopulationSize = next.take(config.populationSize).size
        state.evaluatedInGeneration = 0
        val evaluated = evaluate(next.take(config.populationSize), state)
        state.generationsDone = generation
        updateImportance(evaluated, state)
        emitGeneration(state, evaluated, generation)
        return evaluated
    }

    /**
     * Попытки получить УНИКАЛЬНОГО потомка (P2, этап 10): [produce] до
     * [MUTATE_TRIES] раз; кандидат с CLI, уже присутствующим в поколении
     * ([seen]), считается неудачей. null — попытки исчерпаны (caller добирает
     * сэмплом). Возвращает Individual с cli, добавленным в [seen].
     */
    private inline fun pickUniqueChild(
        seen: MutableSet<String>,
        state: SessionState,
        produce: () -> Strategy?,
    ): Individual? {
        repeat(MUTATE_TRIES) {
            val candidate = produce() ?: return null
            val cli = space.toCli(candidate)
            if (seen.add(cli)) {
                return Individual(candidate, cli, fitness = NOT_EVALUATED)
            }
        }
        return null
    }

    /**
     * Добор уникальной особи сэмплером (P2, этап 10): sampleWeighted до
     * SEED_TRIES·populationSize попыток с проверкой уникальности CLI.
     * null — сэмплер не дал уникального (крайний случай — слот пропускается,
     * остаток заполняют выжившие).
     */
    private fun sampleUnique(seen: MutableSet<String>, state: SessionState): Individual? {
        repeat(SEED_TRIES * state.config.populationSize) {
            val candidate = sampler.sampleWeighted()
            val cli = space.toCli(candidate)
            if (seen.add(cli)) {
                return Individual(candidate, cli, fitness = NOT_EVALUATED)
            }
        }
        return null
    }

    /**
     * Проверка актуальности отпечатка сети (P2, этап 15): перед каждым
     * поколением; несовпадение — NetworkChangedSignal (оценки не
     * смешиваются). Ошибки провайдера игнорируются (сеть временно
     * недоступна — отпечаток не достоверен, проверка пропускается).
     */
    private fun checkFingerprint(state: SessionState) {
        val provider = fingerprintProvider ?: return
        val actual = try {
            provider()
        } catch (e: Exception) {
            log("fingerprint provider failed (${e.javaClass.simpleName}) — проверка пропущена")
            return
        }
        if (actual != state.fingerprint) throw NetworkChangedSignal()
    }

    /**
     * Частичный итог + проброс (K3/K4 этап 4, P4 этап 12): перенесённые и
     * уже завершённые оценки — в lastPopulation, хвост отменяется, исходное
     * исключение пробрасывается.
     */
    private fun collectPartialAndRethrow(
        state: SessionState,
        population: List<Individual>,
        deferred: List<Deferred<Individual>>,
        e: Exception,
    ) {
        deferred.forEach { runCatching { it.cancel() } }
        val partial = ArrayList<Individual>(population.size)
        for (individual in population) {
            if (individual.fitness >= 0f) partial.add(individual)
        }
        for (d in deferred) {
            runCatching { d.getCompleted() }.getOrNull()?.let { partial.add(it) }
        }
        state.lastPopulation = partial
        throw e
    }

    /**
     * Порог ошибок поколения (P4, этап 12): доля ошибок среди НОВЫХ оценок
     * поколения > 50 % при ≥ 4 оценках — сигнал остановки (накопленный
     * результат возвращается с ERROR_THRESHOLD).
     */
    private fun checkErrorThreshold(state: SessionState, evaluated: List<Individual>) {
        if (evaluated.size < MIN_EVALUATED_FOR_THRESHOLD) return
        val errors = evaluated.count {
            it.status != EvaluationStatus.OK && it.status != EvaluationStatus.FROM_CACHE
        }
        if (errors * 2 > evaluated.size) throw ErrorThresholdSignal()
    }

    /** События поколения: прогресс (Шаг 6) + чекпоинт (K5b, этап 8). */
    private fun emitGeneration(
        state: SessionState,
        population: List<Individual>,
        generation: Int,
    ) {
        onGeneration?.onGeneration(
            generation, population.best(), state.lastImportance, state.lastLowConfidence,
        )
        onCheckpoint?.onCheckpoint(
            CheckpointSnapshot(
                generation = generation,
                population = population,
                importance = state.lastImportance,
                importanceLowConfidence = state.lastLowConfidence,
                frozen = state.frozen(),
                x2Runs = state.x2Runs,
                cacheHits = state.cacheHits,
            ),
        )
    }

    // -------------------------------------------------------- seeding

    /**
     * Валидные seed'ы (ConstraintEngine) в порядке списка, дедуп по
     * каноническому CLI; недостающее — sampleWeighted (уже валидны).
     * Невалидные seed'ы пропускаются с логом (ошибка валидации → пропуск
     * стратегии, master-promt §9).
     */
    private fun seed(config: SearchConfig): List<Strategy> {
        val out = ArrayList<Strategy>(config.populationSize)
        val seen = HashSet<String>()
        for (s in config.seedStrategies) {
            if (out.size == config.populationSize) break
            val cli = space.toCli(s)
            if (!seen.add(cli)) continue
            when (val v = engine.validate(s)) {
                is ValidationResult.Valid -> out.add(s)
                is ValidationResult.Invalid -> log("seed пропущен: ${v.reasons.first()}")
            }
        }
        var tries = 0
        while (out.size < config.populationSize &&
            tries < SEED_TRIES * config.populationSize
        ) {
            tries++
            val s = sampler.sampleWeighted()
            if (seen.add(space.toCli(s))) out.add(s)
        }
        // Крайний случай (сэмплер не дал уникальных значений): циклическое
        // заполнение уже имеющимися валидными стратегиями.
        var fill = 0
        while (out.size < config.populationSize && out.isNotEmpty()) {
            out.add(out[fill % out.size])
            fill++
        }
        return out
    }

    // ------------------------------------------------------ evaluation

    /**
     * Оценка популяции: кэш → X2 (Semaphore(concurrency), Dispatchers.IO).
     * Особи с fitness = [NOT_EVALUATED] оцениваются параллельно; уже
     * оцененные (элита/выжившие) переносятся как есть. Ошибка X2 →
     * fitness 0.0 (нюансы п. 0.4), поиск продолжается. isActive — между
     * X2-вызовами (отмена не даёт новых запусков).
     */
    private suspend fun evaluate(
        population: List<Individual>,
        state: SessionState,
    ): List<Individual> = supervisorScope {
        // supervisorScope (K3, этап 4): отказ одной оценки НЕ каскадно
        // отменяет собравшийся контекст до проброса исключения — awaitAll
        // возвращает ИСХОДНОЕ исключение (ScanBudgetStoppedException), что
        // даёт накопить частичный итог для BUDGET_STOPPED. Внешняя отмена
        // по-прежнему приходит CE и пробрасывается как есть.
        val sem = Semaphore(state.config.concurrency)
        val result = ArrayList<Individual>(population.size)
        val deferred = ArrayList<Deferred<Individual>>(population.size)
        for (individual in population) {
            if (individual.fitness >= 0f) {
                result.add(individual) // оценена ранее — переносим без переоценки
            } else {
                deferred.add(async { sem.withPermit { evaluateOne(individual, state) } })
            }
        }
        try {
            result.addAll(deferred.awaitAll())
            // Частичный итог поколения фиксируется ДО проверки порога
            // ошибок — иначе топ-результат ERROR_THRESHOLD терялся.
            state.lastPopulation = result
            checkErrorThreshold(state, deferred.mapNotNull { runCatching { it.getCompleted() }.getOrNull() })
        } catch (e: ScanBudgetStoppedException) {
            // K3/K4 (этап 4): отказ скан-бюджета — накопить ЧАСТИЧНЫЙ итог
            // (перенесённые + уже завершённые оценки) в state.lastPopulation,
            // чтобы result() вернул непустой топ с BUDGET_STOPPED; хвост
            // популяции отменяется (новые X2 не запускаются), исключение
            // пробрасывается (search() остановит поиск).
            collectPartialAndRethrow(state, population, deferred, e)
        } catch (e: ErrorThresholdSignal) {
            // P4 (этап 12): fail-fast по ошибкам — частичный итог поколения
            // тоже сохраняется (топ-результат не пуст).
            collectPartialAndRethrow(state, population, deferred, e)
        }
        state.lastPopulation = result
        result
    }

    /**
     * Оценка одной особи. КЭШ ПЕРВЫМ (master-promt §5: «кэш → иначе X2»):
     * попадание — fitness из записи, X2 не запускается (§9: «повтор с тем
     * же fingerprint не переоценивает fitness > 0.3»). Промах — X2 через
     * [runner]; null/исключение (кроме отмены) → 0.0; успех →
     * FitnessCalculator + запись в кэш.
     */
    private suspend fun evaluateOne(individual: Individual, state: SessionState): Individual {
        val cli = space.toCli(individual.strategy)
        // P2 (этап 10): дедуп по каноническому CLI В ПРЕДЕЛАХ СЕССИИ —
        // повторный CLI (клон мутации/кроссовера) не вызывает runner.
        state.evaluatedByCli[cli]?.let { return it }
        val hit = cache?.get(cli, state.fingerprint, state.profileHash)
        if (hit != null) {
            state.cacheHits++
            val cached = Individual(
                individual.strategy, cli, hit.fitness,
                fromCache = true, status = EvaluationStatus.FROM_CACHE,
            )
            state.evaluatedByCli[cli] = cached
            registerSample(cli, individual.strategy, hit.fitness, state)
            state.noteStatus(EvaluationStatus.FROM_CACHE, null)
            state.evaluatedTotal++
            state.evaluatedInGeneration++
            onProgress?.onEvaluated(
                ProgressSnapshot(
                    generation = state.currentGeneration,
                    evaluatedInGeneration = state.evaluatedInGeneration,
                    totalInGeneration = state.currentPopulationSize,
                    evaluatedTotal = state.evaluatedTotal,
                    cacheHits = state.cacheHits,
                    x2Runs = state.x2Runs,
                    errorCount = state.errorCount,
                    bestFitness = cached.fitness,
                ),
            )
            return cached
        }
        if (!currentCoroutineContext().isActive) throw CancellationException("отмена перед X2")
        // P4 (этап 12): классификация статуса ошибки + ОДИН повтор для
        // разовых сбоев движка (ENGINE_ERROR/TIMEOUT); PARSE_ERROR не
        // повторяется. x2Runs — фактические вызовы runner.
        var outcome: X2RunOutcome? = null
        var status: EvaluationStatus = EvaluationStatus.OK
        var lastError: String? = null
        var attempt = 0
        while (true) {
            attempt++
            state.x2Runs++
            try {
                outcome = withContext(Dispatchers.IO) { runner.run(cli) }
                status = EvaluationStatus.OK
                lastError = null
            } catch (e: CancellationException) {
                // K3 (этап 4): пробрасывать только при РЕАЛЬНОЙ отмене
                // корутины; чужой CancellationException при активной
                // корутине — ошибка оценки, а не отмена всей сессии.
                if (!currentCoroutineContext().isActive) throw e
                status = EvaluationStatus.ENGINE_ERROR
                lastError = "X2-раннер прерван (${e.javaClass.simpleName}): ${e.message}"
                log(lastError ?: "")
            } catch (e: ScanBudgetStoppedException) {
                // K3/K4: отказ скан-бюджета — НЕ отмена и НЕ fitness 0:
                // проброс, search() остановит поиск с BUDGET_STOPPED.
                state.errorCount++
                state.lastError = "скан-бюджет остановлен"
                throw e
            } catch (e: X2ParseException) {
                status = EvaluationStatus.PARSE_ERROR
                lastError = e.message
                log("X2 PARSE_ERROR: ${e.message}")
            } catch (e: EngineStartTimeoutException) {
                status = EvaluationStatus.TIMEOUT
                lastError = e.message
                log("X2 TIMEOUT: ${e.message}")
            } catch (e: EngineBusyException) {
                status = EvaluationStatus.ENGINE_ERROR
                lastError = e.message
                log("X2 ENGINE_ERROR: ${e.message}")
            } catch (e: Exception) {
                // Ошибка фасада/прогона — fitness 0.0, не прерывать (п. 0.4).
                status = EvaluationStatus.ENGINE_ERROR
                lastError = "${e.javaClass.simpleName}: ${e.message ?: ""}"
                log("X2 ошибка ($lastError)")
            }
            val retryable = status == EvaluationStatus.ENGINE_ERROR ||
                status == EvaluationStatus.TIMEOUT
            if (status == EvaluationStatus.OK || !retryable || attempt >= X2_EVALUATION_ATTEMPTS) break
            delay(X2_RETRY_DELAY_MS)
        }
        val fitness = outcome
            ?.let { FitnessCalculator.calculate(it.result, state.fitnessConfig) }
            ?: 0f
        if (outcome != null) {
            // Ошибка кэша → put=false → поиск продолжается без записи (§9).
            cache?.put(
                cli, outcome.result, fitness, state.fingerprint,
                outcome.x2TestId, state.profileHash,
            )
        }
        // P4 (этап 12): в выборке важностей ТОЛЬКО успешные оценки —
        // ошибки инфраструктуры не искажают важности параметров.
        if (status == EvaluationStatus.OK || status == EvaluationStatus.FROM_CACHE) {
            registerSample(cli, individual.strategy, fitness, state)
        }
        state.noteStatus(status, lastError)
        val evaluated = Individual(individual.strategy, cli, fitness, status = status)
        // P2: нулевые/ошибочные оценки тоже в карте сессии — повторный CLI
        // не гоняет X2 повторно ни в каком поколении.
        state.evaluatedByCli[cli] = evaluated
        // P4 (этап 12): прогресс после оценки каждого кандидата.
        state.evaluatedTotal++
        state.evaluatedInGeneration++
        onProgress?.onEvaluated(
            ProgressSnapshot(
                generation = state.currentGeneration,
                evaluatedInGeneration = state.evaluatedInGeneration,
                totalInGeneration = state.currentPopulationSize,
                evaluatedTotal = state.evaluatedTotal,
                cacheHits = state.cacheHits,
                x2Runs = state.x2Runs,
                errorCount = state.errorCount,
                bestFitness = evaluated.fitness,
            ),
        )
        // P4 (этап 12): fail-fast при 4 ошибках ПОДРЯД (фрагментация сессии
        // бессмысленна, если движок системно не работает).
        if (state.consecutiveErrors >= CONSECUTIVE_ERROR_LIMIT) throw ErrorThresholdSignal()
        return evaluated
    }

    // ------------------------------------------------------ важности

    /**
     * Оценка важностей по выборке сессии + счётчики заморозки
     * (importance < [FROZEN_THRESHOLD] [FROZEN_GENERATIONS] поколения
     * подряд, сброс при ≥ порога; заморозка только при доверительной
     * оценке — KDoc класса).
     */
    private suspend fun updateImportance(population: List<Individual>, state: SessionState) {
        val report = state.estimator.estimate(
            state.samples, lowConfidenceThreshold = 2 * state.config.populationSize,
        )
        state.lastImportance = report.importance
        state.lastLowConfidence = report.lowConfidence
        if (!report.lowConfidence) {
            state.frozenTracker.update(report.importance)
        }
    }

    /** Регистрация образца: уникальный cli — один раз за сессию (п. 12). */
    private fun registerSample(
        cli: String,
        strategy: Strategy,
        fitness: Float,
        state: SessionState,
    ) {
        if (state.sampledClis.add(cli)) {
            state.samples.add(
                ParameterImportanceEstimator.Sample(
                    features = state.estimator.extractFeatures(strategy),
                    fitness = fitness.toDouble(),
                ),
            )
        }
    }

    // ------------------------------------------------------- mutation

    /**
     * Мутация (master-promt §5): 1–2 параметра с весом = importance
     * (пол [IMPORTANCE_FLOOR], [frozen] исключены — §6); операции:
     * изменить значение / добавить вхождение / удалить вхождение;
     * multi — ОДНО вхождение (parts[]); auto — профиль группы / новая
     * группа / удаление не-базовой группы. После сборки — validate,
     * до 3 попыток, иначе родитель без изменений.
     *
     * @param importance важности последней оценки (имя → [0..1]);
     * @param frozen параметры, замороженные на 3 поколения (мутацией
     *        не трогаются).
     */
    internal fun mutate(
        strategy: Strategy,
        importance: Map<String, Double>,
        frozen: Set<String>,
    ): Strategy {
        val candidates = mutatableCandidates()
        if (candidates.isEmpty()) return strategy
        repeat(MUTATE_TRIES) {
            var current = strategy
            var applied = false
            val used = HashSet<String>() // 1–2 РАЗНЫХ параметра (master-promt §5)
            var k = 1 + random.nextInt(2)
            while (k-- > 0) {
                val spec = pickParam(
                    candidates.filter { it.name !in used }, importance, frozen,
                ) ?: break
                val next = mutateOne(current, spec)
                used.add(spec.name)
                if (next !== current) applied = true
                current = next
            }
            if (applied && engine.validate(current) is ValidationResult.Valid) return current
            // Невалидно/не применилось — новая попытка (до 3).
        }
        return strategy
    }

    /**
     * Выбор параметра мутации: вес = importance с полом [IMPORTANCE_FLOOR];
     * [frozen] — вес 0 (исключены, §6). null — применимых кандидатов нет.
     */
    private fun pickParam(
        candidates: List<ParamSpec>,
        importance: Map<String, Double>,
        frozen: Set<String>,
    ): ParamSpec? {
        if (candidates.isEmpty()) return null
        val weights = candidates.map { p ->
            if (p.name in frozen) 0.0 else max(importance[p.name] ?: 0.0, IMPORTANCE_FLOOR)
        }
        val total = weights.sum()
        if (total <= 0.0) return null
        var pick = random.nextDouble() * total
        for (i in candidates.indices) {
            pick -= weights[i]
            if (pick <= 0.0) return candidates[i]
        }
        return candidates.last()
    }

    /**
     * Мутация одного параметра: операция зависит от присутствия в
     * стратегии. Отсутствует → добавить (если нет партнёра mutual_
     * exclusions — иначе получилось бы Invalid); присутствует →
     * {multi: добавить вхождение 0.2 / изменить 0.65 / удалить 0.15;
     * скаляр: изменить 0.85 / удалить 0.15}. auto — структурная мутация
     * групп ([mutateAuto]).
     */
    private fun mutateOne(strategy: Strategy, spec: ParamSpec): Strategy {
        if (spec.name == AUTO_NAME) return mutateAuto(strategy)
        val locs = entriesOf(strategy, spec.name)
        val excluded = exclusionBlockers(spec.name, strategy)
        if (locs.isEmpty()) {
            return if (excluded) strategy else addEntry(strategy, spec)
        }
        val r = random.nextDouble()
        return when {
            spec.multi && !excluded && r < 0.2 -> addEntry(strategy, spec)
            r < 0.7 -> modifyValue(strategy, spec, locs[random.nextInt(locs.size)])
            r < 0.85 -> removeEntry(strategy, locs[random.nextInt(locs.size)])
            else ->
                if (spec.multi && !excluded) addEntry(strategy, spec)
                else modifyValue(strategy, spec, locs[random.nextInt(locs.size)])
        }
    }

    /** Изменить значение одного вхождения (resample — практичные диапазоны). */
    private fun modifyValue(strategy: Strategy, spec: ParamSpec, loc: Loc): Strategy {
        val newValue = sampler.sampleValue(spec)
        val globals = if (loc.container == null) {
            strategy.globals.mapIndexed { i, e ->
                if (i == loc.index) ParamEntry(spec.name, newValue) else e
            }
        } else strategy.globals
        val groups = strategy.groups.mapIndexed { gi, g ->
            if (gi == loc.container) {
                g.copy(
                    entries = g.entries.mapIndexed { i, e ->
                        if (i == loc.index) ParamEntry(spec.name, newValue) else e
                    },
                )
            } else g
        }
        return Strategy(groups, globals)
    }

    /** Удалить одно вхождение (multi — элемент parts[]; скаляр — всюду одно). */
    private fun removeEntry(strategy: Strategy, loc: Loc): Strategy {
        val globals = if (loc.container == null) {
            strategy.globals.filterIndexed { i, _ -> i != loc.index }
        } else strategy.globals
        val groups = strategy.groups.mapIndexed { gi, g ->
            if (gi == loc.container) {
                g.copy(entries = g.entries.filterIndexed { i, _ -> i != loc.index })
            } else g
        }
        return Strategy(groups, globals)
    }

    /** Добавить вхождение: group-scope — случайная группа; global — глобал. */
    private fun addEntry(strategy: Strategy, spec: ParamSpec): Strategy {
        val entry = ParamEntry(spec.name, sampler.sampleValue(spec))
        return if (spec.scope == Scope.GROUP) {
            if (strategy.groups.isEmpty()) return strategy
            val gi = random.nextInt(strategy.groups.size)
            Strategy(
                groups = strategy.groups.mapIndexed { i, g ->
                    if (i == gi) g.copy(entries = g.entries + entry) else g
                },
                globals = strategy.globals,
            )
        } else {
            Strategy(groups = strategy.groups, globals = strategy.globals + entry)
        }
    }

    /**
     * Мутация auto (границы групп): изменить профиль случайной группы с
     * профилем (0.5) / удалить случайную не-базовую группу со её
     * вхождениями (0.25) / открыть новую группу (0.25).
     */
    private fun mutateAuto(strategy: Strategy): Strategy {
        val autoSpec = sampler.spec.byName[AUTO_NAME] ?: return strategy
        val withProfile = strategy.groups.withIndex().filter { it.value.autoProfile != null }
        val r = random.nextDouble()
        return when {
            withProfile.isNotEmpty() && r < 0.5 -> {
                val gi = withProfile[random.nextInt(withProfile.size)].index
                val raw = (sampler.sampleValue(autoSpec) as? ParamValue.PatternValue)?.raw
                    ?: return strategy
                strategy.copy(
                    groups = strategy.groups.mapIndexed { i, g ->
                        if (i == gi) g.copy(autoProfile = ParamValue.PatternValue(raw)) else g
                    },
                )
            }
            strategy.groups.size > 1 && r < 0.75 -> {
                val gi = 1 + random.nextInt(strategy.groups.size - 1)
                strategy.copy(groups = strategy.groups.filterIndexed { i, _ -> i != gi })
            }
            else -> {
                val raw = (sampler.sampleValue(autoSpec) as? ParamValue.PatternValue)?.raw
                    ?: return strategy
                strategy.copy(
                    groups = strategy.groups +
                        DesyncGroup(ParamValue.PatternValue(raw), emptyList()),
                )
            }
        }
    }

    // ------------------------------------------------------ crossover

    /**
     * Кроссовер (master-promt §5): top-half родители, per-параметр 0.5.
     * Скелет (число групп + профили -A) — случайный родитель; для КАЖДОГО
     * имени параметра (глобалы и групповые, кроме auto) — монетка: ВСЕ
     * вхождения имени берутся от родителя A или B (вхождения multi
     * сохраняют порядок parts[] родителя-источника). Валидация — до
     * [MUTATE_TRIES] попыток; неудача → null (вызывающий код берёт копию
     * родителя — он валиден по построению).
     */
    internal fun crossover(a: Strategy, b: Strategy): Strategy? {
        repeat(MUTATE_TRIES) {
            val child = assembleChild(a, b)
            if (child != null && engine.validate(child) is ValidationResult.Valid) return child
        }
        return null
    }

    /** Сборка потомка per-параметр (см. [crossover]); null — пустой скелет. */
    private fun assembleChild(a: Strategy, b: Strategy): Strategy? {
        val skeleton = if (random.nextBoolean()) a else b
        if (skeleton.groups.isEmpty()) return null

        // Глобалы: per-имя монетка → все вхождения имени от A или B
        // (имя есть только у одного → от него).
        val globalNames = LinkedHashSet<String>()
        a.globals.forEach { globalNames.add(it.name) }
        b.globals.forEach { globalNames.add(it.name) }
        val childGlobals = ArrayList<ParamEntry>()
        for (name in globalNames) {
            val source = pickSource(a, b) { s -> s.globals.any { it.name == name } }
            childGlobals.addAll(source.globals.filter { it.name == name })
        }

        // Групповые имена: объединение по обоим родителям (кроме auto —
        // профили приносит скелет).
        val groupNames = LinkedHashSet<String>()
        (a.groups + b.groups).forEach { g -> g.entries.forEach { groupNames.add(it.name) } }
        groupNames.remove(AUTO_NAME)

        val childEntries = List(skeleton.groups.size) { mutableListOf<ParamEntry>() }
        for (name in groupNames) {
            val source = pickSource(a, b) { s ->
                s.groups.any { g -> g.entries.any { it.name == name } }
            }
            source.groups.forEachIndexed { gi, g ->
                g.entries.filter { it.name == name }.forEach { entry ->
                    val target = minOf(gi, childEntries.size - 1)
                    childEntries[target].add(entry)
                }
            }
        }
        return Strategy(
            groups = skeleton.groups.mapIndexed { gi, g ->
                DesyncGroup(g.autoProfile, childEntries[gi])
            },
            globals = childGlobals,
        )
    }

    /** Родитель, у которого есть имя (монетка 0.5 при наличии у обоих). */
    private inline fun pickSource(
        a: Strategy,
        b: Strategy,
        has: (Strategy) -> Boolean,
    ): Strategy {
        val inA = has(a)
        val inB = has(b)
        return when {
            inA && inB -> if (random.nextBoolean()) a else b
            inA -> a
            else -> b
        }
    }

    // --------------------------------------------------- вспомогательные

    /**
     * Кандидаты мутации: сэмплируемые параметры (weight > 0, не server —
     * пространство поиска совпадает с пространством сэмплирования), авто
     * — последним (структурная мутация групп).
     */
    private fun mutatableCandidates(): List<ParamSpec> =
        sampler.spec.parameters.filter {
            it.samplingWeight > 0.0 && it.scope != Scope.SERVER && it.name != AUTO_NAME
        } + listOfNotNull(sampler.spec.byName[AUTO_NAME]?.takeIf { it.samplingWeight > 0.0 })

    /**
     * Место вхождения: [container] null = глобал, иначе индекс группы;
     * [index] — позиция вхождения в списке контейнера.
     */
    private class Loc(val container: Int?, val index: Int)

    /** Все вхождения параметра: (глобалы + группы) списком позиций. */
    private fun entriesOf(strategy: Strategy, name: String): List<Loc> {
        val out = ArrayList<Loc>()
        strategy.globals.forEachIndexed { i, e -> if (e.name == name) out.add(Loc(null, i)) }
        strategy.groups.forEachIndexed { gi, g ->
            g.entries.forEachIndexed { i, e -> if (e.name == name) out.add(Loc(gi, i)) }
        }
        return out
    }

    /**
     * Блокировка добавления парами mutual_exclusions: если хоть один
     * партнёр имени уже в стратегии — добавление даст Invalid (движок).
     */
    private fun exclusionBlockers(name: String, strategy: Strategy): Boolean {
        val present = HashSet<String>()
        strategy.globals.forEach { present.add(it.name) }
        strategy.groups.forEach { g -> g.entries.forEach { present.add(it.name) } }
        return engine.rules.mutualExclusions.any { pair ->
            val (x, y) = pair
            (x == name && y in present) || (y == name && x in present)
        }
    }

    /** Выбор родителя: равномерно из верхней половины (KDoc класса). */
    private fun pickParent(topHalf: List<Individual>): Individual? =
        if (topHalf.isEmpty()) null else topHalf[random.nextInt(topHalf.size)]

    private fun List<Individual>.best(): Individual =
        maxByOrNull { it.fitness } ?: error("пустая популяция")

    private companion object {
        const val AUTO_NAME = "auto"

        /** Попытки посева на уникальность и попытки мутации/кроссовера. */
        const val SEED_TRIES = 3
        const val MUTATE_TRIES = 3

        /**
         * Попытки X2-оценки одного кандидата (P4, этап 12): 1 повтор для
         * разовых сбоев движка (ENGINE_ERROR/TIMEOUT); PARSE_ERROR и
         * BUDGET_STOP не повторяются.
         */
        const val X2_EVALUATION_ATTEMPTS = 2

        /** Задержка перед повтором неудавшегося X2-прогона, мс. */
        const val X2_RETRY_DELAY_MS = 300L

        /** Минимум новых оценок поколения для проверки доли ошибок (этап 12). */
        const val MIN_EVALUATED_FOR_THRESHOLD = 4

        /** Порог ошибок ПОДРЯД до fail-fast остановки (этап 12). */
        const val CONSECUTIVE_ERROR_LIMIT = 4

        /** Маркер «не оценена» (элита/выжившие несут fitness ≥ 0). */
        const val NOT_EVALUATED = -1f
    }
}

/**
 * Состояние ОДНОЙ сессии поиска («в памяти сессии», нюансы п. 12):
 * выборка важностей, счётчики, последние важности/заморозки.
 */
private class SessionState(
    val config: SearchConfig,
    val fingerprint: String,
    val profileHash: String,
    val estimator: ParameterImportanceEstimator,
    val fitnessConfig: FitnessCalculator.FitnessConfig,
) {
    /** Момент создания состояния (для durationMs в SearchResult). */
    val startedAt = System.currentTimeMillis()

    var generationsDone = 0
    var x2Runs = 0
    var cacheHits = 0

    // --- статистика/прогресс оценок (P4, этап 12)
    var errorCount = 0
    var lastError: String? = null
    var consecutiveErrors = 0
    var evaluatedTotal = 0
    var evaluatedInGeneration = 0
    var currentGeneration = 0
    var currentPopulationSize = 0
    val statusCounts = mutableMapOf<EvaluationStatus, Int>()

    /** Учёт статуса: счётчики ошибок, подряд, последняя ошибка. */
    fun noteStatus(status: EvaluationStatus, error: String?) {
        statusCounts[status] = (statusCounts[status] ?: 0) + 1
        if (status == EvaluationStatus.OK || status == EvaluationStatus.FROM_CACHE) {
            consecutiveErrors = 0
        } else {
            errorCount++
            consecutiveErrors++
            if (error != null) lastError = error
        }
    }

    /** Уникальные cli, уже вошедшие в выборку (дедуп — п. 12). */
    val sampledClis = HashSet<String>()

    /**
     * Оценённые особи сессии по каноническому CLI (P2, этап 10): повторный
     * CLI НЕ вызывает runner повторно (ни в одном поколении) — результат
     * (включая кэш-попадания и нулевые оценки ошибок) переиспользуется.
     */
    val evaluatedByCli = HashMap<String, Individual>()

    /** Накопленная выборка (фичи + fitness) для оценщика. */
    val samples = ArrayList<ParameterImportanceEstimator.Sample>()

    /** Последний отчёт важностей (пусто, если n < 2). */
    var lastImportance: Map<String, Double> = emptyMap()
    var lastLowConfidence = true

    /** Трекер заморозки (importance < 0.05 — 3 поколения подряд, §6). */
    val frozenTracker = FrozenTracker()

    /** Последняя оценённая популяция — итог SearchResult.top. */
    var lastPopulation: List<Individual> = emptyList()

    /** Параметры, замороженные на 3 поколения подряд (§6). */
    fun frozen(): Set<String> = frozenTracker.frozen()

    fun result(reason: TerminationReason): SearchResult {
        // P2 (этап 10): top БЕЗ повторяющихся CLI, отсортирован; best —
        // первая (лучшая) уникальная особь, top и best согласованы.
        val top = lastPopulation
            .filter { it.cli.isNotEmpty() }
            .distinctBy { it.cli }
            .sortedByDescending { it.fitness }
        return SearchResult(
            best = top.firstOrNull(),
            top = top,
            generations = generationsDone,
            reason = reason,
            importance = lastImportance,
            importanceLowConfidence = lastLowConfidence,
            frozen = frozen(),
            x2Runs = x2Runs,
            cacheHits = cacheHits,
            errorCount = errorCount,
            durationMs = System.currentTimeMillis() - startedAt,
            statusCounts = statusCounts.toMap(),
            lastError = lastError,
        )
    }
}
