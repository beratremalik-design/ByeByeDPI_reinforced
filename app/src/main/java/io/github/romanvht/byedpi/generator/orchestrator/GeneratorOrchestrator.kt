package io.github.romanvht.byedpi.generator.orchestrator

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.constraints.ConstraintsLoader
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.search.EvaluationStatus
import io.github.romanvht.byedpi.generator.search.X2EvaluationException
import io.github.romanvht.byedpi.generator.search.X2ParseException
import io.github.romanvht.byedpi.generator.search.X2RunOutcome
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpoints
import io.github.romanvht.byedpi.generator.space.ParamSpaceLoader
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import io.github.romanvht.byedpi.generator.x2.BenchmarkProfile
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.utility.DomainListUtils
import io.github.romanvht.byedpi.utility.QuickProbe
import io.github.romanvht.byedpi.utility.StrategyChaos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.DiagnosticsEngine
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getLongStringNotNull
import io.github.romanvht.byedpi.utility.getStringNotNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException
import io.github.romanvht.byedpi.utility.ScanBudgetStoppedException

/**
 * GeneratorOrchestrator (Шаг 6, master-promt_v2 «АРХИТЕКТУРА» §7):
 * точка входа генератора для UI (Шаг 7). Собирает входы сессии из
 * Android-окружения и передаёт их в чистое ядро [runGenerationSession]
 * (GeneratorSession.kt — тестируется на JVM без Android).
 *
 * Flow-контракт (§7): [runFlow] → `Flow<GenerationEvent>` — COLD flow,
 * каждый сбор = новая сессия; отмена — отмена собирающей job'а
 * (lifecycleScope Шага 7); [run] — suspend-вариант с итогом
 * [GenerationOutcome] (тот же итог, что и последнее событие). События
 * [GenerationEvent.Progress] несут `evaluatedTotal` для детального
 * прогресса уведомления; [currentProfileHash] используется Android-слоем
 * для совместимости чекпоинта и загрузки метрик карточки из кэша
 * (`StrategyCache.getAny(cli, profileHash)`).
 *
 * ИНТЕГРАЦИЯ (§9, всё СУЩЕСТВУЮЩЕЕ, сигнатуры не меняются):
 * - X2 — ТОЛЬКО через существующий фасад [DiagnosticsEngine.runX2Single]
 *   (реализация [FacadeX2Runner]); парсинг отчёта — X2ResultParser (Шаг 3);
 *   ошибка/битый отчёт → null → fitness 0.0, поиск продолжается
 *   (нюансы п. 0.4); отмена фасада — прозрачна (cooperative, п. 9);
 * - chaos — внутри runX2Single (StrategyRandomizer по тумблеру префов,
 *   нюанс 10 — дублирования перекраски нет);
 * - кэш — StrategyCache.forContext (Шаг 4); [StrategyCache.invalidateStale]
 *   запускается при старте каждой сессии (решение S4);
 * - профили — «Закрепить» результата делает UI Шага 7 через OwnList.add
 *   (дедуп готов); оркестратор только ЧИТАЕТ OwnList для сидов;
 * - префы byedpi_gen_* — чтение при старте сессии: веса fitness
 *   (FitnessCalculator.PREF_*, решение S3), конфиг кэша
 *   (StrategyCache.PREF_CACHE_*); отсутствие ключей → дефолты §3/§4;
 * - {sni} — подстановка значения по префу byedpi_proxytest_sni НА
 *   X2-прогоне (паттерн TestService: {sni} → «значение»; канонический CLI
 *   кэша хранит плейсхолдер).
 *
 * Приватность: rawLog живёт только в памяти сессии (Шаг 3/4 — в кэш не
 * попадает); отпечаток сети — только sha256-хэш (п. 11).
 *
 * ОДНА СЕССИЯ НА ПРОЦЕСС (этап 2, K1a): запуск контролируется общим
 * процессным шлюзом [SessionGuard.forProcess] — второй одновременный
 * запуск ([run]/[runFlow]) получает немедленный отказ с понятной ошибкой
 * «сессия уже выполняется» (политика FAIL-FAST — не ждать очередью,
 * решение зафиксировано в KDoc [SessionGuard]). Шлюз освобождается
 * в finally при любом терминале/отмене. Дополнительно [GenerationParams
 * .concurrency] зажимается в 1 (см. KDoc поля) — из Android-UI невозможно
 * получить более одного одновременного X2-прогона.
 *
 * Открыт (open) для фейков Robolectric-тестов сервиса
 * [io.github.romanvht.byedpi.services.GeneratorService]; публичный
 * контракт [run]/[currentProfileHash] не менять.
 */
open class GeneratorOrchestrator(
    private val appContext: Context,
    /** Приёмник логов; по умолчанию — Log-паттерн проекта (TAG). */
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {

    /**
     * Suspend-сессия генерации: полный итог [GenerationOutcome] — включая
     * Cancelled с накопленным топом при отмене (master-promt §5). Не
     * бросает (кроме CancellationException, если вызывающая корутина
     * отменена до/во время — нормальное поведение отмены).
     *
     * Второй одновременный запуск при активной первой сессии — итог
     * [GenerationOutcome.Error] с локализованным сообщением
     * [R.string.gen_session_busy], X2/движки не затрагиваются (K1a, fail-fast).
     *
     * @param params параметры сессии (границы — [GenerationParams]);
     * @param onEvent приёмник событий прогресса (тот же поток, что и
     *        события [runFlow]); должен быть быстрым и неблокирующим.
     */
    open suspend fun run(
        params: GenerationParams = GenerationParams(),
        onEvent: (GenerationEvent) -> Unit = {},
        resume: SessionCheckpoint? = null,
        checkpoints: SessionCheckpoints? = null,
    ): GenerationOutcome {
        if (!sessionGuard.tryAcquire()) return finishSessionBusy(onEvent)
        try {
            // PREFLIGHT (K1b): при активном пользовательском VPN/Proxy
            // сессия не стартует — понятная ошибка БЕЗ запуска X2 и без
            // убийства чужого процесса (событие Error до Started).
            preflightError()?.let { message ->
                log(message)
                onEvent(GenerationEvent.Error(message))
                return GenerationOutcome.Error(message)
            }
            // P6 (этап 13): сборка входов (YAML/ассеты/кэш/сеть) — вне
            // главного потока (сессия в сервисе и так на Default; guard
            // для вызывающих с Main).
            val inputs = withContext(Dispatchers.Default) { buildInputs() }
            return runGenerationSession(
                inputs, clampedConcurrency(params), secureRandomSeed(), onEvent,
                resume, checkpoints,
            )
        } finally {
            sessionGuard.release()
        }
    }

    /**
     * COLD Flow генерации (§7). Сборка входов (префы/ассеты/кэш/отпечаток
     * сети/OwnList) выполняется ВНУТРИ сбора — каждый запуск видит свежие
     * сеть, кэш и список пользователя; отмена — job.cancel() собирающей
     * корутины; повторный запуск после отмены — новый сбор. Второй
     * одновременный запуск при активной первой сессии — событие Error и
     * конец потока (fail-fast, K1a).
     */
    fun runFlow(
        params: GenerationParams = GenerationParams(),
        resume: SessionCheckpoint? = null,
        checkpoints: SessionCheckpoints? = null,
    ): Flow<GenerationEvent> = flow {
        if (!sessionGuard.tryAcquire()) {
            emit(sessionBusyEvent())
            return@flow
        }
        try {
            // PREFLIGHT (K1b) — как в suspend-пути: Error до Started.
            preflightError()?.let { message ->
                log(message)
                emit(GenerationEvent.Error(message))
                return@flow
            }
            val inputs = withContext(Dispatchers.Default) { buildInputs() }
            emitAll(
                generationFlow(
                    inputs, clampedConcurrency(params), resume, checkpoints,
                ),
            )
        } finally {
            sessionGuard.release()
        }
    }

    /**
     * PREFLIGHT генератора (K1b): пользовательский VPN/Proxy не должен
     * быть активен — генератор поднимает ВРЕМЕННЫЙ движок в ТОМ ЖЕ
     * процессе `:native` и на том же порту; рядом с работающим движком
     * пользователя это недопустимо (раньше приводило к убийству
     * пользовательского процесса при stop/abort не-владельца). Проверки:
     * [appStatus] (AppStatus.Running) и [ServiceManager.isEngineActive]
     * (сессия менеджера / TestService / DiagnosticsService /
     * NativeEngine.running).
     *
     * @return null — можно стартовать; иначе — понятное сообщение об
     *         ошибке (X2 не запускается, процесс не убивается).
     */
    private fun preflightError(): String? = if (
        preflightBlocked(
            appRunning = appStatus.first == AppStatus.Running,
            engineActive = ServiceManager.isEngineActive(appContext),
        )
    ) {
        appContext.getString(R.string.gen_preflight_blocked)
    } else {
        null
    }

    /** Процессный шлюз сессий (K1a — «сессия уже выполняется», fail-fast). */
    private val sessionGuard = SessionGuard.forProcess()

    /**
     * Зажим [GenerationParams.concurrency] в 1 (K1a): нативная сессия —
     * одна на процесс; значения > 1 на Android-пути не поддерживаются
     * (решение этапа 2 — зажим + лог; параллельные вызовы дополнительно
     * сериализуются [FacadeX2Runner]). Записывается в лог один раз при
     * зажиме — UI не обязан предлагать значение, которого нельзя применить.
     */
    private fun clampedConcurrency(params: GenerationParams): GenerationParams =
        if (params.concurrency > 1) {
            log(
                "concurrency=${params.concurrency} зажат в 1: параллельные X2-прогоны " +
                    "к одной нативной сессии не поддерживаются (K1a)",
            )
            params.copy(concurrency = 1)
        } else {
            params
        }

    /** Отказ «сессия уже выполняется»: событие + итог, без исключения. */
    private fun finishSessionBusy(onEvent: (GenerationEvent) -> Unit): GenerationOutcome.Error {
        val message = sessionBusyMessage()
        log(message)
        onEvent(GenerationEvent.Error(message))
        return GenerationOutcome.Error(message)
    }

    private fun sessionBusyEvent(): GenerationEvent.Error =
        GenerationEvent.Error(sessionBusyMessage())

    private fun sessionBusyMessage(): String = appContext.getString(R.string.gen_session_busy)

    /** Свежий seed случайности на сессию (детерминизм — только тесты:
     *  они передают seed в runGenerationSession напрямую). */
    private fun secureRandomSeed(): Long = SecureRandom().nextLong()

    // --------------------------------------------------- сборка входов

    /**
     * Сборка [SessionInputs] из Android-окружения (вызывается ВНУТРИ
     * сбора Flow / перед run): ассеты → пространство и движок; префы →
     * веса fitness и конфиг кэша; filesDir → кэш; сеть → отпечаток;
     * OwnList → включённые строки для сидов.
     */
    private suspend fun buildInputs(): SessionInputs {
        val prefs = appContext.applicationContext.getPreferences()

        val space = StrategyParamSpace(ParamSpaceLoader.load(appContext))
        val engine = StrategyConstraintEngine(space, ConstraintsLoader.load(appContext))
        // Парсер Шага 1 пишет причины отбраковки сидов в лог (internal-sink
        // — контракты Шагов не расширяются).
        space.parseErrorSink = { msg -> log(msg) }

        // P1 (этап 9): chaos-режим делает оценки НЕСРАВНИМЫМИ (случайная
        // строка на прогон) — генератор НЕ использует кэш ни на чтение,
        // ни на запись (StrategyRandomizer применяется в benchmark, см.
        // runX2Benchmark; KEY_LAST_SEED не пишется). Критерий 10 сохранён.
        val chaosEnabled = prefs.getBoolean(StrategyChaos.KEY_ENABLED, false)
        val cache = if (chaosEnabled) {
            log("chaos включён — кэш генератора отключён (P1/критерий 10)")
            null
        } else {
            StrategyCache.forContext(appContext, cacheConfig(prefs))
        }

        // P1 (этап 9): профиль тестирования — ключ/запись кэша учитывают
        // условия оценки (домены/таймаут/SNI/веса/прогоны/версия/chaos).
        val fitnessWeights = fitnessConfig(prefs)
        val profileHash = computeProfileHash(prefs, chaosEnabled, fitnessWeights)

        return SessionInputs(
            space = space,
            engine = engine,
            cache = cache,
            runner = FacadeX2Runner { cli -> facadeX2Benchmark(cli) },
            fitnessConfig = fitnessWeights,
            networkFingerprint = NetworkFingerprint.current(appContext),
            // Пак S №1..№22 — производственный decode блоба (ленивый, один
            // раз на процесс); ядро сессии android.util.Base64 не касается.
            packCommands = DefaultStrategyPack.PACK,
            ownListCommands = OwnList.effectiveCommands(prefs)
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() },
            log = log,
            profileHash = profileHash,
            // P2 (этап 15): проверка смены сети в ходе сессии — оценки не
            // смешиваются между сетями (Wi-Fi ↔ LTE).
            fingerprintProvider = { NetworkFingerprint.current(appContext) },
        )
    }

    /**
     * Актуальный хэш профиля тестирования (P1, этап 9) по тем же префам и
     * правилам, что и [buildInputs]: используется Android-слоем для
     * проверки совместимости чекпоинта при возобновлении (Activity/Service),
     * чтобы условие совпадало с условием сохранённой сессии.
     *
     * Открыт для фейков Robolectric-тестов сервиса; контракт не менять.
     */
    open suspend fun currentProfileHash(): String {
        val prefs = appContext.applicationContext.getPreferences()
        val chaosEnabled = prefs.getBoolean(StrategyChaos.KEY_ENABLED, false)
        return computeProfileHash(prefs, chaosEnabled, fitnessConfig(prefs))
    }

    private suspend fun computeProfileHash(
        prefs: SharedPreferences,
        chaosEnabled: Boolean,
        fitnessWeights: FitnessCalculator.FitnessConfig,
    ): String = withContext(Dispatchers.IO) {
        DomainListUtils.syncLists(appContext)
        BenchmarkProfile.computeHash(
            domains = DomainListUtils.getActiveDomains(appContext),
            probeSites = QuickProbe.SITES,
            timeoutSeconds = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5),
            sni = prefs.getStringNotNull(SNI_PREF, SNI_DEFAULT),
            config = fitnessWeights,
            runs = BENCHMARK_RUNS,
            appVersion = BuildConfig.VERSION_NAME,
            chaosEnabled = chaosEnabled,
        )
    }

    /**
     * Веса fitness из префов (ключи — [FitnessCalculator.PREF_*]; решение
     * S3: чтение подключается на Шаге 6). Числа в префах проекта — строки
     * (паттерн getIntStringNotNull/getLongStringNotNull); битое/отсутствие
     * → дефолт §3; отрицательные/вне [0..1] — зажим в допустимую область.
     */
    private fun fitnessConfig(prefs: SharedPreferences): FitnessCalculator.FitnessConfig =
        FitnessCalculator.FitnessConfig(
            wHttps = prefs.floatPref(FitnessCalculator.PREF_W_HTTPS, DEFAULT_W_HTTPS),
            wVideo = prefs.floatPref(FitnessCalculator.PREF_W_VIDEO, DEFAULT_W_VIDEO),
            latencyLambda = prefs.floatPref(
                FitnessCalculator.PREF_LATENCY_LAMBDA, DEFAULT_LAMBDA, min = 0f,
            ),
            stabilityFloor = prefs.floatPref(
                FitnessCalculator.PREF_STABILITY_FLOOR, DEFAULT_FLOOR, max = 1f,
            ),
        )

    /** Конфигурация кэша из префов ([StrategyCache.PREF_CACHE_*], дефолты §4). */
    private fun cacheConfig(prefs: SharedPreferences): StrategyCache.CacheConfig =
        StrategyCache.CacheConfig(
            ttlDays = prefs.getString(StrategyCache.PREF_CACHE_TTL_DAYS, null)
                ?.toLongOrNull()?.coerceIn(0, 365) ?: StrategyCache.DEFAULT_TTL_DAYS,
            minTrustedFitness = prefs.floatPref(
                StrategyCache.PREF_CACHE_MIN_FITNESS,
                StrategyCache.DEFAULT_MIN_FITNESS,
                max = 1f,
            ),
        )

    private fun SharedPreferences.floatPref(
        key: String,
        def: Float,
        min: Float = 0f,
        max: Float = Float.MAX_VALUE,
    ): Float = getString(key, null)?.toFloatOrNull()?.coerceIn(min, max) ?: def

    // --------------------------------------------------- фасад X2 (§9)

    /**
     * Боевой вызов X2-прогона — бенчмарк по умолчанию для
     * [FacadeX2Runner] (сериализуется его общим шлюзом, K1a). СТРУКТУРИРОВАННЫЙ
     * путь [DiagnosticsEngine.runX2Benchmark] (K2, этап 5): числа собираются
     * через [X2ResultAssembler] напрямую — БЕЗ парсинга локализованного
     * текста отчёта, оценки не зависят от языка интерфейса.
     *
     * - временный Proxy-движок на каждый прогон (стратегия генератора не
     *   совпадает с запущенной); 2 прогона, чекер + проба видео;
     * - {sni} подставляется значением префа byedpi_proxytest_sni
     *   (паттерн TestService — подстановка НА прогоне, фасад держит её
     *   у себя);
     * - chaos-перекраска — внутри runX2Benchmark по тумблеру (нюанс 10);
     * - отмена — прозрачна; движок гасится в finally (NonCancellable, ≤ 2 с);
     * - null (fitness 0.0, поиск продолжается, п. 0.4): исключение прогона
     *   (кроме отмены) или результат без балла чекера (https == null —
     *   статус PARSE_ERROR появится на этапе 12);
     * - x2TestId = null: генераторный прогон не создаёт папку полного
     *   отчёта (грилинг B7; закладка остаётся пустой для генераторных
     *   прогонов).
     */
    private suspend fun facadeX2Benchmark(cli: String): X2RunOutcome? {
        val prefs = appContext.applicationContext.getPreferences()
        val sni = prefs.getStringNotNull(SNI_PREF, SNI_DEFAULT)
        val command = cli.replace(SNI_PLACEHOLDER, "\"$sni\"")
        val outcome = try {
            DiagnosticsEngine.runX2Benchmark(appContext, command)
        } catch (e: CancellationException) {
            // K3 (этап 4): пробрасывать только при РЕАЛЬНОЙ отмене корутины;
            // чужой CancellationException при активной корутине —
            // классифицированная ошибка прогона (P4, этап 12), не отмена.
            if (!currentCoroutineContext().isActive) throw e
            log("X2-прогон прерван CancellationException при активной корутине " +
                "(${e.javaClass.simpleName}): ${e.message}")
            throw X2EvaluationException(
                "X2-прогон прерван: ${e.message ?: e.javaClass.simpleName}",
                EvaluationStatus.ENGINE_ERROR,
            )
        } catch (e: ScanBudgetStoppedException) {
            // K3/K4: отказ скан-бюджета НЕ глотать — проброс: поиск
            // остановится с BUDGET_STOPPED (накопленный топ).
            throw e
        } catch (e: Exception) {
            // Ошибки ПРОПАСКАЮТСЯ для классификации (P4, этап 12):
            // EngineBusyException → ENGINE_ERROR, EngineStartTimeoutException
            // → TIMEOUT, прочие → ENGINE_ERROR.
            log("X2-прогон не удался (${e.javaClass.simpleName}): ${e.message}")
            throw e
        }
        if (outcome.result.https == null) {
            // P4: пустой/битый результат — классифицированная ошибка
            // PARSE_ERROR (не неотличимый null).
            log("X2-прогон не дал балла чекера: " + outcome.problems.joinToString("; "))
            throw X2ParseException(
                "X2-прогон не дал балла чекера: ${outcome.problems.joinToString("; ")}",
            )
        }
        return X2RunOutcome(outcome.result, x2TestId = null)
    }

    companion object {
        private const val TAG = "GeneratorOrchestrator"

        /**
         * PREFLIGHT (K1b) — чистая решающая функция (этап 15): тестируема
         * без Android; Android-зависимые компоненты ([appStatus],
         * [ServiceManager.isEngineActive]) и локализованный текст
         * [R.string.gen_preflight_blocked] вычисляет вызывающий.
         *
         * @return true — старт запрещён (X2 не запускается, чужой процесс
         *         не убивается); false — можно стартовать.
         */
        internal fun preflightBlocked(appRunning: Boolean, engineActive: Boolean): Boolean =
            appRunning || engineActive

        /** Метка стратегии генератора в шапке X2-отчёта (isCustom=true —
         *  заголовок прогона «Своя стратегия — запуск N»). */
        private const val DISPLAY_CODE = "генератор"

        /** Метка источника в шапке отчёта — существующая строка
         *  «своя (пользовательская)» (новые строки ресурсов — Шаг 7). */
        private const val SOURCE_LABEL = "своя (пользовательская)"

        /** Преф SNI-подстановки и дефолт — те же, что у TestService. */
        private const val SNI_PREF = "byedpi_proxytest_sni"
        private const val SNI_DEFAULT = "ya.ru"
        private const val SNI_PLACEHOLDER = "{sni}"

        /** Число прогонов бенчмарка на кандидата (этап 5/11: 2 — стандарт,
         *  совместимо с текущими оценками; профиль кэша учитывает). */
        private const val BENCHMARK_RUNS = 2

        // Дефолты весов fitness (master-promt §3; дублируют значения
        // FitnessConfig — здесь для читаемости преф-слоя).
        private const val DEFAULT_W_HTTPS = 1.0f
        private const val DEFAULT_W_VIDEO = 1.0f
        private const val DEFAULT_LAMBDA = 0.05f
        private const val DEFAULT_FLOOR = 0.5f
    }
}
