package io.github.romanvht.byedpi.generator.constraints

import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.ParamEntry
import io.github.romanvht.byedpi.generator.space.ParamSpec
import io.github.romanvht.byedpi.generator.space.ParamType
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.Scope
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace

/**
 * StrategyConstraintEngine (master-promt_v2 §2): жёсткая валидация
 * стратегии по правилам constraints.yaml + вычисление предупреждений.
 *
 * ЖЁСТКИЕ ошибки (Invalid) — исчерпывающий список (нюансы_v2.md п. 4,
 * шапка constraints_v2.yaml):
 * 1. [Mutual exclusions] — пары constraints.mutual_exclusions, присутствие
 *    обоих участников в стратегии (глобально или в любой группе). В v2
 *    одна пара [fake-ttl-rand, ttl]; порядок пары не важен (нормализация
 *    при загрузке).
 * 2. [Платформа] — параметры из platform_rules.<платформа>.forbidden
 *    (ANDROID.forbidden пуст; md5sig/tfo — только semantic_warnings).
 * 3. [requirements / requirements_any] — в v2 ПУСТЫ (инертные опции
 *    легальны); реализованы как заглушки схемы.
 * 4. [Дубликаты скаляров с разными значениями] — РЕШЕНИЕ (задокументировано
 *    в ЖУРНАЛЕ S2): Invalid, если один и тот же скалярный параметр
 *    (не multi, не accumulate) встречен в ОДНОМ контейнере (группа для
 *    group-scope, стратегия для global/server-scope) с разными
 *    каноническими значениями. Обоснование: ядро перезаписывает скаляр
 *    последним вхождением (desync_params/params — фиксированные поля);
 *    разные значения = неоднозначное намерение, генератор такое не
 *    производит. Дубликаты С ОДНИМ значением легальны (безвредны);
 *    multi-параметры (parts[]) и accumulate-параметры (-Q — «повторные
 *    разрешены, накопление ядра», master-promt §1) исключены из проверки.
 *    В 52 реальных стратегиях дубликатов с разными значениями нет —
 *    регрессия не затронута.
 *
 * ПРЕДУПРЕЖДЕНИЯ (никогда не блокируют):
 * - [GROUP_CONTEXT] — правила group_context_warnings: «X без любого из
 *   needs_any в группе %1»; движок перебирает группы (базовая = 0),
 *   подставляет номер группы в текст YAML;
 * - [SEMANTIC] — правила semantic_warnings по каждому вхождению параметра
 *   (глобалы, вхождения групп и профили -A): активность значения +
 *   when_value_equals/includes/is_template (AND при нескольких; сравнение
 *   по каноническому рендеру — нюансы п. 4b).
 *
 * Принцип v2 (усилен фактами паков): валидация НЕ отвергает инертные опции
 * и «пустые» группы-перехватчики.
 */
class StrategyConstraintEngine(
    private val space: StrategyParamSpace,
    /** Нормализованные правила constraints.yaml ([ConstraintsLoader.parse]). */
    val rules: ConstraintRulesSpec,
) {

    /**
     * Валидация стратегии (модели Шага 1). Предупреждения вычисляются
     * всегда (и для Valid, и для Invalid).
     */
    fun validate(strategy: Strategy): ValidationResult {
        val warnings = computeWarnings(strategy)
        val reasons = ArrayList<String>()
        reasons.addAll(checkDuplicateScalars(strategy))
        reasons.addAll(checkMutualExclusions(strategy))
        reasons.addAll(checkPlatform(strategy))
        reasons.addAll(checkRequirements(strategy))
        return if (reasons.isEmpty()) ValidationResult.Valid(warnings)
        else ValidationResult.Invalid(reasons, warnings)
    }

    /**
     * validateCli (master-promt_v2 §2): parse + validate — для перекрашенных
     * chaos-шаблонов и любых внешних CLI-строк. Ошибка разбора
     * (неизвестный флаг, битое значение) => Invalid с причинами парсера;
     * предупреждения парсера (пусты в v2) и валидации объединяются.
     */
    fun validateCli(cli: String): ValidationResult {
        return when (val outcome = space.parseDetailed(cli)) {
            is io.github.romanvht.byedpi.generator.space.ParseOutcome.Failure ->
                ValidationResult.Invalid(outcome.errors, emptyList())
            is io.github.romanvht.byedpi.generator.space.ParseOutcome.Success ->
                validate(outcome.strategy)
        }
    }

    // --------------------------------------------------------- hard rules

    /** Вхождения параметра в стратегии: имя -> (каноническое значение,
     *  индекс контейнера; null = глобал). */
    private fun occurrences(strategy: Strategy): List<Occurrence> {
        val out = ArrayList<Occurrence>()
        for (e in strategy.globals) {
            specOf(e)?.let { out.add(Occurrence(it, e.value, null)) }
        }
        strategy.groups.forEachIndexed { gi, g ->
            g.autoProfile?.let { profile ->
                specOf(AUTO)?.let { out.add(Occurrence(it, profile, gi)) }
            }
            for (e in g.entries) {
                specOf(e)?.let { out.add(Occurrence(it, e.value, gi)) }
            }
        }
        return out
    }

    /** Дубликаты скаляров с разными значениями — см. решение в KDoc (п. 4). */
    private fun checkDuplicateScalars(strategy: Strategy): List<String> {
        val reasons = ArrayList<String>()
        fun checkContainer(where: String, entries: List<ParamEntry>) {
            val byName = LinkedHashMap<String, MutableList<Pair<ParamSpec, String>>>()
            for (e in entries) {
                val p = specOf(e) ?: continue
                if (p.multi || p.accumulate) continue // parts[] и накопление — легальны
                byName.getOrPut(p.name) { ArrayList() }.add(p to space.renderValue(p, e.value))
            }
            for ((name, vals) in byName) {
                val distinct = vals.map { it.second }.distinct()
                if (distinct.size > 1) {
                    reasons.add(
                        "$where: скаляр '$name' повторён с разными значениями " +
                            "(${distinct.joinToString(" / ")}); ядро оставит последнее"
                    )
                }
            }
        }
        checkContainer("стратегия", strategy.globals)
        strategy.groups.forEachIndexed { gi, g -> checkContainer("группа $gi", g.entries) }
        return reasons
    }

    /** Пары mutual_exclusions: присутствие обоих участников где угодно
     *  в стратегии (эталон: fake-ttl-rand в strategy_keys + ttl в любой
     *  группе; обобщение согласовано с эталоном). */
    private fun checkMutualExclusions(strategy: Strategy): List<String> {
        val present = occurrences(strategy).map { it.spec.name }.toSet()
        val seen = HashSet<String>()
        val reasons = ArrayList<String>()
        for ((a, b) in rules.mutualExclusions) {
            val key = listOf(a, b).sorted().joinToString(",")
            if (key in seen) continue
            seen.add(key)
            if (a in present && b in present) {
                reasons.add("стратегия: '$a' вместе с '$b' (жёсткое исключение v2)")
            }
        }
        return reasons
    }

    /** platform_rules: forbidden-параметры (ANDROID.forbidden пуст — никогда
     *  не срабатывает в v2; реализация общая). */
    private fun checkPlatform(strategy: Strategy): List<String> {
        val present = occurrences(strategy).map { it.spec.name }.toSet()
        val reasons = ArrayList<String>()
        for ((platform, rule) in rules.platformRules) {
            for (name in rule.forbidden) {
                if (name in present) {
                    reasons.add("платформа $platform: '$name' запрещён" +
                        (rule.reason?.let { " ($it)" } ?: ""))
                }
            }
        }
        return reasons
    }

    /** requirements / requirements_any (ПУСТЫ в v2 — заглушки схемы).
     *  Семантика: для каждого вхождения `if` в контейнере (группа/глобал)
     *  требуемый параметр должен присутствовать в ТОМ ЖЕ контейнере. */
    private fun checkRequirements(strategy: Strategy): List<String> {
        val reasons = ArrayList<String>()
        if (rules.requirements.isEmpty() && rules.requirementsAny.isEmpty()) return reasons

        fun containerNames(gi: Int?): Set<String> =
            occurrences(strategy).filter { it.groupIndex == gi }.map { it.spec.name }.toSet()

        val globalNames = containerNames(null)
        val groupNames = strategy.groups.indices.map { it to containerNames(it) }

        for (r in rules.requirements) {
            for (occ in occurrences(strategy).filter { it.spec.name == r.ifParam }) {
                val container = occ.groupIndex?.let { gi ->
                    groupNames.firstOrNull { it.first == gi }?.second ?: emptySet()
                } ?: globalNames
                if (r.add !in container) {
                    reasons.add(
                        (occ.groupIndex?.let { "группа $it" } ?: "стратегия") +
                            ": '${r.ifParam}' требует '${r.add}'"
                    )
                }
            }
        }
        for (r in rules.requirementsAny) {
            for (occ in occurrences(strategy).filter { it.spec.name == r.ifParam }) {
                val container = occ.groupIndex?.let { gi ->
                    groupNames.firstOrNull { it.first == gi }?.second ?: emptySet()
                } ?: globalNames
                if (r.anyOf.none { it in container }) {
                    reasons.add(
                        (occ.groupIndex?.let { "группа $it" } ?: "стратегия") +
                            ": '${r.ifParam}' требует любой из ${r.anyOf}"
                    )
                }
            }
        }
        return reasons
    }

    // --------------------------------------------------------- warnings

    /** Все предупреждения: контекст групп + семантические. */
    private fun computeWarnings(strategy: Strategy): List<ConstraintWarning> {
        val out = ArrayList<ConstraintWarning>()
        val occs = occurrences(strategy)
        // group_context_warnings: перебор групп, текст с номером группы.
        strategy.groups.forEachIndexed { gi, g ->
            val names = g.entries.mapNotNull { specOf(it)?.name }.toSet()
            for (rule in rules.groupContextWarnings) {
                if (rule.ifParam !in names) continue
                if (rule.needsAny.none { it in names }) {
                    out.add(
                        ConstraintWarning(
                            WarningKind.GROUP_CONTEXT,
                            rule.warning.replace("%1", gi.toString()),
                            gi,
                            rule.ifParam,
                        )
                    )
                }
            }
        }
        // semantic_warnings: по каждому вхождению (включая профили -A).
        for (occ in occs) {
            if (!isActive(occ.value)) continue
            val rendered = space.renderValue(occ.spec, occ.value)
            for (rule in rules.semanticWarnings) {
                if (rule.ifParam != occ.spec.name) continue
                if (matchesWhen(rule, occ.value, rendered)) {
                    out.add(
                        ConstraintWarning(
                            WarningKind.SEMANTIC,
                            rule.warning,
                            occ.groupIndex,
                            occ.spec.name,
                        )
                    )
                }
            }
        }
        return out
    }

    /** when_* условия (несколько — AND; нюансы п. 4b). */
    private fun matchesWhen(
        rule: SemanticWarningRule,
        value: ParamValue,
        rendered: String,
    ): Boolean {
        rule.whenValueEquals?.let {
            if (rendered != it) return false
        }
        rule.whenValueIncludes?.let {
            // MULTI_ENUM: совпадение ЭЛЕМЕНТА списка либо подстрока
            // канонического рендера (TLS_MOD 'm=', AUTO_PROFILE 'p=').
            val items = (value as? ParamValue.ListValue)
                ?.items?.mapNotNull { (it as? ParamValue.EnumValue)?.value }
            val hit = items?.contains(it) ?: rendered.contains(it)
            if (!hit) return false
        }
        rule.whenValueIsTemplate?.let {
            // POOL_OR_SNI: тип AppTemplate (v2 — '{sni}'); wildcard ?/#/* —
            // НЕ template (нюансы п. 2/4b).
            val v = value as? ParamValue.PoolOrSni.AppTemplate ?: return false
            if (it != "true" && v.raw != it) return false
        }
        return true
    }

    /** Активность значения `if` (нюансы п. 4b): BOOL_FLAG — присутствие;
     *  MULTI_ENUM — непустой список; остальное — не-null. */
    private fun isActive(v: ParamValue): Boolean = when (v) {
        is ParamValue.BoolValue -> true
        is ParamValue.ListValue -> v.items.isNotEmpty()
        else -> true // все остальные типы модели ненулевые по построению
    }

    // ------------------------------------------------------------ helpers

    private data class Occurrence(val spec: ParamSpec, val value: ParamValue, val groupIndex: Int?)

    private fun specOf(e: ParamEntry): ParamSpec? = space.spec.byName[e.name]
    private fun specOf(name: String): ParamSpec? = space.spec.byName[name]

    private companion object {
        const val AUTO = "auto"
    }
}
