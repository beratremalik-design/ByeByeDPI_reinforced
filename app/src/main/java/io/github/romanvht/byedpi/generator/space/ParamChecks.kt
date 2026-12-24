package io.github.romanvht.byedpi.generator.space

/**
 * Валидация ОДНОГО значения параметра — порт эталона check_value
 * (validate_v2_packs.py, v2.1). Границы и шаблоны — ИМЕННО ядерные
 * (нюансы_v2.md п. 14), строгость v2.1 выше ядра осознанно: формы, которые
 * ядро молча обрезает (мусорные хвосты, буквы без запятых в -A/-Q),
 * здесь отвергаются (param_space_v2.yaml, п. 10 примечаний).
 *
 * Валидация НЕ отвергает инертные опции и «пустые» группы-перехватчики —
 * контекстные предупреждения групп относятся к Шагу 2
 * (StrategyConstraintEngine), не сюда.
 */
object ParamChecks {

    private val INT_RE = Regex("^-?\\d+$")
    private val POS_T_RE =
        Regex("^-?\\d+(?:(?::[1-9]\\d*)(?::\\d+)?)?(?:\\+[shn][emrs]?)?$")
    private val TLSMOD_M_RE = Regex("^m=(\\d+)(?::(\\d+))?$")
    private val TLSREC_POS_RE = Regex("^(\\d+)")
    private val RANGE_PAIR_RE = Regex("^(\\d+)(?::(\\d+))?$")

    /**
     * Проверка значения одного параметра.
     *
     * @param value сырое значение токена (null = булев флаг без значения)
     * @return список причин отклонения; пустой список — значение корректно.
     */
    fun checkValue(spec: ParamSpec, value: String?): List<String> {
        val errors = ArrayList<String>(1)
        val name = spec.name
        if (spec.type == ParamType.BOOL_FLAG) {
            if (value != null) errors.add("$name: булев флаг со значением '$value'")
            return errors
        }
        if (value == null) {
            errors.add("$name: ожидалось значение, получен голый флаг")
            return errors
        }
        when (spec.type) {
            ParamType.INT_RANGE -> checkIntRange(spec, value, errors)
            ParamType.ENUM -> if (value !in spec.values) {
                errors.add("$name: '$value' не в ${spec.values}")
            }
            ParamType.MULTI_ENUM -> {
                val bad = value.split(",").filter { it !in spec.values }
                if (bad.isNotEmpty()) {
                    errors.add("$name: элементы $bad не в ${spec.values}")
                }
            }
            else -> checkPatternValue(spec, value, errors)
        }
        return errors
    }

    private fun checkIntRange(spec: ParamSpec, value: String, errors: MutableList<String>) {
        val v = if (INT_RE.matches(value)) value.toLongOrNull() else null
        if (v == null) {
            errors.add("${spec.name}: не целое число: '$value'")
            return
        }
        if (spec.min == null || spec.max == null || v < spec.min || v > spec.max) {
            errors.add("${spec.name}: $v вне [${spec.min}..${spec.max}]")
        }
    }

    private fun checkPatternValue(spec: ParamSpec, value: String, errors: MutableList<String>) {
        val sk = spec.specialKind
        val pat = spec.pattern
        when (sk) {
            SpecialKind.RANGE_PAIR -> {
                val m = RANGE_PAIR_RE.matchEntire(value)
                if (m == null) {
                    errors.add("${spec.name}: формат MIN[:MAX], получено '$value'")
                    return
                }
                val lo = m.groupValues[1].toLong()
                val hi = if (m.groupValues[2].isEmpty()) lo else m.groupValues[2].toLong()
                if (outOfBounds(spec, lo) || outOfBounds(spec, hi)) {
                    errors.add("${spec.name}: $lo:$hi вне [${spec.min}..${spec.max}]")
                } else if (hi < lo) {
                    errors.add("${spec.name}: hi < lo ($lo:$hi)")
                }
            }
            SpecialKind.POOL_OR_SNI -> {
                if (value == spec.poolKeyword || value == spec.appTemplate) return
                val wp = spec.wildcardPattern
                if (wp != null && value.any { it == '?' || it == '#' || it == '*' } &&
                    Regex(wp).matchEntire(value) != null
                ) return
                val dp = spec.domainPattern
                if (dp != null && Regex(dp).matchEntire(value) != null) return
                errors.add("${spec.name}: не pool/домен/wildcard/{sni}: '$value'")
            }
            SpecialKind.TLS_MOD -> {
                if (pat == null || Regex(pat).matchEntire(value) == null) {
                    errors.add("${spec.name}: не соответствует $pat: '$value'")
                    return
                }
                for (tok in value.split(",")) {
                    val m = TLSMOD_M_RE.matchEntire(tok) ?: continue
                    val n = m.groupValues[1].toLong()
                    val mx = if (m.groupValues[2].isEmpty()) n else m.groupValues[2].toLong()
                    if (mx < n) errors.add("${spec.name}: m=$n:$mx — M<N")
                }
            }
            SpecialKind.POS_T -> {
                if (!POS_T_RE.matches(value)) {
                    errors.add("${spec.name}: не pos_t ($POS_T_RE): '$value'")
                    return
                }
                if (spec.name == "tlsrec") {
                    val m = TLSREC_POS_RE.find(value)
                    if (m != null && m.groupValues[1].toLong() > 65535) {
                        errors.add("${spec.name}: pos > 65535")
                    }
                }
            }
            SpecialKind.CFORM_CHAR -> {
                if (!Cform.SINGLE_CHAR.matches(value)) {
                    errors.add("${spec.name}: не одиночный cform-байт: '$value'")
                    return
                }
                val bytes = Cform.decode(value)
                if (bytes.size != 1) {
                    errors.add(
                        "${spec.name}: cform декодируется в ${bytes.size} байт: '$value'"
                    )
                }
            }
            SpecialKind.PORT_RANGE -> {
                if (pat == null || Regex(pat).matchEntire(value) == null) {
                    errors.add("${spec.name}: формат PORT[-PORT], получено '$value'")
                    return
                }
                val toks = if (value.contains('-')) value.split("-") else listOf(value, value)
                for (tok in toks) boundsOrAdd(spec, tok.toLongOrNull(), tok, errors)
            }
            SpecialKind.ROUND_RANGE -> {
                if (pat == null || Regex(pat).matchEntire(value) == null) {
                    errors.add("${spec.name}: формат N[-M], получено '$value'")
                    return
                }
                for (tok in value.split("-")) boundsOrAdd(spec, tok.toLongOrNull(), tok, errors)
            }
            else -> {
                if (pat != null && Regex(pat).matchEntire(value) == null) {
                    errors.add("${spec.name}: не соответствует $pat: '$value'")
                }
            }
        }
    }

    private fun outOfBounds(spec: ParamSpec, v: Long): Boolean =
        spec.min == null || spec.max == null || v < spec.min || v > spec.max

    private fun boundsOrAdd(
        spec: ParamSpec,
        v: Long?,
        raw: String,
        errors: MutableList<String>,
    ) {
        if (v == null || outOfBounds(spec, v)) {
            errors.add("${spec.name}: $raw вне [${spec.min}..${spec.max}]")
        }
    }
}
