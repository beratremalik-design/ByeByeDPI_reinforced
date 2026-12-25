package io.github.romanvht.byedpi.generator.space

import android.util.Log
import io.github.romanvht.byedpi.utility.shellSplit

/**
 * StrategyParamSpace (master-promt_v2 §1): декларативное описание параметров
 * ядра (источник истины — assets/generator/param_space.yaml) + преобразование
 * Strategy ↔ CLI-строка.
 *
 * Контракты:
 * - [fromCli]: shellSplit (РЕИСПОЛЬЗОВАНИЕ ArgumentsUtils.shellSplit) →
 *   getopt-токены ([GetoptTokenizer]) → сопоставление по flags → группы
 *   (каждое -A открывает новую; значение -A — профиль НОВОЙ группы) →
 *   валидация каждого значения ([ParamChecks]). При ошибке — null + лог
 *   причины ([parseDetailed] возвращает полный протокол).
 * - [toCli]: канонизация (нюансы_v2.md п. 6, 6b; param_space_v2.yaml):
 *   флаг всегда flags[0]; группы и порядок multi-вхождений сохраняются;
 *   MULTI_ENUM — один токен через запятую по порядку `values` (-K t,h,u;
 *   -A t,r,s; -M h,d; -L n,o); -Q — без пробелов вокруг запятой (m=N:M
 *   канонично; повторные -Q разрешены — накопление ядра);
 *   --fake-ttl-rand lo:hi (одиночная форма → lo:lo); BOOL_FLAG без значения;
 *   значения POS_T/HOSTS/FAKE_DATA — как есть (POS_T уже каноничен regex'ом).
 *   Токены со значениями, содержащими пробел (-H/:список), берутся в кавычки
 *   — обратный shellSplit-разбор воспроизводит значение.
 *
 * Валидация не отвергает инертные опции и «пустые» группы-перехватчики —
 * это легальные приёмы реальных паков; контекстные предупреждения групп и
 * жёсткое исключение [fake-ttl-rand, ttl] — слой Шага 2
 * (StrategyConstraintEngine), НЕ здесь.
 *
 * Каноническая форма значения — короткий флаг + пробел + значение
 * ("-s 1+s"); она же используется как основа ключа кэша на Шаге 4
 * (sha256(toCli)), поэтому -s 1+s и --split 1+s дают один ключ.
 */
class StrategyParamSpace(val spec: ParamSpaceSpec) {

    /** Приёмник лога причин ошибок [fromCli]; перезапись — для JVM-тестов
     *  и для будущей интеграции (Шаг 6/7). */
    internal var parseErrorSink: (String) -> Unit = { msg ->
        runCatching { Log.w(TAG, msg) } // JVM-тест: stub-бросок не роняет парсер
    }

    /**
     * Полный разбор CLI-строки: модель + протокол ошибок/предупреждений.
     * Ошибкой считается: неизвестный флаг, булев флаг со значением,
     * отсутствие обязательного значения, значение вне pattern/границ/списков
     * (см. [ParamChecks]). Групповая семантика/исключения — Шаг 2.
     */
    fun parseDetailed(cli: String): ParseOutcome {
        val tokens = shellSplit(cli)
        val pairs = GetoptTokenizer.tokenize(tokens, spec)
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()

        // Проход 1: сопоставление флагов + валидация каждого значения.
        for ((flag, value) in pairs) {
            val p = spec.byFlag[flag]
            if (p == null) {
                errors.add("неизвестный флаг '$flag'")
                continue
            }
            errors.addAll(ParamChecks.checkValue(p, value))
        }
        if (errors.isNotEmpty()) return ParseOutcome.Failure(errors, warnings)

        // Проход 2: сборка модели. Каждое -A открывает новую группу,
        // её значение — профиль новой группы (эталон validate_line).
        val groupProfiles = ArrayList<ParamValue.PatternValue?>()
        val groupEntries = ArrayList<MutableList<ParamEntry>>()
        groupProfiles.add(null)
        groupEntries.add(ArrayList())
        val globals = ArrayList<ParamEntry>()

        for ((flag, value) in pairs) {
            val p = spec.byFlag[flag] ?: continue
            if (p.name == AUTO) {
                groupProfiles.add(ParamValue.PatternValue(value ?: ""))
                groupEntries.add(ArrayList())
                continue
            }
            val entry = ParamEntry(p.name, toModel(p, value))
            if (p.scope == Scope.GROUP) {
                groupEntries.last().add(entry)
            } else {
                globals.add(entry) // scope GLOBAL|SERVER — вне групп (модель v2)
            }
        }
        val groups = groupProfiles.zip(groupEntries) { profile, entries ->
            DesyncGroup(profile, entries.toList())
        }
        return ParseOutcome.Success(Strategy(groups, globals), warnings)
    }

    /**
     * Разбор CLI-строки в [Strategy]; при ошибке — null (причины — через
     * [parseErrorSink] / [parseDetailed]). КРИТЕРИЙ: все 52 стратегии паков
     * (пак S + legacy) парсятся — эталон scripts/validate_v2_packs.py.
     */
    fun fromCli(cli: String): Strategy? = when (val r = parseDetailed(cli)) {
        is ParseOutcome.Success -> r.strategy
        is ParseOutcome.Failure -> {
            r.errors.forEach(parseErrorSink)
            null
        }
    }

    /**
     * Канонизированная CLI-строка стратегии (см. KDoc класса). Токены
     * соединяются одинарным пробелом; порядок вхождений multi-опций и
     * границы групп сохраняются; global/server-вхождения рендерятся
     * ПЕРЕД группами (в порядке парсинга — процессные опции ядра
     * позиционно независимы).
     */
    fun toCli(strategy: Strategy): String {
        val parts = ArrayList<String>()
        for (entry in strategy.globals) parts.add(renderEntry(entry))
        for (group in strategy.groups) {
            group.autoProfile?.let { profile ->
                val auto = spec.byName[AUTO] ?: return@let
                parts.add(auto.canonicalFlag)
                parts.add(quoteIfNeeded(canonAutoProfile(profile.raw)))
            }
            for (entry in group.entries) parts.add(renderEntry(entry))
        }
        return parts.joinToString(" ")
    }

    // ------------------------------------------------------------- model

    private fun toModel(p: ParamSpec, value: String?): ParamValue {
        if (p.type == ParamType.BOOL_FLAG) return ParamValue.BoolValue
        val v = value ?: return ParamValue.BoolValue // недостижимо после проверки
        return when {
            p.type == ParamType.INT_RANGE -> ParamValue.IntValue(v.toLong())
            p.type == ParamType.ENUM -> ParamValue.EnumValue(v)
            p.type == ParamType.MULTI_ENUM ->
                ParamValue.ListValue(v.split(",").map { ParamValue.EnumValue(it) })
            p.specialKind == SpecialKind.RANGE_PAIR -> {
                val parts = v.split(":")
                val lo = parts[0].toLong()
                val hi = if (parts.size > 1) parts[1].toLong() else lo
                ParamValue.RangePair(lo, hi)
            }
            p.specialKind == SpecialKind.POOL_OR_SNI -> toPoolOrSni(p, v)
            else -> ParamValue.PatternValue(v)
        }
    }

    private fun toPoolOrSni(p: ParamSpec, v: String): ParamValue.PoolOrSni {
        if (v == p.poolKeyword) return ParamValue.PoolOrSni.Pool
        if (v == p.appTemplate) return ParamValue.PoolOrSni.AppTemplate(v)
        val wp = p.wildcardPattern
        if (wp != null && v.any { it == '?' || it == '#' || it == '*' } &&
            Regex(wp).matchEntire(v) != null
        ) return ParamValue.PoolOrSni.Wildcard(v)
        return ParamValue.PoolOrSni.Domain(v)
    }

    // ------------------------------------------------------- rendering

    private fun renderEntry(entry: ParamEntry): String {
        val p = spec.byName[entry.name] ?: return ""
        val v = entry.value
        // BOOL_FLAG — голый флаг без значения (п. 6; старое поведение S1).
        if (v is ParamValue.BoolValue) return p.canonicalFlag
        if (v is ParamValue.ListValue && v.items.isEmpty()) {
            return "" // пустой список не рендерится (п. 6b)
        }
        return p.canonicalFlag + " " + quoteIfNeeded(renderValue(p, v))
    }

    /**
     * Канонический рендер ЗНАЧЕНИЯ вхождения (без флага и кавычек) — общая
     * логика с [renderEntry]. Движок constraints использует его для
     * when_value_* сравнений semantic_warnings (нюансы_v2.md п. 4b:
     * «сравнение — по каноническому рендеру ParamValue»); BoolValue
     * рендерится "true" (сравнительная форма, в CLI булев — голый флаг).
     * internal: публичный API не расширяется (Шаг 2 — потребность движка).
     */
    internal fun renderValue(p: ParamSpec, v: ParamValue): String = when (v) {
        is ParamValue.BoolValue -> "true"
        is ParamValue.IntValue -> v.value.toString()
        is ParamValue.EnumValue -> v.value
        is ParamValue.RangePair -> "${v.lo}:${v.hi}"
        is ParamValue.ListValue -> joinMultiEnum(p, v.items)
        is ParamValue.PoolOrSni -> renderPoolOrSni(v)
        is ParamValue.PatternValue -> when (p.specialKind) {
            SpecialKind.AUTO_PROFILE -> canonAutoProfile(v.raw)
            SpecialKind.TLS_MOD -> canonTlsMod(v.raw)
            else -> v.raw // POS_T и прочие уже каноничны regex'ом
        }
    }

    /** MULTI_ENUM: один токен через запятую, порядок по `values` из YAML;
     *  неизвестные элементы (возможны только при программной сборке модели)
     *  уходят в конец. */
    private fun joinMultiEnum(p: ParamSpec, items: List<ParamValue>): String =
        items.map { (it as? ParamValue.EnumValue)?.value ?: "" }
            .sortedWith(
                compareBy { s ->
                    p.values.indexOf(s).let { if (it < 0) Int.MAX_VALUE else it }
                }
            ).joinToString(",")

    private fun renderPoolOrSni(v: ParamValue.PoolOrSni): String = when (v) {
        is ParamValue.PoolOrSni.Pool -> spec.byName[FAKE_SNI]?.poolKeyword ?: "pool"
        is ParamValue.PoolOrSni.Domain -> v.host
        is ParamValue.PoolOrSni.Wildcard -> v.raw
        is ParamValue.PoolOrSni.AppTemplate -> v.raw
    }

    /** -A: буквы профиля в порядке ядра t,r,s,c,n; p= остаётся последним
     *  токеном (v2.1, main.c:921–927). */
    private fun canonAutoProfile(raw: String): String {
        val parts = raw.split(",")
        val letters = parts.filter { it.length == 1 && it[0] in AUTO_LETTERS }
            .sortedBy { AUTO_LETTERS.indexOf(it[0]) }
        val rest = parts.filter { it !in letters }
        return (letters + rest).joinToString(",")
    }

    /** -Q: без пробелов вокруг запятой; m=N:M канонично (как есть),
     *  одиночная m=N не расширяется. */
    private fun canonTlsMod(raw: String): String =
        raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")

    private fun quoteIfNeeded(v: String): String =
        if (v.any { it.isWhitespace() }) "\"$v\"" else v

    private companion object {
        const val TAG = "StrategyParamSpace"
        const val AUTO = "auto"
        const val FAKE_SNI = "fake-sni"

        /** Порядок букв профиля авто-детекции ядра (param_space_v2.yaml,
         *  описание -A: t=T_RST, r=HTTP_LOCAT, s=TLS_ERR, c=CONNECT, n=нет). */
        const val AUTO_LETTERS = "trscn"
    }
}
