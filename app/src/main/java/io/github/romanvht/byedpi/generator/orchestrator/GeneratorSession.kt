package io.github.romanvht.byedpi.generator.orchestrator

import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.search.CheckpointListener
import io.github.romanvht.byedpi.generator.search.CheckpointSnapshot
import io.github.romanvht.byedpi.generator.search.EvolutionarySearch
import io.github.romanvht.byedpi.generator.search.Individual
import io.github.romanvht.byedpi.generator.search.GenerationListener
import io.github.romanvht.byedpi.generator.search.ResumeState
import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.search.X2Runner
import io.github.romanvht.byedpi.generator.sampler.StrategySampler
import io.github.romanvht.byedpi.generator.session.CheckpointIndividual
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpointStore
import io.github.romanvht.byedpi.generator.session.SessionCheckpoints
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Random
import kotlin.coroutines.cancellation.CancellationException

/**
 * Входы сессии генерации, собранные ВНЕ сессии (Android-слой
 * [GeneratorOrchestrator] читает префы/ассеты/кэш/сеть; JVM-тесты
 * собирают входы руками над ассет-копиями — паттерн TestSupport).
 * Сама сессия — чистый JVM-код: Context не используется.
 *
 * @param space пространство параметров (Шаг 1; ассеты или ParamSpaceLoader.parse);
 * @param engine движок валидации (Шаг 2);
 * @param cache кэш оценок (Шаг 4) или null — без кэша;
 * @param runner фасад X2-прогона (мок в тестах; реальный —
 *        GeneratorOrchestrator поверх DiagnosticsEngine);
 * @param fitnessConfig веса fitness из префов byedpi_gen_* (S3: чтение — Шаг 6);
 * @param networkFingerprint отпечаток сети сессии (NetworkFingerprint.current);
 * @param packCommands строки пака S №1..№22 (производственный порядок
 *        автоподбора, лидеры первыми). Строки приходят ГОТОВЫМИ: Android-слой
 *        передаёт DefaultStrategyPack.PACK (decode блоба), JVM-тесты —
 *        TestSupport.packS22 (java.util.Base64 + xorMask, вопрос №2 S1) —
 *        ядро сессии не касается android.util.Base64;
 * @param ownListCommands строки ВКЛЮЧЕННЫХ записей OwnList (чтение префов —
 *        Android-слой: OwnList.effectiveCommands; в сессию приходит уже текст);
 * @param log приёмник логов (Log недоступен в JVM-тестах — инъекция, как в S4/S5).
 * @param checkpoints хранилище чекпоинтов (K5b, этап 8; null — без чекпоинтов);
 * @param resumeCheckpoint чекпоинт для возобновления (K5b; null — новая
 *        сессия; несовместимый — игнорируется с логом).
 */
internal data class SessionInputs(
    val space: StrategyParamSpace,
    val engine: StrategyConstraintEngine,
    val cache: StrategyCache?,
    val runner: X2Runner,
    val fitnessConfig: FitnessCalculator.FitnessConfig,
    val networkFingerprint: String,
    val packCommands: List<String>,
    val ownListCommands: List<String>,
    val log: (String) -> Unit = {},
    val checkpoints: SessionCheckpoints? = null,
    val resumeCheckpoint: SessionCheckpoint? = null,
    /** Профиль тестирования (P1, этап 9; BenchmarkProfile.computeHash). */
    val profileHash: String = "",
    /**
     * Порог доверия кэша для сидов (P2, этап 10): записи кэша с fitness
     * строго больше попадают в стартовую популяцию как доверенные сиды.
     * Читается Android-слоем из префов; default — порог кэша
     * (StrategyCache.DEFAULT_MIN_FITNESS).
     */
    val cacheTrustThreshold: Float =
        io.github.romanvht.byedpi.generator.cache.StrategyCache.DEFAULT_MIN_FITNESS,
    /**
     * Провайдер АКТУАЛЬНОГО отпечатка сети (P2, этап 15): вызывается
     * поиском перед каждым поколением; несовпадение с [networkFingerprint]
     * → NETWORK_CHANGED. Android-слой подставляет NetworkFingerprint.current;
     * null — проверка выключена (JVM-тесты).
     */
    val fingerprintProvider: (() -> String)? = null,
)

/**
 * Ядро сессии генерации (Шаг 6, master-promt_v2 «АРХИТЕКТУРА» §7):
 * сборка конфигурации и сидов → EvolutionarySearch (Шаг 5) → трансляция
 * прогресса в [GenerationEvent] → итог [GenerationOutcome].
 *
 * Flow-контракт: [generationFlow] — COLD flow (каждый сбор — новая
 * сессия: свежие сиды истории, свежий seed случайности; состояние сессии
 * только локальное — повторный запуск после отмены работает, нюансы
 * п. 13). Прямой suspend-вариант — [runGenerationSession].
 *
 * ОТМЕНА (нюансы п. 9/13): через отмену собирающей корутины.
 * EvolutionarySearch.search ЛОВИТ CancellationException и возвращает
 * SearchResult(reason=CANCELLED) с накопленным топом — сессия переводит
 * его в [GenerationOutcome.Cancelled]; исключение НЕ пробрасывается в UI
 * повторно. CancellationException, брошенное САМИМ колбэком событий
 * (emit в отмененный коллектор Flow), пробрасывается — корутина
 * собирающего job'а завершается как отмененная (нормальный сценарий UI).
 *
 * ПОЛИТИКА ОШИБОК (§9): ошибки шагов обрабатываются ВНУТРИ поиска
 * (X2-сбой → fitness 0.0; кэш → fallback; валидация → пропуск). Сюда
 * попадает только фатальное: нарушение границ [GenerationParams]
 * (require'ы SearchConfig), неожиданное исключение инфраструктуры —
 * итог [GenerationOutcome.Error] + событие Error, БЕЗ исключения наружу.
 */
internal suspend fun runGenerationSession(
    inputs: SessionInputs,
    params: GenerationParams,
    randomSeed: Long,
    onEvent: (GenerationEvent) -> Unit,
    resume: SessionCheckpoint? = null,
    checkpoints: SessionCheckpoints? = null,
): GenerationOutcome {
    // --- сиды: пак S №1..№22 + OwnList + история кэша (порядок фиксирован).
    val seeds = buildSeeds(inputs)

    // --- конфигурация поиска (require-границы §5; нарушение — Error, §9).
    val config: SearchConfig = try {
        SearchConfig(
            populationSize = params.populationSize,
            generations = params.generations,
            mutationRate = params.mutationRate,
            crossoverRate = params.crossoverRate,
            elitism = params.elitism,
            targetFitness = params.targetFitness,
            concurrency = params.concurrency,
            seedStrategies = seeds,
        )
    } catch (e: IllegalArgumentException) {
        val msg = "конфигурация генерации вне границ master-promt §5: ${e.message}"
        inputs.log(msg)
        return finishError(inputs, onEvent, msg, e)
    }

    // --- Started: после сборки конфигурации, до invalidateStale и X2.
    val cacheEntries = inputs.cache?.all()?.size ?: 0
    onEvent(
        GenerationEvent.Started(
            populationSize = config.populationSize,
            generations = config.generations,
            targetFitness = config.targetFitness,
            seedsSupplied = seeds.size,
            cacheEntries = cacheEntries,
            networkFingerprint = inputs.networkFingerprint,
        ),
    )

    return try {
        // --- инвалидация кэша при старте (решение S4: обязанность Шага 6).
        //     Никогда не бросает; результат — только в лог (сессию не
        //     останавливает: «ошибка кэша → fallback на X2-прогон», §9).
        inputs.cache?.invalidateStale(inputs.networkFingerprint)
            ?.let { inputs.log("invalidateStale: помечено stale записей: $it") }

        // --- мост прогресса поиска → события Flow (§7).
        var bestSoFar = -1f
        val listener = GenerationListener { generation, best, importance, lowConfidence ->
            onEvent(
                GenerationEvent.GenerationCompleted(
                    generation = generation,
                    bestFitness = best.fitness,
                    bestCli = best.cli,
                    importance = importance,
                    importanceLowConfidence = lowConfidence,
                ),
            )
            if (best.fitness > bestSoFar) {
                bestSoFar = best.fitness
                onEvent(
                    GenerationEvent.StrategyFound(
                        generation = generation,
                        fitness = best.fitness,
                        cli = best.cli,
                        fromCache = best.fromCache,
                    ),
                )
            }
        }

        // --- возобновление (K5b, этап 8): совместимость — схема/отпечаток
        //     сети/профиль/параметры; несовместимый чекпоинт игнорируется
        //     с логом (не смешивать оценки разных условий).
        val resumeState = resume?.let { cp ->
            if (SessionCheckpointStore.isCompatible(cp, inputs.networkFingerprint, inputs.profileHash, params)) {
                buildResumeState(cp, inputs)
            } else {
                inputs.log("чекпоинт несовместим (сеть/профиль/параметры) — сессия с нуля")
                null
            }
        }

        // --- seed случайности: новая сессия — randomSeed; возобновление —
        //     выведенный из (seed чекпоинта, поколение) детерминированный
        //     seed продолжения (KDoc ResumeState, этап 8).
        val effectiveSeed = resumeState?.seedDerived ?: randomSeed
        val sessionStartMs = System.currentTimeMillis()

        // --- поиск (Шаг 5): один seed случайности на сессию — сэмплер и
        //     поиск получают одинаковый Random(seed), паттерн тестов S5.
        val search = EvolutionarySearch(
            space = inputs.space,
            engine = inputs.engine,
            sampler = StrategySampler(inputs.space, inputs.engine, Random(effectiveSeed)),
            runner = inputs.runner,
            cache = inputs.cache,
            fitnessConfig = inputs.fitnessConfig,
            log = inputs.log,
            onGeneration = listener,
            // P4 (этап 12): мост прогресса оценок → GenerationEvent.Progress.
            onProgress = { snap ->
                onEvent(
                    GenerationEvent.Progress(
                        generation = snap.generation,
                        evaluatedInGeneration = snap.evaluatedInGeneration,
                        totalInGeneration = snap.totalInGeneration,
                        evaluatedTotal = snap.evaluatedTotal,
                        cacheHits = snap.cacheHits,
                        x2Runs = snap.x2Runs,
                        errorCount = snap.errorCount,
                        bestFitness = snap.bestFitness,
                        elapsedMs = System.currentTimeMillis() - sessionStartMs,
                    ),
                )
            },
            // P2 (этап 15): актуальный отпечаток сети перед каждым
            // поколением — при смене сети сессия останавливается с
            // NETWORK_CHANGED (оценки не смешиваются). Провайдер внедряется
            // Android-слоем (ядро сессии — чистый JVM).
            fingerprintProvider = inputs.fingerprintProvider,
            onCheckpoint = checkpoints?.let { sink ->
                CheckpointListener { snapshot ->
                    // K5b: чекпоинт после КАЖДОГО завершённого поколения.
                    sink.save(buildCheckpoint(snapshot, params, inputs, randomSeed))
                }
            },
            random = Random(effectiveSeed),
        )
        // search ЛОВИТ CancellationException сам → reason=CANCELLED с
        // накопленным топом (мастер-промт §5, нюансы п. 13).
        val result: SearchResult = search.search(config, inputs.networkFingerprint, resumeState, inputs.profileHash)
        // Терминальное событие — из самого ядра сессии: поток событий
        // suspend-пути и Flow-пути ИДЕНТИЧЕН (Started..терминал).
        return when (result.reason) {
            TerminationReason.CANCELLED -> {
                // Чекпоинт СОХРАНЯЕТСЯ (последнее завершённое поколение) —
                // сессию можно продолжить (K5b, этап 8).
                onEvent(GenerationEvent.Cancelled(result))
                GenerationOutcome.Cancelled(result)
            }
            TerminationReason.NETWORK_CHANGED -> {
                // P2 (этап 15): смена сети — понятная ошибка с накопленным
                // топом; чекпоинт сохраняется, но возобновление потребует
                // переоценки (fingerprint не совпадёт — isCompatible false).
                val msg = "Сеть изменилась в ходе генерации — сессия остановлена. " +
                    "Накопленный результат сохранён; запустите генерацию заново на новой сети"
                inputs.log(msg)
                onEvent(GenerationEvent.Error(msg, null, result))
                GenerationOutcome.Error(msg, null, result)
            }
            TerminationReason.ERROR_THRESHOLD -> {
                // P4 (этап 12): массовые ошибки X2 — понятная ошибка с
                // накопленным результатом (не «успешные нули»).
                val msg = buildString {
                    append("Сессия прервана: слишком много ошибок X2 — ")
                    append(result.errorCount).append(" из ").append(result.x2Runs)
                    append(" прогонов не удались")
                    result.lastError?.let { append(". Последняя: ").append(it) }
                    append(". Накопленный результат сохранён")
                }
                inputs.log(msg)
                onEvent(GenerationEvent.Error(msg, null, result))
                GenerationOutcome.Error(msg, null, result)
            }
            TerminationReason.BUDGET_STOPPED -> {
                // K3/K4 (этап 4): отказ скан-бюджета — НЕ «Остановлено»
                // (не Cancelled): понятная ошибка с накопленным (partial)
                // результатом; UI покажет топ и возможность закрепить.
                // Чекпоинт сохраняется для продолжения.
                val msg = BUDGET_STOPPED_MESSAGE
                inputs.log(msg)
                onEvent(GenerationEvent.Error(msg, null, result))
                GenerationOutcome.Error(msg, null, result)
            }
            else -> {
                // Штатное завершение — чекпоинт больше не нужен (K5b).
                checkpoints?.delete()
                onEvent(GenerationEvent.Completed(result))
                GenerationOutcome.Completed(result)
            }
        }
    } catch (e: CancellationException) {
        // Отмена, пришедшая ИЗВНЕ через колбэк событий (emit в отмененный
        // коллектор Flow): корутина вызывающего уже отменена — исключение
        // пробрасывается, job завершается как отмененный. EvolutionarySearch
        // сам ловит СВОИ отмены и возвращает результат — сюда они не доходят.
        throw e
    } catch (e: Exception) {
        val msg = "сессия генерации прервана ошибкой: ${e.javaClass.simpleName}: ${e.message}"
        inputs.log(msg)
        finishError(inputs, onEvent, msg, e)
    }
}

/**
 * Чекпоинт из снимка поиска (K5b, этап 8): params/отпечаток/seed — из
 * контекста сессии; createdAt = updatedAt (однофайловое хранилище,
 * дата создания уточняется при первом сохранении).
 */
private fun buildCheckpoint(
    snapshot: CheckpointSnapshot,
    params: GenerationParams,
    inputs: SessionInputs,
    sessionSeed: Long,
): SessionCheckpoint = SessionCheckpoint(
    createdAt = System.currentTimeMillis(),
    updatedAt = System.currentTimeMillis(),
    params = params,
    networkFingerprint = inputs.networkFingerprint,
    profileHash = inputs.profileHash,
    randomSeed = sessionSeed,
    generation = snapshot.generation,
    population = snapshot.population
        .filter { it.cli.isNotEmpty() }
        .map { CheckpointIndividual(it.cli, it.fitness, it.fromCache) },
    importance = snapshot.importance,
    importanceLowConfidence = snapshot.importanceLowConfidence,
    frozen = snapshot.frozen,
    x2Runs = snapshot.x2Runs,
    cacheHits = snapshot.cacheHits,
)

/**
 * ResumeState из чекпоинта (K5b, этап 8): стратегии восстанавливаются
 * из CLI через fromCli (битая строка → особь пропускается с логом);
 * seed продолжения — randomSeed + завершённое поколение.
 */
private fun buildResumeState(
    checkpoint: SessionCheckpoint,
    inputs: SessionInputs,
): ResumeState {
    val population = checkpoint.population.mapNotNull { pi ->
        try {
            inputs.space.fromCli(pi.cli)?.let { strategy ->
                Individual(strategy = strategy, cli = pi.cli, fitness = pi.fitness, fromCache = pi.fromCache)
            }
        } catch (e: Exception) {
            inputs.log("чекпоинт: особь пропущена (${e.javaClass.simpleName})")
            null
        }
    }
    return ResumeState(
        seedDerived = checkpoint.randomSeed + checkpoint.generation,
        completedGeneration = checkpoint.generation,
        population = population,
        importance = checkpoint.importance,
        importanceLowConfidence = checkpoint.importanceLowConfidence,
        frozen = checkpoint.frozen,
        x2Runs = checkpoint.x2Runs,
        cacheHits = checkpoint.cacheHits,
    )
}

/**
 * COLD flow генерации (§7): каждый сбор — новая сессия (свежий
 * randomSeed, пересборка сидов внутри [runGenerationSession]; события —
 * тот же поток, что и в suspend-варианте). Отмена — отмена собирающей
 * корутины; ресурсы освобождаются совместной отменой X2-прогонов
 * (Sem/Semaphore + Dispatchers.IO поиска) и фасадом X2 — ≤ 2 с
 * (нюансы п. 9/13; проверка — тесты Шага 6).
 *
 * Событие [GenerationEvent.Cancelled] доставляется, только если сбор ещё
 * активен (см. KDoc [GenerationEvent]); итог всегда доступен через
 * suspend-вариант [runGenerationSession].
 *
 * МОСТ событий: колбэк сессии — несsuspend `(GenerationEvent) -> Unit`
 * (контракт GenerationListener Шага 5 — «быстрый и неблокирующий»), а
 * emit Flow — suspend. Сессия идёт в ДОЧЕРНЕЙ корутине и пишет события в
 * безграничный канал (trySend не блокирует и не отбрасывает — порядок
 * сохраняется); сборщик читает канал и emit'ит. Отмена коллектора
 * (send/emit бросает CancellationException) отменяет и сессию
 * (структурная конкурентность) — finally гарантирует её ЗАВЕРШЕНИЕ
 * (join ≤ 2 с): без висячих корутин, нюанс 13.
 */
internal fun generationFlow(
    inputs: SessionInputs,
    params: GenerationParams,
    resume: SessionCheckpoint? = null,
    checkpoints: SessionCheckpoints? = null,
): Flow<GenerationEvent> = channelFlow {
    val events = Channel<GenerationEvent>(Channel.UNLIMITED)
    // Терминальное событие уже в потоке (испущено ядром сессии) — при
    // отмененном коллекторе trySend буферизует/фейлит тихо — читателя нет,
    // корутина завершается как отмененная.
    val sessionJob = launch {
        try {
            runGenerationSession(
                inputs, params, SecureRandom().nextLong(),
                { event -> events.trySend(event) },
                resume, checkpoints,
            )
        } finally {
            events.close() // цикл чтения завершится, когда буфер осушен
        }
    }
    try {
        for (event in events) send(event)
    } finally {
        // Отмена коллектора ИЛИ нормальное осушение: если сессия ещё
        // идёт (отмена) — отменить и дождаться завершения ≤ 2 с.
        if (!sessionJob.isCompleted) {
            sessionJob.cancel()
            withTimeoutOrNull(SESSION_CANCEL_GRACE_MS) { sessionJob.join() }
        }
    }
}

/** Гарантия освобождения ресурсов после отмены (нюансы п. 13 — ≤ 2 с). */
private const val SESSION_CANCEL_GRACE_MS = 2_000L

/**
 * Сборка сидов сессии (P2, этап 10 — СБАЛАНСИРОВАННАЯ последовательность).
 *
 * Прежний порядок «пак S (22) → OwnList → кэш» вытеснял OwnList и кэш из
 * стартовой популяции: seed() Шага 5 берёт первые populationSize (12), и
 * все слоты занимал пак S. Теперь три источника ЧЕРЕДУЮТСЯ в порядке
 * [пак S → OwnList → доверенный кэш] с добором остатка пака S — при
 * непустых источниках в первые populationSize слотов попадают
 * представители КАЖДОГО (правило зафиксировано тестом; пак S — не более
 * ~2/3 слотов при пустых других источниках — сами квоты определяются
 * фактической длиной источников).
 *
 * Доверенные кэш-сиды — записи, прошедшие reuse-политику (P1/P2): не
 * stale, networkFingerprint сессии, profileHash сессии, fitness > порога
 * (cacheTrustThreshold) — при оценке такие сиды получают cache hit
 * (fromCache = true) БЕЗ X2. Недоверенные записи кэша в сиды не включаются
 * (оценятся как обычные кандидаты, если их вытянут мутации/сэмплер).
 * cache.all() читается ОДИН раз (снимок — раньше парсился 2–3 раза).
 *
 * Дедуп по каноническому CLI делает ПОСЕВ поиска (Шаг 5) — здесь строки
 * только разбираются: невалидные пропускаются с логом («ошибка валидации
 * → пропуск стратегии», §9); разбор не бросает — битая строка не может
 * остановить генерацию. Строки с {sni} валидны и сидируются: подстановка
 * значения — на X2-прогоне (фасад, паттерн TestService).
 */
internal suspend fun buildSeeds(inputs: SessionInputs): List<Strategy> {
    // --- строки источников (снапшот кэша — ОДИН вызов all()).
    val cacheSnapshot = inputs.cache?.all().orEmpty()
    val trustedCacheClis = cacheSnapshot
        .filter {
            !it.stale &&
                it.networkFingerprint == inputs.networkFingerprint &&
                it.profileHash == inputs.profileHash &&
                it.fitness > inputs.cacheTrustThreshold
        }
        .map { it.cli }

    val pack = ArrayList<Strategy>()
    val own = ArrayList<Strategy>()
    val cache = ArrayList<Strategy>()
    var skipped = 0
    val seen = HashSet<String>()

    fun seed(cli: String, source: String, sink: ArrayList<Strategy>) {
        val clean = cli.trim()
        if (clean.isEmpty()) return
        try {
            val strategy = inputs.space.fromCli(clean)
            if (strategy == null) {
                skipped++
            } else if (seen.add(inputs.space.toCli(strategy))) {
                sink.add(strategy)
            }
        } catch (e: Exception) {
            // Парсер Шага 1 исключений не бросает; страховка — чтобы никакая
            // битая строка истории не остановила сессию (§9).
            skipped++
            inputs.log("seed пропущен ($source): ${e.javaClass.simpleName}")
        }
    }

    // 1) пак S №1..№22 (производственный порядок автоподбора — лидеры
    //    первыми; строки декодированы вызывающим слоем).
    inputs.packCommands.forEach { seed(it, "пак S", pack) }
    // 2) OwnList — включённые записи пользователя (порядок списка).
    inputs.ownListCommands.forEach { seed(it, "OwnList", own) }
    // 3) доверенная история кэша (reuse-политика — см. выше).
    trustedCacheClis.forEach { seed(it, "кэш", cache) }

    // --- ЧЕРЕДОВАНИЕ [пак → OwnList → кэш] + добор остатка пака S.
    val out = ArrayList<Strategy>(pack.size + own.size + cache.size)
    var iPack = 0
    var iOwn = 0
    var iCache = 0
    while (iPack < pack.size || iOwn < own.size || iCache < cache.size) {
        if (iPack < pack.size) out.add(pack[iPack++])
        if (iOwn < own.size) out.add(own[iOwn++])
        if (iCache < cache.size) out.add(cache[iCache++])
    }

    inputs.log(
        "seeds: ${out.size} валидных, $skipped пропущено " +
            "(пак S ${pack.size}, OwnList ${own.size}, " +
            "кэш доверенных ${cache.size}/${cacheSnapshot.size})",
    )
    return out
}

/** Error-итог + событие Error (политика «без исключений в UI», §9). */
private fun finishError(
    inputs: SessionInputs,
    onEvent: (GenerationEvent) -> Unit,
    message: String,
    cause: Throwable?,
    partialResult: SearchResult? = null,
): GenerationOutcome.Error {
    onEvent(GenerationEvent.Error(message, cause, partialResult))
    return GenerationOutcome.Error(message, cause, partialResult)
}

/**
 * Сообщение остановки по скан-бюджету (K3/K4, этап 4): пользовательский
 * текст на русском — сессия завершается Error С partialResult (топ
 * сохраняется), а не Cancelled.
 */
private const val BUDGET_STOPPED_MESSAGE =
    "Генерация остановлена: достигнут лимит диагностических соединений " +
        "(скан-бюджет 1500/час). Накопленный результат сохранён"
