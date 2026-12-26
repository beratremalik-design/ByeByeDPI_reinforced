package io.github.romanvht.byedpi.generator.x2

/**
 * Калькулятор fitness стратегии по её X2Result
 * (master-promt_v2 «АРХИТЕКТУРА» §3 + грилинг_v2_ответы.md B2/B3/B6).
 *
 * Формула (веса настраиваемые, по умолчанию w_https=w_video=1.0, λ=0.05):
 *
 *   base  = Σ(w_i·v_i) / Σ(w_i)   — по ПРИСУТСТВУЮЩИМ слагаемым
 *                                   (https, videoStart); null-слагаемые
 *                                   выпадают, итог нормируется на долю
 *                                   присутствующих (грилинг B2/B4)
 *   factor = floor + (1−floor)·stability, floor = 0.5
 *                                   — коэффициент стабильности
 *                                   (грилинг B6: 0.5 + 0.5·stability);
 *                                   stability == null (один прогон) →
 *                                   фактор 1.0 — наказывать не за что
 *   fitness = base·factor − λ·latencyMs/1000
 *                                   — λ-штраф применяется ТОЛЬКО к медиане
 *                                   чекера; dnsMedianMs в fitness НЕ входит
 *                                   (диагностика, грилинг B2/B3)
 * Итог зажимается в [0..1]: отрицательный штраф может увести ниже нуля
 * (score 0 + большой latency), выше 1 формула по построению не уходит.
 *
 * РЕШЕНИЯ (зафиксированы в ЖУРНАЛЕ S3):
 * - нормирование на Σw присутствующих: стратегия с частичным отчётом
 *   сравнима с полной (иначе partial всегда бы проигрывал);
 * - fitness — Float [0..1], НЕ бинарный (master-promt §3);
 * - ошибка X2/парсинга — fitness 0.0 на уровне оценки (Шаг 5, нюансы
 *   п. 0.4), калькулятор сам по себе 0.0 возвращает только при
 *   отсутствии обоих слагаемых (весов) или пустом результате.
 *
 * Настройки читаются из default-SharedPreferences (ключи [PREF_W_HTTPS] и
 * т.д., master-promt §9 «префы byedpi_gen_*») — чтение Context-зависимо,
 * поэтому подключается на Шаге 6 (оркестратор); здесь — чистый
 * [FitnessConfig] с эталонными значениями по умолчанию, тестируемый без
 * Android. Ключи объявлены здесь же, чтобы namespacing не расползался.
 */
object FitnessCalculator {

    /** Чистая конфигурация fitness (по умолчанию — значения master-promt §3). */
    data class FitnessConfig(
        val wHttps: Float = 1.0f,
        val wVideo: Float = 1.0f,
        val latencyLambda: Float = 0.05f,
        /** Нижняя граница фактора стабильности: factor = floor + (1−floor)·stability. */
        val stabilityFloor: Float = 0.5f,
    )

    // Ключи префов (default-SharedPreferences) — подключение на Шаге 6.
    const val PREF_W_HTTPS = "byedpi_gen_w_https"
    const val PREF_W_VIDEO = "byedpi_gen_w_video"
    const val PREF_LATENCY_LAMBDA = "byedpi_gen_latency_lambda"
    const val PREF_STABILITY_FLOOR = "byedpi_gen_stability_floor"

    /**
     * Fitness стратегии по её X2Result, [0..1]. Никогда не бросает:
     * пустые/null-поля — 0.0 (масштабирование описано в KDoc класса).
     */
    fun calculate(result: X2Result, config: FitnessConfig = FitnessConfig()): Float {
        var acc = 0f
        var weightSum = 0f
        result.https?.let {
            acc += config.wHttps * it
            weightSum += config.wHttps
        }
        result.videoStart?.let {
            acc += config.wVideo * it
            weightSum += config.wVideo
        }
        if (weightSum <= 0f) return 0f

        val base = acc / weightSum
        val stability = result.stability ?: 1f
        val factor = config.stabilityFloor +
            (1f - config.stabilityFloor) * stability.coerceIn(0f, 1f)
        val latencyPenalty = result.latencyMs
            ?.let { config.latencyLambda * it / 1000f } ?: 0f

        return (base * factor - latencyPenalty).coerceIn(0f, 1f)
    }

    /**
     * Удобная обёртка: fitness из ТЕКСТА отчёта (parse → calculate).
     * Ошибка парсинга → 0.0 с проблемами в логе вызывающего кода
     * (парсер исключений не бросает, но fitness пустого разбора — 0.0).
     */
    fun calculateFromReport(
        report: String,
        config: FitnessConfig = FitnessConfig(),
    ): Float = calculate(X2ResultParser.parse(report).result, config)
}
