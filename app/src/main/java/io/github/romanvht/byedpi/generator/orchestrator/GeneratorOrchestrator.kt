package io.github.romanvht.byedpi.generator.orchestrator

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.constraints.ConstraintsLoader
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.search.X2RunOutcome
import io.github.romanvht.byedpi.generator.search.X2Runner
import io.github.romanvht.byedpi.generator.space.ParamSpaceLoader
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.generator.x2.X2ResultParser
import io.github.romanvht.byedpi.utility.DiagnosticsEngine
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

/**
 * GeneratorOrchestrator (Шаг 6, master-promt_v2 «АРХИТЕКТУРА» §7):
 * точка входа генератора для UI (Шаг 7). Собирает входы сессии из
 * Android-окружения и передаёт их в чистое ядро [runGenerationSession]
 * (GeneratorSession.kt — тестируется на JVM без Android).
 *
 * Flow-контракт (§7): [runFlow] → `Flow<GenerationEvent>` — COLD flow,
 * каждый сбор = новая сессия; отмена — отмена собирающей job'а
 * (lifecycleScope Шага 7); [run] — suspend-вариант с итогом
 * [GenerationOutcome] (тот же итог, что и последнее событие).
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
 */
class GeneratorOrchestrator(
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
     * @param params параметры сессии (границы — [GenerationParams]);
     * @param onEvent приёмник событий прогресса (тот же поток, что и
     *        события [runFlow]); должен быть быстрым и неблокирующим.
     */
    suspend fun run(
        params: GenerationParams = GenerationParams(),
        onEvent: (GenerationEvent) -> Unit = {},
    ): GenerationOutcome {
        val inputs = buildInputs()
        return runGenerationSession(inputs, params, secureRandomSeed(), onEvent)
    }

    /**
     * COLD Flow генерации (§7). Сборка входов (префы/ассеты/кэш/отпечаток
     * сети/OwnList) выполняется ВНУТРИ сбора — каждый запуск видит свежие
     * сеть, кэш и список пользователя; отмена — job.cancel() собирающей
     * корутины; повторный запуск после отмены — новый сбор.
     */
    fun runFlow(params: GenerationParams = GenerationParams()): Flow<GenerationEvent> = flow {
        val inputs = buildInputs()
        emitAll(generationFlow(inputs, params))
    }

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

        val cache = StrategyCache.forContext(appContext, cacheConfig(prefs))

        return SessionInputs(
            space = space,
            engine = engine,
            cache = cache,
            runner = FacadeX2Runner(),
            fitnessConfig = fitnessConfig(prefs),
            networkFingerprint = NetworkFingerprint.current(appContext),
            // Пак S №1..№22 — производственный decode блоба (ленивый, один
            // раз на процесс); ядро сессии android.util.Base64 не касается.
            packCommands = DefaultStrategyPack.PACK,
            ownListCommands = OwnList.effectiveCommands(prefs)
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() },
            log = log,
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
     * Реализация [X2Runner] Шага 5 поверх СУЩЕСТВУЮЩЕГО фасада X2
     * ([DiagnosticsEngine.runX2Single]) — «X2 вызывать ТОЛЬКО через
     * существующий фасад… не переписывать, не менять сигнатуры» (§9).
     *
     * - режим одиночного X2: временный Proxy-движок на каждый прогон
     *   (useRunningEngine = false — стратегия генератора не совпадает с
     *   запущенной); 2 прогона, чекер + проба видео + DNS — формат отчёта
     *   идентичен X2-фикстурам Шага 3;
     * - метки «Своя стратегия — запуск N» (isCustom = true): стратегии
     *   генератора — пользовательские (пак S в генерацию попадает как
     *   СИДЫ, а прогон идёт по каноническому CLI своей строки);
     * - {sni} подставляется значением префа byedpi_proxytest_sni
     *   (паттерн TestService — подстановка НА прогоне);
     * - chaos-перекраска — внутри runX2Single по тумблеру (нюанс 10);
     * - отмена — прозрачна: runX2Single suspend, останавливается в своих
     *   точках отмены; движок гасится в finally (NonCancellable, ≤ 2 с —
     *   гарантия NativeEngine.stop + abort), п. 9/13;
     * - null (fitness 0.0, поиск продолжается, п. 0.4): исключение прогона
     *   (кроме отмены) или отчёт без балла чекера (парсер Шага 3 не
     *   бросает; разбор «мусора» даёт null-поля).
     * - x2TestId = null: runX2Single возвращает только текст отчёта —
     *   имя папки знает Service-слой сохранения (грилинг B7; закладка
     *   остаётся в кэше пустой для генераторных прогонов).
     */
    private inner class FacadeX2Runner : X2Runner {
        override suspend fun run(cli: String): X2RunOutcome? {
            val prefs = appContext.applicationContext.getPreferences()
            val sni = prefs.getStringNotNull(SNI_PREF, SNI_DEFAULT)
            val command = cli.replace(SNI_PLACEHOLDER, "\"$sni\"")
            val report = try {
                DiagnosticsEngine.runX2Single(
                    appContext,
                    command,
                    displayCode = DISPLAY_CODE,
                    sourceLabel = SOURCE_LABEL,
                    isCustom = true,
                    useRunningEngine = false,
                    onProgress = { },
                )
            } catch (e: CancellationException) {
                throw e // отмена — cooperative, нюансы п. 9/13
            } catch (e: Exception) {
                log("X2-прогон не удался (${e.javaClass.simpleName}): ${e.message}")
                return null // → fitness 0.0, поиск продолжается (п. 0.4)
            }
            val parsed = X2ResultParser.parse(report)
            if (parsed.result.https == null) {
                log("X2-отчёт без балла чекера — прогон не засчитан: " +
                    parsed.problems.joinToString("; "))
                return null
            }
            return X2RunOutcome(parsed.result, x2TestId = null)
        }
    }

    companion object {
        private const val TAG = "GeneratorOrchestrator"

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

        // Дефолты весов fitness (master-promt §3; дублируют значения
        // FitnessConfig — здесь для читаемости преф-слоя).
        private const val DEFAULT_W_HTTPS = 1.0f
        private const val DEFAULT_W_VIDEO = 1.0f
        private const val DEFAULT_LAMBDA = 0.05f
        private const val DEFAULT_FLOOR = 0.5f
    }
}
