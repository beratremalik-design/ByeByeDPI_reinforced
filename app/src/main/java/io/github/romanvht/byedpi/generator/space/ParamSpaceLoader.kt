package io.github.romanvht.byedpi.generator.space

import android.content.Context
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.IOException

/**
 * Загрузка пространства параметров из YAML (SnakeYAML — единственная новая
 * зависимость, master-promt_v2 §1). Чистый парс [parse] отделён от
 * Android-чтения [load] — юнит-тесты работают без эмуляции.
 *
 * АССЕТЫ READ-ONLY: параметр-пространство внутри APK обновляется ТОЛЬКО новой сборкой приложения (ассеты read-only; прежнее утверждение о «hot-reload без пересборки» ошибочно и исправлено — этап 13/P6).
 */
object ParamSpaceLoader {

    /** Путь ассета внутри APK. */
    const val ASSET_PATH = "generator/param_space.yaml"

    /**
     * Чистый разбор YAML-текста в [ParamSpaceSpec] (без Android-зависимостей).
     *
     * @throws IllegalArgumentException структура не соответствует схеме v2
     *         (отсутствуют обязательные поля/разделы, неизвестный type/
     *         special_kind/scope) — ассет генератора считается доверенным,
     *         ошибка в нём должна быть видна сразу.
     */
    fun parse(text: String): ParamSpaceSpec {
        val root = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any>>(
            text
        ) ?: throw IllegalArgumentException("param_space.yaml: пустой документ")
        return ParamSpaceSpec(
            version = str(root, "version"),
            ciadpiVersion = str(root, "ciadpi_version"),
            schemaVersion = intOf(root["schema_version"], "schema_version").toInt(),
            sniPool = strList(root["sni_pool"] as? List<*> ?: emptyList<Any>(), "sni_pool"),
            appTemplates = mapOfStr(root["app_templates"] as? Map<*, *> ?: emptyMap<Any, Any>()),
            parameters = (root["parameters"] as? List<*>
                ?: throw bad("parameters")).map { p ->
                parseParam(p as? Map<*, *> ?: throw bad("parameters[*]"))
            },
        )
    }

    /**
     * Чтение assets/generator/param_space.yaml из APK и разбор.
     *
     * @throws IOException если ассет отсутствует или не читается.
     * @throws IllegalArgumentException при нарушении схемы — см. [parse].
     */
    fun load(context: Context): ParamSpaceSpec {
        val text = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        return parse(text)
    }

    // ------------------------------------------------------------- helpers

    private fun parseParam(p: Map<*, *>): ParamSpec {
        val name = str(p, "name")
        return ParamSpec(
            name = name,
            flags = strList(p["flags"] ?: throw bad("$name.flags"), "$name.flags"),
            type = runCatching { ParamType.valueOf(str(p, "type")) }
                .getOrElse { throw bad("$name.type: ${str(p, "type")}") },
            specialKind = (p["special_kind"] as? String)?.let {
                runCatching { SpecialKind.valueOf(it) }
                    .getOrElse { throw bad("$name.special_kind: $it") }
            },
            min = p["min"]?.let { intOf(it, "$name.min") },
            max = p["max"]?.let { intOf(it, "$name.max") },
            values = (p["values"] as? List<*>)?.map { it.toString() } ?: emptyList(),
            pattern = p["pattern"] as? String,
            patternHint = p["pattern_hint"] as? String,
            poolKeyword = p["pool_keyword"] as? String,
            domainPattern = p["domain_pattern"] as? String,
            wildcardPattern = p["wildcard_pattern"] as? String,
            appTemplate = p["app_template"] as? String,
            default = p["default"],
            requires = strList(p["requires"] ?: emptyList<Any>(), "$name.requires"),
            requiresAny = strList(
                p["requires_any"] ?: emptyList<Any>(), "$name.requires_any"
            ),
            conflicts = strList(p["conflicts"] ?: emptyList<Any>(), "$name.conflicts"),
            platform = p["platform"] as? String ?: "ANY",
            reinforced = p["reinforced"] as? Boolean ?: false,
            scope = runCatching {
                Scope.valueOf((p["scope"] as? String ?: "group").uppercase())
            }.getOrElse { throw bad("$name.scope: ${p["scope"]}") },
            multi = p["multi"] as? Boolean ?: false,
            accumulate = p["accumulate"] as? Boolean ?: false,
            groupBoundary = p["group_boundary"] as? Boolean ?: false,
            samplingWeight = (p["sampling_weight"] as? Number)?.toDouble() ?: 1.0,
            description = p["description"] as? String ?: "",
        )
    }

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

    private fun mapOfStr(v: Any): Map<String, String> =
        (v as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value.toString() }
            ?: throw bad("app_templates")

    private fun bad(where: String) =
        IllegalArgumentException("param_space.yaml: некорректный раздел $where")
}
