package io.github.romanvht.byedpi.generator.constraints

/**
 * Модель правил constraints.yaml (master-promt_v2 §2, schema_version 2) и
 * результата валидации. Источник истины — ассет
 * assets/generator/constraints.yaml (тело constraints_v2.yaml байт-в-байт);
 * новый вид правила = правка YAML + разбор здесь, Kotlin-логика правила не
 * хардкодится (нюансы_v2.md п. 0.1).
 *
 * КЛЮЧЕВОЙ ПРИНЦИП v2 (обоснование в шапке constraints_v2.yaml): валидация
 * НЕ отвергает инертные опции и «пустые» группы-перехватчики — это легальные
 * приёмы реальных паков. Мёртвые сочетания видны как [ConstraintWarning],
 * но не блокируют. Жёсткие ошибки — только: неизвестный флаг, значение вне
 * pattern/границ/списков (слой Шага 1, ParamChecks), семантические ошибки
 * значений (там же), mutual_exclusions, дубликаты скаляров с разными
 * значениями (решение задокументировано в KDoc [StrategyConstraintEngine]).
 */

/** Вид предупреждения валидации. */
enum class WarningKind {
    /** «X без Y в группе %1» — вычисляется перебором групп (движок). */
    GROUP_CONTEXT,

    /** Мягкое предупреждение по одному параметру (when_value_* условия). */
    SEMANTIC,
}

/** Предупреждение валидации (никогда не блокирует стратегию). */
data class ConstraintWarning(
    val kind: WarningKind,
    val text: String,
    /** Индекс группы для GROUP_CONTEXT (0 — базовая); null для SEMANTIC. */
    val groupIndex: Int?,
    /** Имя параметра, породившего предупреждение. */
    val param: String,
)

/** Исход валидации стратегии (master-promt_v2 §2:
 *  ValidationResult { Valid | Invalid(reasons) }). */
sealed class ValidationResult {

    /** Предупреждения валидации (оба вида) — общие для Valid/Invalid. */
    abstract val warnings: List<ConstraintWarning>

    /** Стратегия проходит жёсткие правила (mutual_exclusions, платформа,
     *  requirements, дубликаты). */
    data class Valid(override val warnings: List<ConstraintWarning>) : ValidationResult()

    /** Стратегия отвергнута; [reasons] — причины по каждой проблеме. */
    data class Invalid(
        val reasons: List<String>,
        override val warnings: List<ConstraintWarning>,
    ) : ValidationResult()

    /** Валидна и без предупреждений — удобно в тестах/сэмплере. */
    val isClean: Boolean get() = this is Valid && warnings.isEmpty()
}

/**
 * Правило сэмплера (НЕ валидации): при включении параметра [ifParam]
 * достроить предпосылку — [add] (одно имя) или случайный элемент
 * [thenAny] (OR). Ровно одно из add/thenAny задано.
 * Обоснование каждого правила — поле `reason` YAML (ядро).
 */
data class SamplingRule(
    val ifParam: String,
    val add: String?,
    val thenAny: List<String>,
    val reason: String,
) {
    init {
        require((add == null) != thenAny.isEmpty()) {
            "sampling_rules: правило ${ifParam} должно иметь add XOR then_any"
        }
    }
}

/**
 * Контекстное предупреждение группы: параметр [ifParam] в группе без
 * любого из [needsAny] => «мёртвая» в этой группе. Текст [warning]
 * содержит «%1» — номер группы подставляет движок (базовая — 0).
 */
data class GroupContextRule(
    val ifParam: String,
    val needsAny: List<String>,
    val warning: String,
)

/**
 * Мягкое предупреждение по одному параметру. Условия [whenValueEquals] /
 * [whenValueIncludes] / [whenValueIsTemplate] опциональны; несколько
 * when_* объединяются AND (нюансы_v2.md п. 4b). Сравнение — по
 * каноническому рендеру значения; для POOL_OR_SNI is_template — по типу
 * AppTemplate (в v2 шаблон один — '{sni}'; wildcard-формы с символами
 * '?', '#', '*' — Wildcard, не
 * template). Активность значения `if`: BOOL_FLAG — присутствие,
 * MULTI_ENUM — непустой список, остальное — не-null.
 */
data class SemanticWarningRule(
    val ifParam: String,
    val warning: String,
    val whenValueEquals: String?,
    val whenValueIncludes: String?,
    val whenValueIsTemplate: String?,
)

/** Правило платформы (v2: ANDROID.forbidden пусто — обоснование нюансы п. 8). */
data class PlatformRule(
    val forbidden: List<String>,
    val reason: String?,
)

/** Жёсткое требование (v2: ПУСТО — заглушки схемы; см. шапку constraints). */
data class RequirementRule(val ifParam: String, val add: String, val reason: String?)

/** Жёсткое OR-требование (v2: ПУСТО — заглушка схемы). */
data class RequirementAnyRule(val ifParam: String, val anyOf: List<String>, val reason: String?)

/**
 * Корень правил constraints.yaml (version/schema_version/разделы).
 *
 * @param mutualExclusions нормализованные пары: каждая пара приведена к
 *        сортированному виду И симметризована (a→b и b→a); порядок в
 *        исходной паре не важен (нюансы_v2.md п. 7).
 */
data class ConstraintRulesSpec(
    val version: String,
    val schemaVersion: Int,
    val requirements: List<RequirementRule>,
    val requirementsAny: List<RequirementAnyRule>,
    val samplingRules: List<SamplingRule>,
    val mutualExclusions: Set<Pair<String, String>>,
    val platformRules: Map<String, PlatformRule>,
    val groupContextWarnings: List<GroupContextRule>,
    val semanticWarnings: List<SemanticWarningRule>,
)
