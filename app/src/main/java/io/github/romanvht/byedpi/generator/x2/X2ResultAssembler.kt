package io.github.romanvht.byedpi.generator.x2

/**
 * Чистая сборка [X2Result] из СЫРЫХ ЧИСЕЛ прогонов — единый источник правил
 * (K2, этап 5): текстовый путь [X2ResultParser] (парсинг локализованных
 * отчётов) и структурированный путь генератора
 * ([io.github.romanvht.byedpi.utility.DiagnosticsEngine.runX2Benchmark])
 * собирают результат ОДНОЙ функцией — правила не расходятся.
 *
 * ПРАВИЛА (зафиксированы в ЖУРНАЛЕ S3, идентичны X2ResultParser):
 * - представительный прогон — максимальный балл чекера; при равенстве —
 *   меньший номер прогона;
 * - https = score/total представительного прогона; latencyMs = его медиана;
 * - videoStart = probeOk/probeTotal; dnsMedianMs — его DNS-медиана;
 * - stability = 1 − |s1−s2| / max(s1, s2, 0.001) при обоих прогонах,
 *   иначе null + problem «прогон отсутствует»;
 * - partial — ЛЮБОЕ из полей отсутствует (для генератора отсутствие DNS —
 *   НЕ ошибка парсинга: критерий несостоявшегося прогона — отсутствие
 *   https/валидного total, см. KDoc [X2ParseResult]).
 *
 * Без Android-зависимостей: чистый JVM-код (правило §3).
 */
object X2ResultAssembler {

    /** Числа ОДНОГО прогона стратегии (сырые данные, без текста отчёта). */
    data class RunData(
        /** Номер прогона (1, 2, …). */
        val runNo: Int,
        /** Балл чекера (Σ успехов по доменам); null — прогон без балла. */
        val score: Int?,
        /** Всего доменов чекера; null — прогон без балла. */
        val total: Int?,
        /** Медиана latency чекера, мс. */
        val medianMs: Long?,
        /** Успешных доменов в пробе старта видео. */
        val probeOk: Int?,
        /** Всего доменов в пробе старта видео. */
        val probeTotal: Int?,
        /** Медиана резолва DNS, мс; null — не измерялась (генераторный путь). */
        val dnsMedianMs: Long?,
        /** Человекочитаемые проблемы ЭТОГО прогона (рус., для логов). */
        val problems: List<String> = emptyList(),
    )

    /**
     * Сборка [X2ParseResult] из чисел прогонов одной стратегии. Пустой
     * список — X2Result с null-полями и problem «не найдено ни одного
     * прогона» (парсер/бенчмарк никогда не бросают — битые данные дают
     * null-поля, см. грилинг B4).
     */
    fun assemble(runs: List<RunData>, rawLog: String): X2ParseResult {
        val problems = runs.flatMap { it.problems }.toMutableList()
        if (runs.isEmpty()) {
            problems.add("не найдено ни одного прогона")
        }

        val pass1 = runs.firstOrNull { it.runNo == 1 }?.score
        val pass2 = runs.firstOrNull { it.runNo == 2 }?.score

        // Представительный прогон: max балл; при равенстве — меньший номер.
        val rep = runs
            .filter { it.score != null }
            .sortedWith(compareByDescending<RunData> { it.score }.thenBy { it.runNo })
            .firstOrNull()

        val https = rep?.let { b ->
            val t = b.total
            if (t != null && t > 0) b.score!!.toFloat() / t.toFloat() else null
        }
        val latencyMs = rep?.medianMs
        val videoStart = rep?.let { b ->
            val t = b.probeTotal
            if (t != null && t > 0) b.probeOk!!.toFloat() / t.toFloat() else null
        }
        val dnsMedianMs = rep?.dnsMedianMs

        val stability = if (pass1 != null && pass2 != null) {
            val s1 = pass1.toFloat()
            val s2 = pass2.toFloat()
            1f - kotlin.math.abs(s1 - s2) / maxOf(s1, s2, 0.001f)
        } else {
            if (pass1 != null) {
                problems.add("второй прогон отсутствует (отчёт оборван?) — stability не вычислена")
            } else if (pass2 != null) {
                problems.add("первый прогон отсутствует — stability не вычислена")
            }
            null
        }

        // Отсутствие ЛЮБОГО поля (проба/DNS/второй прогон) — partial=true:
        // для генератора это НЕ ошибка парсинга (критерий несостоявшегося
        // прогона — https == null / total <= 0), но флаг честно отражает
        // полноту данных (масштабирование fitness — FitnessCalculator).
        val partial = https == null || videoStart == null ||
            dnsMedianMs == null || latencyMs == null ||
            pass1 == null || pass2 == null

        val result = X2Result(
            https = https,
            videoStart = videoStart,
            dnsMedianMs = dnsMedianMs,
            latencyMs = latencyMs,
            pass1 = pass1,
            pass2 = pass2,
            stability = stability,
            rawLog = rawLog,
        )
        return X2ParseResult(result, partial, problems)
    }
}
