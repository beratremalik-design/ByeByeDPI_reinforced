package io.github.romanvht.byedpi.generator.space

/** Тип параметра по схеме param_space.yaml (schema_version 2). */
enum class ParamType { INT_RANGE, ENUM, BOOL_FLAG, PATTERN, MULTI_ENUM, SPECIAL }

/** Мини-языки значений параметров ядра (special_kind); состав и семантика —
 *  нюансы_v2.md (п. 1, 2, 14) и param_space_v2.yaml. */
enum class SpecialKind {
    POS_T, RANGE_PAIR, POOL_OR_SNI, TLS_MOD, AUTO_PROFILE, TIMEOUT_TRIPLE,
    ROUND_RANGE, PORT_RANGE, HOSTS_LIST, FAKE_DATA, CFORM_CHAR, FILE_PATH,
    ADDR_SCHEME, COPY_GROUP, GROUP_NAME, DOH_URL
}

/** Куда попадает опция в ядре: поле desync_params группы | поле params
 *  процесса | серверная опция (в стратегию не сэмплируется, парсится). */
enum class Scope { GROUP, GLOBAL, SERVER }

/**
 * Описание одного параметра ядра — копия строки YAML (источник истины —
 * assets/generator/param_space.yaml; новый параметр ядра = правка YAML,
 * Kotlin не меняется — нюансы_v2.md п. 0.1).
 */
data class ParamSpec(
    val name: String,
    val flags: List<String>,
    val type: ParamType,
    val specialKind: SpecialKind?,
    val min: Long?,
    val max: Long?,
    val values: List<String>,
    val pattern: String?,
    val patternHint: String?,
    val poolKeyword: String?,
    val domainPattern: String?,
    val wildcardPattern: String?,
    val appTemplate: String?,
    val default: Any?,
    val requires: List<String>,
    val requiresAny: List<String>,
    val conflicts: List<String>,
    val platform: String,
    val reinforced: Boolean,
    val scope: Scope,
    val multi: Boolean,
    val accumulate: Boolean,
    val groupBoundary: Boolean,
    val samplingWeight: Double,
    val description: String,
) {
    /** Канонический флаг — всегда первый в списке flags (нюансы_v2.md п. 6):
     *  toCli() рендерит только его, fromCli() распознаёт любой алиас. */
    val canonicalFlag: String get() = flags.first()
}

/**
 * Корень пространства параметров (поля version/schema_version/sni_pool/
 * app_templates/parameters файла assets/generator/param_space.yaml).
 *
 * @param sniPool встроенный пул SNI ядра (packets.c:56, 4 домена) — источник
 *        для сэмплирования -n и для UI; не хардкодится в Kotlin.
 * @param appTemplates app-шаблоны ('{sni}' fake_sni), подставляемые
 *        TestService до передачи строки ядру.
 */
data class ParamSpaceSpec(
    val version: String,
    val ciadpiVersion: String,
    val schemaVersion: Int,
    val sniPool: List<String>,
    val appTemplates: Map<String, String>,
    val parameters: List<ParamSpec>,
) {
    /** Параметры по имени (name). */
    val byName: Map<String, ParamSpec> = parameters.associateBy { it.name }

    /** Все флаги (короткие и длинные алиасы) -> параметр. */
    val byFlag: Map<String, ParamSpec> =
        parameters.flatMap { p -> p.flags.map { it to p } }.toMap()
}
