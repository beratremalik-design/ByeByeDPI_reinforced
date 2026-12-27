package io.github.romanvht.byedpi.generator.sampler

import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.constraints.ValidationResult
import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.ParamEntry
import io.github.romanvht.byedpi.generator.space.ParamSpaceSpec
import io.github.romanvht.byedpi.generator.space.ParamSpec
import io.github.romanvht.byedpi.generator.space.ParamType
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.Scope
import io.github.romanvht.byedpi.generator.space.Strategy
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import java.security.SecureRandom
import java.util.Random
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * StrategySampler (master-promt_v2 §1/§2): генерация СЛУЧАЙНЫХ стратегий,
 * 100% проходящих [StrategyConstraintEngine.validate] — критерий приёмки №2.
 *
 * МЕТОДЫ ВКЛЮЧЕНИЯ ПАРАМЕТРОВ (нюансы_v2.md п. 5 — зафиксировано):
 * - group-scope параметр включается с вероятностью weight · 0.5 (в среднем
 *   половина групп без опции X — как в реальных паках);
 * - global/server-опции: global — с вероятностью weight; server — не
 *   сэмплируются вовсе;
 * - sampling_weight 0.0 не сэмплируется (md5sig, tfo, hosts, fake-data,
 *   round, pf, структурные — нюансы п. 5); отсутствие поля => 1.0
 *   (обратная совместимость, уже применено в загрузке);
 * - SNI-шаблоны/{sni} (AppTemplate) не сэмплируются — только пул ядра и
 *   домены sni_pool; wildcard-формы (символы '?', '#', '*') не сэмплируются
 *   (сознательно: рабочие
 *   области согласованы с StrategyRandomizer/chaos).
 *
 * ПРАКТИЧНЫЕ ДИАПАЗОНЫ СЭМПЛИРОВАНИЯ (нюансы_v2.md п. 14 — границы
 * ВАЛИДАЦИИ всегда ЯДЕРНЫЕ, сэмплирование — рабочие области, согласовано
 * с StrategyRandomizer/chaos KERNEL_ARGS):
 * - ttl [4..12] (chaos: 4:12); jitter/-J [1..3]; split-jitter [1..3];
 *   tlsrec-jitter [1..3]; tlsminor [1..3]; udp-fake [0..2];
 *   buf-size [512..65535] (pattern_hint); pos [1..38], repeats {1..3};
 *   -Q m [200..700] (M ≥ N); fake-ttl-rand lo [4..8], hi [lo..12];
 *   timeout — одна секция [0.2..2.0] сек.
 * - Для остальных INT_RANGE — ядерные min..max; при размахе > 255
 *   сэмплируется [min..min+255] (равномерно по первым 256 значениям —
 *   стратегия остаётся валидной, экстремумы ядра не бесполезнее).
 *
 * ДОСТРОЙКА ПРЕДПОСЫЛОК (constraints.sampling_rules — НЕ валидация):
 * после сэмплирования для каждого правила: если `if` присутствует, а
 * предпосылки нет — достроить (для then_any — случайный элемент).
 * Group-scope `if` => предпосылка в ТУ ЖЕ группу; global `if` =>
 * group-scope предпосылка в базовую группу (индекс 0), если её нет
 * нигде (документировано). auto (group_boundary) => если ни одна группа
 * не открыта -A — открыть новую группу со сэмплированным профилем.
 *
 * КОНФЛИКТЫ: mutual_exclusions не производятся — если оба участника пары
 * выпали при сэмплировании, удаляется вхождение участника с МЕНЬШИМ
 * sampling_weight (равенство — удаляется global-участник). В v2 это пара
 * [fake-ttl-rand (0.8), ttl (1.0)] => остаётся ttl.
 *
 * [sampleValid] — до 3 попыток сэмплирования (чек-лист нюансов: «после
 * 3 неудач — принудительная достройка»); гарантированный минимум —
 * [forceMinimal] (базовая группа с одним -f).
 *
 * Детерминизм: [Random] инъекция (юнит-тесты — фиксированный seed).
 */
class StrategySampler(
    private val space: StrategyParamSpace,
    private val engine: StrategyConstraintEngine,
    private val random: Random = Random(SecureRandom().nextLong()),
) {

    val spec: ParamSpaceSpec get() = space.spec

    /** Сэмплирование стратегии, гарантированно проходящей validate(). */
    fun sampleValid(): Strategy? {
        for (attempt in 0 until ATTEMPTS) {
            val s = tryWeighted()
            if (s != null) return s
        }
        return forceMinimal()
    }

    /** Взвешенное сэмплирование без гарантии (для посева/мутаций Шага 5). */
    fun sampleWeighted(): Strategy = tryWeighted() ?: forceMinimal()

    // ------------------------------------------------------------ pipeline

    private fun tryWeighted(): Strategy? {
        val strategy = buildRandom()
        return if (engine.validate(strategy) is ValidationResult.Valid) strategy else null
    }

    /** Сборка случайной стратегии (внутренний — property-тест Шага 2
     *  проверяет 100% валидность РОВНО этой сборки). */
    internal fun buildRandom(): Strategy {
        // 1. Глобальные опции (вероятность = weight).
        val globals = ArrayList<ParamEntry>()
        for (p in spec.parameters) {
            if (p.scope != Scope.GLOBAL || p.samplingWeight <= 0.0) continue
            if (random.nextDouble() < p.samplingWeight) {
                globals.add(ParamEntry(p.name, sampleValue(p)))
            }
        }
        val globalNames = globals.map { it.name }.toSet()

        // 2. Число групп 1..4; базовая без -A, остальные со профилем -A.
        val groupCount = 1 + random.nextInt(MAX_GROUPS)
        val autoSpec = spec.byName[AUTO]
        val groups = ArrayList<MutableList<ParamEntry>>()
        val profiles = ArrayList<ParamValue.PatternValue?>()
        for (gi in 0 until groupCount) {
            groups.add(ArrayList())
            profiles.add(
                if (gi == 0 || autoSpec == null) null
                else ParamValue.PatternValue(sampleAutoProfile(autoSpec))
            )
        }

        // 3. Group-scope параметры (вероятность = weight · 0.5; нюанс п. 5).
        for (p in spec.parameters) {
            if (p.scope != Scope.GROUP || p.samplingWeight <= 0.0 || p.name == AUTO) continue
            if (random.nextDouble() >= p.samplingWeight * 0.5) continue
            val count = if (p.multi) 1 + random.nextInt(MAX_MULTI_ENTRIES) else 1
            repeat(count) {
                groups[random.nextInt(groups.size)].add(ParamEntry(p.name, sampleValue(p)))
            }
        }

        // 4. Конфликты: mutual_exclusions не производим (KDoc).
        pruneExcludedPairs(globals, groups)

        // 5. Достроение предпосылок (sampling_rules).
        completePrerequisites(globals, groups, profiles, globalNames)

        return Strategy(
            groups = groups.mapIndexed { gi, entries ->
                DesyncGroup(profiles[gi], entries.toList())
            },
            globals = globals,
        )
    }

    // ------------------------------------------------- value sampling

    /**
     * Сэмплирование значения ОДНОГО параметра (практичные диапазоны —
     * KDoc класса). private → internal (Шаг 5): переиспользуется мутацией
     * EvolutionarySearch («изменить значение вхождения» — resample из тех
     * же рабочих областей, что и посев; публичный API не расширяется).
     */
    internal fun sampleValue(p: ParamSpec): ParamValue = when (p.type) {
        ParamType.BOOL_FLAG -> ParamValue.BoolValue
        ParamType.INT_RANGE -> ParamValue.IntValue(sampleInt(p))
        ParamType.ENUM -> ParamValue.EnumValue(p.values[random.nextInt(p.values.size)])
        ParamType.MULTI_ENUM -> {
            // Непустое подмножество `values`, рендер — по порядку values.
            val shuffled = p.values.shuffled(random)
            val count = 1 + random.nextInt(shuffled.size)
            ParamValue.ListValue(shuffled.take(count).map { ParamValue.EnumValue(it) })
        }
        ParamType.PATTERN -> samplePattern(p)
        ParamType.SPECIAL -> sampleSpecial(p)
    }

    private fun sampleInt(p: ParamSpec): Long {
        val lo = p.min ?: 0L
        val hi = p.max ?: lo
        val (a, b) = PRACTICAL_INT[p.name]
            ?: if (hi - lo > 255L) lo to lo + 255L else lo to hi
        return a + random.nextInt((b - a + 1L).toInt()).toLong()
    }

    private fun samplePattern(p: ParamSpec): ParamValue = when (p.specialKind) {
        io.github.romanvht.byedpi.generator.space.SpecialKind.POS_T ->
            ParamValue.PatternValue(samplePosT(p))
        io.github.romanvht.byedpi.generator.space.SpecialKind.TLS_MOD ->
            ParamValue.PatternValue(sampleTlsMod())
        io.github.romanvht.byedpi.generator.space.SpecialKind.AUTO_PROFILE ->
            ParamValue.PatternValue(sampleAutoProfile(p))
        io.github.romanvht.byedpi.generator.space.SpecialKind.TIMEOUT_TRIPLE ->
            ParamValue.PatternValue(sampleTimeout())
        io.github.romanvht.byedpi.generator.space.SpecialKind.CFORM_CHAR ->
            ParamValue.PatternValue(sampleCform())
        else -> ParamValue.PatternValue(samplePosT(p)) // недостижимо для weight > 0
    }

    private fun sampleSpecial(p: ParamSpec): ParamValue = when (p.specialKind) {
        io.github.romanvht.byedpi.generator.space.SpecialKind.RANGE_PAIR -> {
            // fake-ttl-rand: практичный chaos-диапазон (KDoc класса).
            val lo = 4L + random.nextInt(5)
            val hi = lo + random.nextInt((12L - lo + 1L).toInt())
            ParamValue.RangePair(lo, hi)
        }
        io.github.romanvht.byedpi.generator.space.SpecialKind.POOL_OR_SNI -> {
            // Пул ядра или домен sni_pool; {sni}/wildcard не сэмплируются.
            val sni = spec.byName[FAKE_SNI]
            if (sni != null && random.nextDouble() < 0.4) {
                ParamValue.PoolOrSni.Pool
            } else {
                ParamValue.PoolOrSni.Domain(spec.sniPool[random.nextInt(spec.sniPool.size)])
            }
        }
        else -> ParamValue.PoolOrSni.Pool // недостижимо для weight > 0
    }

    /** pos_t: pos[:repeats[:skip]][+F1[F2]]; практичные: pos [1..38],
     *  repeats {1..3}; флаги — с малой вероятностью (нюансы п. 14). */
    private fun samplePosT(p: ParamSpec): String {
        val sb = StringBuilder()
        sb.append(1 + random.nextInt(38))
        if (random.nextDouble() < 0.3) sb.append(":").append(1 + random.nextInt(3))
        if (random.nextDouble() < 0.2) {
            sb.append("+").append(FLAG1[random.nextInt(FLAG1.size)])
            if (random.nextDouble() < 0.5) sb.append(FLAG2[random.nextInt(FLAG2.size)])
        }
        return sb.toString()
    }

    /** TLS_MOD: 1–2 токена r|o|m=N[:M] через запятую; m практично [200..700],
     *  M ≥ N (нюансы п. 3b/14); форм 0/1 нет. */
    private fun sampleTlsMod(): String {
        val tokens = LinkedHashSet<String>()
        val first = random.nextInt(10)
        when {
            first < 5 -> tokens.add("r")
            first < 7 -> tokens.add("o")
            else -> tokens.add(sampleM())
        }
        if (random.nextDouble() < 0.35) {
            val alt = random.nextInt(10)
            val second = when {
                alt < 5 -> "r"
                alt < 7 -> "o"
                else -> sampleM()
            }
            if (second !in tokens || second.startsWith("m=")) tokens.add(second)
        }
        return tokens.joinToString(",")
    }

    private fun sampleM(): String {
        val n = 200 + random.nextInt(501)
        return if (random.nextDouble() < 0.5) "m=$n" else "m=$n:${n + random.nextInt(701 - n)}"
    }

    /** -A: буквы t,r,s,c,n в порядке ядра; p=<float> только последним
     *  токеном (main.c:921–927). */
    private fun sampleAutoProfile(p: ParamSpec): String {
        val letters = AUTO_LETTERS.toList().shuffled(random)
            .take(1 + random.nextInt(min(3, AUTO_LETTERS.length)))
            .sortedBy { AUTO_LETTERS.indexOf(it) }
        val sb = letters.joinToString(",")
        return if (random.nextDouble() < 0.15) {
            val pri = ((1.0 + random.nextDouble() * 2.0) * 10).roundToInt() / 10.0
            "$sb,p=$pri"
        } else sb
    }

    private fun sampleTimeout(): String {
        val sec = ((0.2 + random.nextDouble() * 1.8) * 10).roundToInt() / 10.0
        return sec.toString()
    }

    /** Одиночный печатный ASCII-байт [!-~] (cform-эскейпы не сэмплируются). */
    private fun sampleCform(): String = (33 + random.nextInt(94)).toChar().toString()

    // ------------------------------------------- conflicts & prerequisites

    /** Не производить пары mutual_exclusions: удаляем участника с меньшим
     *  sampling_weight (равенство — global-участник; KDoc класса). */
    private fun pruneExcludedPairs(
        globals: MutableList<ParamEntry>,
        groups: List<MutableList<ParamEntry>>,
    ) {
        if (rulesOfPairs().isEmpty()) return
        val present = HashSet<String>()
        globals.forEach { present.add(it.name) }
        groups.forEach { g -> g.forEach { present.add(it.name) } }
        for ((a, b) in rulesOfPairs()) {
            if (a !in present || b !in present) continue
            val wa = spec.byName[a]?.samplingWeight ?: 1.0
            val wb = spec.byName[b]?.samplingWeight ?: 1.0
            val victim = when {
                wa != wb -> if (wa < wb) a else b
                spec.byName[a]?.scope == Scope.GLOBAL -> a
                else -> b
            }
            present.remove(victim)
            globals.removeAll { it.name == victim }
            groups.forEach { it.removeAll { e -> e.name == victim } }
        }
    }

    private fun rulesOfPairs(): List<Pair<String, String>> {
        val seen = LinkedHashSet<Pair<String, String>>()
        for ((a, b) in engine.rules.mutualExclusions) {
            seen.add(listOf(a, b).sorted().let { it[0] to it[1] })
        }
        return seen.toList()
    }

    /** Достроение предпосылок по sampling_rules (KDoc класса).
     *  ФИКСПОЙНТ: цель достройки может иметь СВОЮ предпосылку (правило
     *  pool-random → fake-sni, а у fake-sni своё правило → fake); повторяем
     *  проходы до стабилизации (ограничение — защита от цикла в правилах). */
    private fun completePrerequisites(
        globals: MutableList<ParamEntry>,
        groups: MutableList<MutableList<ParamEntry>>,
        profiles: MutableList<ParamValue.PatternValue?>,
        globalNames: Set<String>,
    ) {
        val anywhere = HashSet<String>(globalNames)
        groups.forEach { g -> g.forEach { anywhere.add(it.name) } }
        var changed = true
        var passes = 0
        while (changed && passes < MAX_RULE_PASSES) {
            changed = false
            passes++
            for (rule in engine.rules.samplingRules) {
                val presentIn = ruleOccurrences(rule.ifParam, globals, groups)
                if (presentIn.isEmpty()) continue
                val target = if (rule.thenAny.isNotEmpty()) {
                    rule.thenAny[random.nextInt(rule.thenAny.size)]
                } else rule.add ?: continue
                val targetSpec = spec.byName[target] ?: continue
                // Групповые предпосылки — в КАЖДУЮ группу с `if`; глобальные —
                // в базовую группу, если предпосылки нет нигде (KDoc).
                val needsGroups = spec.byName[rule.ifParam]?.scope == Scope.GROUP
                if (needsGroups) {
                    for (gi in presentIn) {
                        val names = groups[gi].map { it.name }.toSet()
                        if (target !in names) {
                            addEntry(groups[gi], targetSpec)
                            anywhere.add(target)
                            changed = true
                        }
                    }
                } else if (target !in anywhere) {
                    if (targetSpec.groupBoundary) {
                        // auto (group_boundary): открыть НОВУЮ группу со профилем -A.
                        groups.add(ArrayList())
                        profiles.add(ParamValue.PatternValue(sampleAutoProfile(targetSpec)))
                    } else {
                        addEntry(groups[0], targetSpec)
                    }
                    anywhere.add(target)
                    changed = true
                }
            }
        }
    }

    /** Индексы групп с вхождениями if-параметра; [listOf(-1)] — глобал. */
    private fun ruleOccurrences(
        ifParam: String,
        globals: List<ParamEntry>,
        groups: List<MutableList<ParamEntry>>,
    ): List<Int> {
        val scope = spec.byName[ifParam]?.scope ?: return emptyList()
        return when (scope) {
            Scope.GLOBAL, Scope.SERVER -> if (globals.any { it.name == ifParam }) listOf(-1) else emptyList()
            Scope.GROUP -> groups.indices.filter { gi -> groups[gi].any { it.name == ifParam } }
        }
    }

    private fun addEntry(into: MutableList<ParamEntry>, p: ParamSpec) {
        into.add(ParamEntry(p.name, sampleValue(p)))
    }

    /** Гарантированно валидный минимум (после 3 неудач — чек-лист нюансов). */
    private fun forceMinimal(): Strategy {
        val fake = spec.byName["fake"]
        val entry = if (fake != null) ParamEntry(fake.name, ParamValue.PatternValue("1")) else null
        val group = DesyncGroup(null, listOfNotNull(entry))
        return Strategy(listOf(group), emptyList())
    }

    private companion object {
        const val TAG = "StrategySampler"
        const val AUTO = "auto"
        const val FAKE_SNI = "fake-sni"
        const val ATTEMPTS = 3
        const val MAX_GROUPS = 4
        const val MAX_MULTI_ENTRIES = 2
        const val MAX_RULE_PASSES = 10
        const val AUTO_LETTERS = "trscn"
        val FLAG1 = charArrayOf('s', 'h', 'n')
        val FLAG2 = charArrayOf('e', 'm', 'r', 's')

        /** Практичные диапазоны (нюансы п. 14; KDoc класса). */
        val PRACTICAL_INT: Map<String, Pair<Long, Long>> = mapOf(
            "ttl" to (4L to 12L),
            "jitter" to (1L to 3L),
            "split-jitter" to (1L to 3L),
            "tlsrec-jitter" to (1L to 3L),
            "tlsminor" to (1L to 3L),
            "udp-fake" to (0L to 2L),
            "buf-size" to (512L to 65535L),
        )
    }
}
