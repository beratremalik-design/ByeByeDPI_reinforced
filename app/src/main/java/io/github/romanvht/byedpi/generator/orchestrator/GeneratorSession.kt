package io.github.romanvht.byedpi.generator.orchestrator

import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.search.EvolutionarySearch
import io.github.romanvht.byedpi.generator.search.GenerationListener
import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.search.SearchResult
import io.github.romanvht.byedpi.generator.search.TerminationReason
import io.github.romanvht.byedpi.generator.search.X2Runner
import io.github.romanvht.byedpi.generator.sampler.StrategySampler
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

        // --- поиск (Шаг 5): один seed случайности на сессию — сэмплер и
        //     поиск получают одинаковый Random(seed), паттерн тестов S5.
        val search = EvolutionarySearch(
            space = inputs.space,
            engine = inputs.engine,
            sampler = StrategySampler(inputs.space, inputs.engine, Random(randomSeed)),
            runner = inputs.runner,
            cache = inputs.cache,
            fitnessConfig = inputs.fitnessConfig,
            log = inputs.log,
            onGeneration = listener,
            random = Random(randomSeed),
        )
        // search ЛОВИТ CancellationException сам → reason=CANCELLED с
        // накопленным топом (мастер-промт §5, нюансы п. 13).
        val result: SearchResult = search.search(config, inputs.networkFingerprint)
        // Терминальное событие — из самого ядра сессии: поток событий
        // suspend-пути и Flow-пути ИДЕНТИЧЕН (Started..терминал).
        return when (result.reason) {
            TerminationReason.CANCELLED -> {
                onEvent(GenerationEvent.Cancelled(result))
                GenerationOutcome.Cancelled(result)
            }
            else -> {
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
): Flow<GenerationEvent> = channelFlow {
    val events = Channel<GenerationEvent>(Channel.UNLIMITED)
    // Терминальное событие уже в потоке (испущено ядром сессии) — при
    // отмененном коллекторе trySend буферизует/фейлит тихо — читателя нет,
    // корутина завершается как отмененная.
    val sessionJob = launch {
        try {
            runGenerationSession(
                inputs, params, SecureRandom().nextLong(),
            ) { event -> events.trySend(event) }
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
 * Сборка сидов сессии (порядок фиксирован — master-promt §5): пак S
 * №1..№22 (производственный порядок автоподбора, лидеры первыми) →
 * OwnList (включённые записи пользователя, порядок списка) → «история»
 * кэша (all(), включая stale — reuse-политику решает поиск через
 * get(ключ, fingerprint)). Дедуп по каноническому CLI делает ПОСЕВ
 * поиска (Шаг 5) — здесь строки только разбираются: невалидные
 * пропускаются с логом («ошибка валидации → пропуск стратегии», §9);
 * разбор не бросает — битая строка не может остановить генерацию.
 *
 * Строки с {sni} валидны и сидируются: подстановка значения — на
 * X2-прогоне (фасад GeneratorOrchestrator, паттерн TestService).
 */
internal suspend fun buildSeeds(inputs: SessionInputs): List<Strategy> {
    val out = ArrayList<Strategy>()
    var skipped = 0

    fun seed(cli: String, source: String) {
        val clean = cli.trim()
        if (clean.isEmpty()) return
        try {
            val strategy = inputs.space.fromCli(clean)
            if (strategy != null) out.add(strategy) else skipped++
        } catch (e: Exception) {
            // Парсер Шага 1 исключений не бросает; страховка — чтобы никакая
            // битая строка истории не остановила сессию (§9).
            skipped++
            inputs.log("seed пропущен ($source): ${e.javaClass.simpleName}")
        }
    }

    // 1) пак S №1..№22 — в производственном порядке автоподбора
    //    (лидеры первыми; строки декодированы вызывающим слоем).
    inputs.packCommands.forEach { seed(it, "пак S") }

    // 2) OwnList — строки включённых записей (прочитаны Android-слоем).
    inputs.ownListCommands.forEach { seed(it, "OwnList") }

    // 3) история кэша — все записи (старые сети/заглохшие тоже: посев
    //    даёт им шанс переоцениться; reuse-политика решает поиск).
    inputs.cache?.all()?.forEach { seed(it.cli, "кэш") }

    inputs.log(
        "seeds: ${out.size} валидных, $skipped пропущено " +
            "(пак S ${inputs.packCommands.size}, " +
            "OwnList ${inputs.ownListCommands.size}, " +
            "кэш ${inputs.cache?.all()?.size ?: 0})",
    )
    return out
}

/** Error-итог + событие Error (политика «без исключений в UI», §9). */
private fun finishError(
    inputs: SessionInputs,
    onEvent: (GenerationEvent) -> Unit,
    message: String,
    cause: Throwable?,
): GenerationOutcome.Error {
    onEvent(GenerationEvent.Error(message, cause))
    return GenerationOutcome.Error(message, cause)
}
