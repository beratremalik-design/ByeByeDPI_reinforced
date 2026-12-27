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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
 * между поколениями; CancellationException ЛОВИТСЯ и возвращает
 * [SearchResult] с reason=CANCELLED и накопленным топом (master-promt
 * §5: «возвращает cancelled=true с накопленным»; без исключений в UI).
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
    private val random: Random = Random(SecureRandom().nextLong()),
) {

    /**
     * Поиск (одна сессия генерации). Отмена — через отмену корутины
     * вызова; возвращает накопленный результат (reason=CANCELLED).
     *
     * @param config конфигурация (границы — см. [SearchConfig]);
     * @param networkFingerprint отпечаток сети (Шаг 4) — политика кэша.
     */
    suspend fun search(config: SearchConfig, networkFingerprint: String): SearchResult {
        val state = SessionState(
            config = config,
            fingerprint = networkFingerprint,
            estimator = ParameterImportanceEstimator(space.spec),
            fitnessConfig = fitnessConfig,
        )
        return try {
            runSearch(state)
        } catch (e: CancellationException) {
            // Отмена — НОРМАЛЬНЫЙ сценарий (нюансы п. 13): вернуть
            // накопленное, не пробрасывать в UI (master-promt §5/§9).
            log("поиск отменён после ${state.generationsDone} поколений (x2Runs=${state.x2Runs})")
            state.result(TerminationReason.CANCELLED)
        }
    }

    private suspend fun runSearch(state: SessionState): SearchResult {
        val config = state.config

        // --- SEEDING: валидные seed'ы (дедуп по CLI, порядок списка) +
        //     sampleWeighted до populationSize.
        val seeded = seed(config).map { Individual(it, cli = "", fitness = NOT_EVALUATED) }
        // --- EVALUATION поколения 0 (посевная популяция).
        var population = evaluate(seeded, state)
        state.generationsDone = 0
        updateImportance(population, state)
        onGeneration?.onGeneration(
            0, population.best(), state.lastImportance, state.lastLowConfidence,
        )
        if (population.best().fitness >= config.targetFitness) {
            return state.result(TerminationReason.TARGET_REACHED)
        }

        for (generation in 1..config.generations) {
            if (!currentCoroutineContext().isActive) {
                return state.result(TerminationReason.CANCELLED)
            }

            // --- SELECTION: сортировка; элита; родители — верхняя половина.
            val sorted = population.sortedByDescending { it.fitness }
            val elites = sorted.take(config.elitism)
            val topHalf = sorted.take(max(config.elitism, config.populationSize / 2))

            // --- MUTATION: доля слотов поколения; вес параметра = importance.
            val slots = config.populationSize - elites.size
            val nMutants = (config.mutationRate * slots).roundToInt()
            val mutants = ArrayList<Individual>(nMutants)
            repeat(nMutants) {
                val parent = pickParent(topHalf) ?: return@repeat
                val child = mutate(parent.strategy, state.lastImportance, state.frozen())
                mutants += Individual(child, cli = "", fitness = NOT_EVALUATED)
            }

            // --- CROSSOVER: доля слотов поколения; top-half родители.
            val nChildren = (config.crossoverRate * slots).roundToInt()
            val children = ArrayList<Individual>(nChildren)
            repeat(nChildren) {
                val a = pickParent(topHalf) ?: return@repeat
                val b = pickParent(topHalf.filter { it !== a }) ?: return@repeat
                val child = crossover(a.strategy, b.strategy) ?: a.strategy
                children += Individual(child, cli = "", fitness = NOT_EVALUATED)
            }

            // --- Выжившие: верхняя половина без изменений (заполнение
            //     остатка слотов; fitness перенесён — переоценки нет).
            //     СЛУЧАЙНЫЙ выбор из верхней половины (а не первые по рангу):
            //     детерминированное заполнение выживших теряет особи хвоста
            //     topHalf каждый раз — генетический материал ранга
            //     populationSize/2 (носители редких ценных признаков)
            //     вымирал бы после первого поколения (проверено
            //     диагностикой S5 — поиск стагнировал на посевном best).
            val next = ArrayList<Individual>(config.populationSize)
            next.addAll(elites)
            next.addAll(mutants)
            next.addAll(children)
            while (next.size < config.populationSize && topHalf.isNotEmpty()) {
                next.add(topHalf[random.nextInt(topHalf.size)])
            }

            population = evaluate(next.take(config.populationSize), state)
            state.generationsDone = generation
            updateImportance(population, state)
            onGeneration?.onGeneration(
                generation, population.best(), state.lastImportance, state.lastLowConfidence,
            )

            // --- TERMINATION: target / отмена (поколения — выход из цикла).
            if (population.best().fitness >= config.targetFitness) {
                return state.result(TerminationReason.TARGET_REACHED)
            }
        }
        return state.result(TerminationReason.GENERATIONS_DONE)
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
    ): List<Individual> = coroutineScope {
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
        result.addAll(deferred.awaitAll())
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
        val hit = cache?.get(cli, state.fingerprint)
        if (hit != null) {
            state.cacheHits++
            registerSample(cli, individual.strategy, hit.fitness, state)
            return Individual(individual.strategy, cli, hit.fitness, fromCache = true)
        }
        if (!currentCoroutineContext().isActive) throw CancellationException("отмена перед X2")
        val outcome = try {
            withContext(Dispatchers.IO) { runner.run(cli) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Ошибка фасада/прогона — fitness 0.0, не прерывать (нюансы п. 0.4).
            log("X2 ошибка (${e.javaClass.simpleName}): ${e.message ?: ""}")
            null
        }
        state.x2Runs++
        val fitness = outcome
            ?.let { FitnessCalculator.calculate(it.result, state.fitnessConfig) }
            ?: 0f
        if (outcome != null) {
            // Ошибка кэша → put=false → поиск продолжается без записи (§9).
            cache?.put(cli, outcome.result, fitness, state.fingerprint, outcome.x2TestId)
        }
        registerSample(cli, individual.strategy, fitness, state)
        return Individual(individual.strategy, cli, fitness)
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
    val estimator: ParameterImportanceEstimator,
    val fitnessConfig: FitnessCalculator.FitnessConfig,
) {
    var generationsDone = 0
    var x2Runs = 0
    var cacheHits = 0

    /** Уникальные cli, уже вошедшие в выборку (дедуп — п. 12). */
    val sampledClis = HashSet<String>()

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
        val top = lastPopulation.sortedByDescending { it.fitness }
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
        )
    }
}
