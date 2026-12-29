package io.github.romanvht.byedpi.generator.ui

import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.search.SearchConfig

/**
 * ПРЕСЕТЫ настроек генератора (P5, этап 14) — чистая JVM-логика (без
 * Android): «Быстро / Стандарт / Тщательно». Пресет задаёт ТОЛЬКО параметры
 * поиска ([GenerationParams]; веса fitness и кэш пользователь правит
 * отдельно), значения лежат в границах [SearchConfig] — повторный зажим
 * в [GenerationParams.fromPrefs] безопасен. «Быстро» НЕ включает 1-прогонный
 * режим бенчмарка: подтверждение финалистов не реализовано (решение этапа
 * 11 — runs = 2 для всех пресетов; профиль кэша от режима не зависит).
 *
 * Число прогонов и параметры бенчмарка задаются Android-слоем
 * ([io.github.romanvht.byedpi.generator.orchestrator.GeneratorOrchestrator
 * .BENCHMARK_RUNS]) и пресетами не меняются.
 */
object GeneratorPresets {

    /** Ключи пресетов (метки — строки ресурсов gen_preset_*). */
    const val FAST = "fast"
    const val STANDARD = "standard"
    const val THOROUGH = "thorough"

    /** Все пресеты в порядке показа в UI. */
    val ALL: List<String> = listOf(FAST, STANDARD, THOROUGH)

    /**
     * Параметры поиска пресета — (ключ префа → значение-строка), формат
     * тот же, что хранит экран настроек ([GenerationParams.PREF_*]).
     */
    fun searchParams(preset: String): Map<String, String> = when (preset) {
        FAST -> mapOf(
            GenerationParams.PREF_POPULATION to "8",
            GenerationParams.PREF_GENERATIONS to "5",
            GenerationParams.PREF_MUTATION to "0.1",
            GenerationParams.PREF_CROSSOVER to "0.1",
            GenerationParams.PREF_ELITISM to "1",
            GenerationParams.PREF_TARGET to "0.7",
        )
        THOROUGH -> mapOf(
            GenerationParams.PREF_POPULATION to "16",
            GenerationParams.PREF_GENERATIONS to "15",
            GenerationParams.PREF_MUTATION to "0.3",
            GenerationParams.PREF_CROSSOVER to "0.5",
            GenerationParams.PREF_ELITISM to "4",
            GenerationParams.PREF_TARGET to "0.9",
        )
        else -> mapOf(
            // STANDARD и неизвестный ключ — дефолты SearchConfig (§5)
            GenerationParams.PREF_POPULATION to "12",
            GenerationParams.PREF_GENERATIONS to "10",
            GenerationParams.PREF_MUTATION to "0.2",
            GenerationParams.PREF_CROSSOVER to "0.3",
            GenerationParams.PREF_ELITISM to "2",
            GenerationParams.PREF_TARGET to "0.85",
        )
    }
}

/**
 * Валидация ввода настроек генератора (P5, этап 14) — чистая JVM-логика:
 * строка из поля → зажатое в границы значение-строка для префа, либо null
 * (значение невалидно — UI отклоняет правку с сообщением). Границы — те же,
 * что читает Android-слой при старте сессии ([GenerationParams.fromPrefs]
 * — параметры поиска; [io.github.romanvht.byedpi.generator.orchestrator
 * .GeneratorOrchestrator] — веса fitness и кэш), поэтому записанное экраном
 * значение никогда не перезажимается молча при старте.
 */
object GeneratorSettingsValidation {

    /** Все редактируемые на экране настроек ключи префов (порядок —
     *  безразличен; «Сбросить к дефолтам» удаляет ровно этот набор). */
    val EDITABLE_KEYS: List<String> = listOf(
        GenerationParams.PREF_POPULATION,
        GenerationParams.PREF_GENERATIONS,
        GenerationParams.PREF_MUTATION,
        GenerationParams.PREF_CROSSOVER,
        GenerationParams.PREF_ELITISM,
        GenerationParams.PREF_TARGET,
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_W_HTTPS,
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_W_VIDEO,
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_LATENCY_LAMBDA,
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_STABILITY_FLOOR,
        io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_TTL_DAYS,
        io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_MIN_FITNESS,
    )

    /**
     * Дефолтные значения всех редактируемых ключей (совпадают с
     * `android:defaultValue` в `res/xml/byedpi_gen_settings.xml` и с
     * дефолтами чтения на старте сессии) — нужны, чтобы экран настроек
     * обновлял видимые поля после «Сбросить к дефолтам», не пересоздавая
     * PreferenceScreen.
     */
    val DEFAULTS: Map<String, String> = mapOf(
        GenerationParams.PREF_POPULATION to SearchConfig.DEFAULT_POPULATION.toString(),
        GenerationParams.PREF_GENERATIONS to SearchConfig.DEFAULT_GENERATIONS.toString(),
        GenerationParams.PREF_MUTATION to SearchConfig.DEFAULT_MUTATION.toString(),
        GenerationParams.PREF_CROSSOVER to SearchConfig.DEFAULT_CROSSOVER.toString(),
        GenerationParams.PREF_ELITISM to SearchConfig.DEFAULT_ELITISM.toString(),
        GenerationParams.PREF_TARGET to SearchConfig.DEFAULT_TARGET.toString(),
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_W_HTTPS to
            io.github.romanvht.byedpi.generator.x2.FitnessCalculator.FitnessConfig().wHttps.toString(),
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_W_VIDEO to
            io.github.romanvht.byedpi.generator.x2.FitnessCalculator.FitnessConfig().wVideo.toString(),
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_LATENCY_LAMBDA to
            io.github.romanvht.byedpi.generator.x2.FitnessCalculator.FitnessConfig().latencyLambda.toString(),
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_STABILITY_FLOOR to
            io.github.romanvht.byedpi.generator.x2.FitnessCalculator.FitnessConfig().stabilityFloor.toString(),
        io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_TTL_DAYS to
            io.github.romanvht.byedpi.generator.cache.StrategyCache.CacheConfig().ttlDays.toString(),
        io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_MIN_FITNESS to
            io.github.romanvht.byedpi.generator.cache.StrategyCache.CacheConfig().minTrustedFitness.toString(),
    )

    /**
     * Нормализовать ввод [key]: зажатое значение или null (невалидно).
     * Границы весов — как в floatPref оркестратора: w_https/w_video —
     * [0..2] (разумный размах усиления/ослабления фактора), lambda — [0..2]
     * (штраф латентности), floor — [0..1]; кэш: TTL [0..365] дней,
     * порог доверия [0..1].
     */
    fun normalized(key: String, raw: String): String? = when (key) {
        GenerationParams.PREF_POPULATION ->
            raw.toIntOrNull()?.coerceIn(SearchConfig.POP_MIN, SearchConfig.POP_MAX)?.toString()
        GenerationParams.PREF_GENERATIONS ->
            raw.toIntOrNull()?.coerceIn(SearchConfig.GEN_MIN, SearchConfig.GEN_MAX)?.toString()
        GenerationParams.PREF_MUTATION ->
            raw.toDoubleOrNull()?.coerceIn(SearchConfig.MUT_MIN, SearchConfig.MUT_MAX)?.toString()
        GenerationParams.PREF_CROSSOVER ->
            raw.toDoubleOrNull()?.coerceIn(SearchConfig.CRX_MIN, SearchConfig.CRX_MAX)?.toString()
        GenerationParams.PREF_ELITISM ->
            raw.toIntOrNull()?.coerceIn(SearchConfig.ELITE_MIN, SearchConfig.ELITE_MAX)?.toString()
        GenerationParams.PREF_TARGET ->
            raw.toFloatOrNull()?.coerceIn(0f, 1f)?.toString()
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_W_HTTPS ->
            raw.toFloatOrNull()?.coerceIn(0f, 2f)?.toString()
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_W_VIDEO ->
            raw.toFloatOrNull()?.coerceIn(0f, 2f)?.toString()
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_LATENCY_LAMBDA ->
            raw.toFloatOrNull()?.coerceIn(0f, 2f)?.toString()
        io.github.romanvht.byedpi.generator.x2.FitnessCalculator.PREF_STABILITY_FLOOR ->
            raw.toFloatOrNull()?.coerceIn(0f, 1f)?.toString()
        io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_TTL_DAYS ->
            raw.toIntOrNull()?.coerceIn(0, 365)?.toString()
        io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_MIN_FITNESS ->
            raw.toFloatOrNull()?.coerceIn(0f, 1f)?.toString()
        else -> raw // неизвестный ключ — экран не правит, пропускаем как есть
    }
}
