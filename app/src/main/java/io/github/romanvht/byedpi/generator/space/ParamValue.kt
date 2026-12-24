package io.github.romanvht.byedpi.generator.space

/**
 * Значение одного вхождения параметра стратегии (master-promt_v2 §1, модель v2).
 *
 * Map<String, ParamValue> недостаточен: s/d/o/q/f пишутся в ОДИН упорядоченный
 * массив parts[] в ядре, порядок вхождений и границы групп -A — семантика
 * (нюансы_v2.md п. 1b). Поэтому каждое вхождение CLI — отдельный
 * [ParamEntry] в списке группы; [ListValue] используется только для ОДНОГО
 * токена, содержащего несколько скалярных элементов (MULTI_ENUM: -K t,h,u).
 */
sealed class ParamValue {

    /** Целое в границах min/max ядра (INT_RANGE). */
    data class IntValue(val value: Long) : ParamValue()

    /** Булев флаг без значения (BOOL_FLAG); присутствие = включено. */
    object BoolValue : ParamValue()

    /** Сырой токен шаблонного значения (POS_T, TLS_MOD, TIMEOUT_TRIPLE,
     *  HOSTS_LIST, FAKE_DATA, FILE_PATH, ADDR_SCHEME, COPY_GROUP,
     *  GROUP_NAME, DOH_URL, PORT_RANGE, ROUND_RANGE). */
    data class PatternValue(val raw: String) : ParamValue()

    /** Один токен из нескольких элементов (MULTI_ENUM, например -K t,h,u);
     *  порядок рендера toCli — по порядку `values` из YAML (нюансы_v2.md п. 6b). */
    data class ListValue(val items: List<ParamValue>) : ParamValue()

    /** Значение из списка `values` (ENUM). */
    data class EnumValue(val value: String) : ParamValue()

    /** Пара MIN[:MAX] (fake-ttl-rand); одиночная форма lo канонизируется
     *  к lo:lo (нюансы_v2.md п. 14: MIN = MIN:MIN). */
    data class RangePair(val lo: Long, val hi: Long) : ParamValue()

    /** Значение -n/--fake-sni: встроенный пул ядра | строгий домен |
     *  wildcard-шаблон (символы '?', '#', '*' — copy_name, packets.c:163) |
     *  app-шаблон '{sni}' (нюансы_v2.md п. 2). */
    sealed class PoolOrSni : ParamValue() {
        /** Встроенный пул ядра (fake_sni_pool=1; packets.c:56). */
        object Pool : PoolOrSni()

        /** Строгий домен (domain_pattern). */
        data class Domain(val host: String) : PoolOrSni()

        /** Wildcard-шаблон с хотя бы одним символом из '?', '#', '*'
         *  (copy_name, packets.c:163). */
        data class Wildcard(val raw: String) : PoolOrSni()

        /** App-шаблон '{sni}' — подставляется TestService до ядра;
         *  парсится, не сэмплируется. */
        data class AppTemplate(val raw: String) : PoolOrSni()
    }
}
