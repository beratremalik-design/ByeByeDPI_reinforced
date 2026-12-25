package io.github.romanvht.byedpi.generator.constraints

import android.content.Context
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * Загрузка правил из constraints.yaml (SnakeYAML — единственная новая
 * зависимость, master-promt_v2 §2). Чистый разбор [parse] отделён от
 * Android-чтения [load] — юнит-тесты работают без эмуляции.
 *
 * Нормализация при загрузке (нюансы_v2.md п. 7):
 * - пары mutual_exclusions приводятся к сортированному виду;
 * - симметризуются (a→b и b→a) — порядок в паре не важен.
 */
object ConstraintsLoader {

    /** Путь ассета внутри APK. */
    const val ASSET_PATH = "generator/constraints.yaml"

    /**
     * Чистый разбор YAML-текста в [ConstraintRulesSpec] (без Android-
     * зависимостей).
     *
     * @throws IllegalArgumentException структура не соответствует схеме v2 —
     *         ассет генератора считается доверенным, ошибка должна быть
     *         видна сразу.
     */
    fun parse(text: String): ConstraintRulesSpec {
        val root = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any>>(
            text
        ) ?: throw IllegalArgumentException("constraints.yaml: пустой документ")
        return ConstraintRulesSpec(
            version = str(root, "version"),
            schemaVersion = intOf(root["schema_version"], "schema_version").toInt(),
            requirements = (root["requirements"] as? List<*> ?: emptyList<Any>())
                .map { parseRequirement(it as? Map<*, *> ?: throw bad("requirements[*]")) },
            requirementsAny = (root["requirements_any"] as? List<*> ?: emptyList<Any>())
                .map { parseRequirementAny(it as? Map<*, *> ?: throw bad("requirements_any[*]")) },
            samplingRules = (root["sampling_rules"] as? List<*> ?: emptyList<Any>())
                .map { parseSamplingRule(it as? Map<*, *> ?: throw bad("sampling_rules[*]")) },
            mutualExclusions = normalizeExclusions(
                root["mutual_exclusions"] as? List<*> ?: emptyList<Any>()
            ),
            platformRules = (root["platform_rules"] as? Map<*, *> ?: emptyMap<Any, Any>())
                .entries.associate { (k, v) ->
                    val m = v as? Map<*, *> ?: throw bad("platform_rules.$k")
                    k.toString() to PlatformRule(
                        forbidden = strList(m["forbidden"] ?: emptyList<Any>(), "forbidden"),
                        reason = m["reason"] as? String,
                    )
                },
            groupContextWarnings = (root["group_context_warnings"] as? List<*>
                ?: emptyList<Any>()).map {
                parseGroupContext(it as? Map<*, *> ?: throw bad("group_context_warnings[*]"))
            },
            semanticWarnings = (root["semantic_warnings"] as? List<*> ?: emptyList<Any>())
                .map { parseSemantic(it as? Map<*, *> ?: throw bad("semantic_warnings[*]")) },
        )
    }

    /**
     * Чтение assets/generator/constraints.yaml из APK и разбор.
     *
     * @throws IOException если ассет отсутствует или не читается.
     * @throws IllegalArgumentException при нарушении схемы — см. [parse].
     */
    fun load(context: Context): ConstraintRulesSpec {
        val text = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        return parse(text)
    }

    // ------------------------------------------------------------- helpers

    /**
     * Нормализация mutual_exclusions: сортировка элементов пары + добавление
     * обеих ориентаций (симметрия обязательна — нюансы п. 7). Отдельно
     * отвергается самопарная запись [a, a].
     */
    private fun normalizeExclusions(raw: List<*>): Set<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        for (item in raw) {
            val pair = item as? List<*> ?: throw bad("mutual_exclusions[*]")
            if (pair.size != 2) throw bad("mutual_exclusions[*]: ожидалась пара")
            val a = pair[0].toString()
            val b = pair[1].toString()
            require(a != b) { "mutual_exclusions: самопарная запись [$a, $b]" }
            out.add(a to b)
            out.add(b to a)
        }
        return out
    }

    private fun parseSamplingRule(m: Map<*, *>): SamplingRule {
        val ifParam = str(m, "if")
        val add = (m["add"] as? String)
        val thenAny = (m["then_any"] as? List<*>)?.map { it.toString() } ?: emptyList()
        if ((add == null) == thenAny.isEmpty()) {
            throw bad("sampling_rules.$ifParam: ожидалось add XOR then_any")
        }
        return SamplingRule(
            ifParam = ifParam,
            add = add,
            thenAny = thenAny,
            reason = m["reason"]?.toString() ?: "",
        )
    }

    private fun parseGroupContext(m: Map<*, *>): GroupContextRule = GroupContextRule(
        ifParam = str(m, "if"),
        needsAny = strList(m["needs_any"] ?: throw bad("needs_any"), "needs_any"),
        warning = str(m, "warning"),
    )

    private fun parseSemantic(m: Map<*, *>): SemanticWarningRule = SemanticWarningRule(
        ifParam = str(m, "if"),
        warning = str(m, "warning"),
        whenValueEquals = m["when_value_equals"]?.toString(),
        whenValueIncludes = m["when_value_includes"]?.toString(),
        whenValueIsTemplate = m["when_value_is_template"]?.toString(),
    )

    private fun parseRequirement(m: Map<*, *>): RequirementRule = RequirementRule(
        ifParam = str(m, "if"),
        add = str(m, "add"),
        reason = m["reason"]?.toString(),
    )

    private fun parseRequirementAny(m: Map<*, *>): RequirementAnyRule = RequirementAnyRule(
        ifParam = str(m, "if"),
        anyOf = strList(m["any_of"] ?: throw bad("any_of"), "any_of"),
        reason = m["reason"]?.toString(),
    )

    private fun str(m: Map<*, *>, key: String): String =
        m[key]?.toString() ?: throw bad(key)

    private fun intOf(v: Any?, where: String): Long = when (v) {
        is Int -> v.toLong()
        is Long -> v
        is Double -> v.toLong()
        is String -> v.toLongOrNull() ?: throw bad("$where: $v")
        else -> throw bad("$where: $v")
    }

    private fun strList(v: Any, where: String): List<String> =
        (v as? List<*>)?.map { it.toString() } ?: throw bad(where)

    private fun bad(where: String) =
        IllegalArgumentException("constraints.yaml: некорректный раздел $where")
}
