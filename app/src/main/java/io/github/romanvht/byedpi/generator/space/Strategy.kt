package io.github.romanvht.byedpi.generator.space

/**
 * Стратегия — модель v2 с учётом групп и multi (master-promt_v2 §1,
 * нюансы_v2.md п. 1b). Каждое -A/--auto открывает НОВУЮ группу
 * desync_params; s/d/o/q/f — один упорядоченный parts[] в ядре, поэтому
 * порядок [DesyncGroup.entries] и границы групп СЕМАНТИЧНЫ.
 *
 * @param groups группы в порядке парсинга; первая — базовая (без -A),
 *        «пустые» группы-перехватчики легальны (приёмы реальных паков);
 * @param globals вхождения параметров scope GLOBAL|SERVER (split-jitter,
 *        fake-ttl-rand, doh, -t-аналоги сервера...) в порядке парсинга.
 *        Расширение относительно эскиза master-promt §1: global-параметры
 *        не входят ни в одну группу (эталон хранит их в strategy_keys) —
 *        без этого поля строки вида `--fake-ttl-rand 4:12 -An ...`
 *        непредставимы. Решение зафиксировано в ЖУРНАЛЕ (S1).
 */
data class Strategy(
    val groups: List<DesyncGroup>,
    val globals: List<ParamEntry> = emptyList(),
)

/**
 * Группа desync_params, открытая значением -A (autoProfile).
 *
 * @param autoProfile значение открывшей -A (PatternValue с сырым токеном,
 *        например "t,r,s"); у базовой группы — null;
 * @param entries вхождения параметров группы В ПОРЯДКЕ ПАРСИНГА;
 *        повторяемые опции (multi) — отдельный ParamEntry на каждое
 *        вхождение (порядок parts[] ядра = порядок парсинга, desync.c:626).
 */
data class DesyncGroup(
    val autoProfile: ParamValue.PatternValue?,
    val entries: List<ParamEntry>,
)

/** Одно вхождение параметра: имя из param_space.yaml + значение. */
data class ParamEntry(val name: String, val value: ParamValue)

/**
 * Исход разбора CLI-строки (fromCli возвращает только Strategy?; полный
 * протокол причин — здесь, для логов/UI/тестов).
 */
sealed class ParseOutcome {
    /** Разбор и валидация значений прошли; [warnings] — контекстные
     *  наблюдения (не ошибки, никогда не блокируют). */
    data class Success(val strategy: Strategy, val warnings: List<String>) : ParseOutcome()

    /** Отказ разбора; [errors] — причины по каждой проблемной паре. */
    data class Failure(val errors: List<String>, val warnings: List<String>) : ParseOutcome()
}
