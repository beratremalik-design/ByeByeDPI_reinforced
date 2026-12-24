package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.generator.space.ParamSpaceLoader
import io.github.romanvht.byedpi.generator.space.ParamSpaceSpec
import io.github.romanvht.byedpi.generator.space.ParseOutcome
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import java.io.File
import java.util.Base64

/** Общая инфраструктура тестов генератора: доступ к ассету (JVM), паки и
 *  порт эталонного стенда validate_v2_packs.py (регрессия 52/52). */
object TestSupport {

    /** Пространство из АССЕТ-копии (тот же файл, что упакуется в APK). */
    val space: StrategyParamSpace by lazy {
        StrategyParamSpace(ParamSpaceLoader.parse(assetText()))
    }

    val spec: ParamSpaceSpec get() = space.spec

    fun assetText(): String {
        val f = File("src/main/assets/generator/param_space.yaml")
        val path = if (f.exists()) f
        else generateSequence(File(".").absoluteFile) { it.parentFile }
            .take(5)
            .map { File(it, "app/src/main/assets/generator/param_space.yaml") }
            .firstOrNull { it.exists() }
            ?: throw IllegalStateException("не найден assets/generator/param_space.yaml")
        return path.readText(Charsets.UTF_8)
    }

    /** Стратегии legacy 30 — открытый текст из эталонного пака (фикстура). */
    val legacy30: List<Pair<String, String>> by lazy {
        val text = javaClass.getResourceAsStream("/generator/default_pack_30.txt")!!
            .readBytes().toString(Charsets.UTF_8)
        text.lines().filter { it.isNotBlank() }
            .mapIndexed { i, l -> "legacy ${i + 1}" to l.trim() }
    }

    /**
     * Стратегии пака S (22) — decode в рантайме (вопрос №2, решение S1):
     * производственные блоб и XOR-логика DefaultStrategyPack
     * (B64 + xorMask), Base64 — java.util (на JVM; android.util.Base64
     * недоступен; NO_WRAP-эквивалент). Кросс-сверка с эталонным списком
     * показала 22/22 совпадение строк; строки РАСШИФРОВКИ в репо не
     * хардкодятся (КОНФИДЕНЦИАЛЬНО).
     */
    val packS22: List<Pair<String, String>> by lazy {
        val raw = Base64.getDecoder().decode(DefaultStrategyPack.B64)
        val text = String(DefaultStrategyPack.xorMask(raw), Charsets.UTF_8)
        text.split('\n').filter { it.isNotBlank() }
            .mapIndexed { i, l -> "S №${i + 1}" to l.trim() }
    }

    /** Все 52 (22 пак S + 30 legacy) в эталонном порядке меток. */
    val all52: List<Pair<String, String>> get() = packS22 + legacy30

    // ------------------------------------------------ порт стенда (эталон)

    /** Контекстные требования «X без Y в группе» (инертные ручки — легальны,
     *  предупреждение, НЕ ошибка). Порт GROUP_REQUIRE эталона; в Шаге 2 эти
     *  правила переезжают в constraints.yaml (group_context_warnings). */
    private val GROUP_REQUIRE = mapOf(
        "fake-sni" to "fake", "fake-tls-mod" to "fake", "md5sig" to "fake",
        "fake-offset" to "fake", "fake-data" to "fake", "ttl" to "fake",
    )

    /** Порт GROUP_REQ_ANY эталона (OR-вариант). */
    private val GROUP_REQ_ANY = mapOf(
        "oob-data" to listOf("oob", "disoob"),
        "jitter" to listOf("split", "disorder", "oob", "disoob", "fake"),
    )

    /**
     * Порт эталонной validate_line: жёсткие ошибки (неизвестный флаг,
     * битое значение, исключение fake-ttl-rand × ttl) + контекстные
     * предупреждения групп. Возвращает (errors, warnings).
     */
    fun validateLine(line: String): Pair<List<String>, List<String>> {
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        when (val outcome = space.parseDetailed(line)) {
            is ParseOutcome.Failure -> return outcome.errors to warnings
            is ParseOutcome.Success -> {
                val strategy = outcome.strategy
                // Жёсткое исключение v2 (constraints: mutual_exclusions).
                val hasFakeTtlRand = strategy.globals.any { it.name == "fake-ttl-rand" }
                val hasTtl = strategy.groups.any { g -> g.entries.any { it.name == "ttl" } }
                if (hasFakeTtlRand && hasTtl) {
                    errors.add("стратегия: fake-ttl-rand вместе с ttl (жёсткое исключение v2)")
                }
                // Контекстные предупреждения групп (не ошибки).
                strategy.groups.forEachIndexed { gi, g ->
                    val names = g.entries.map { it.name }.toSet()
                    for ((req, needs) in GROUP_REQUIRE) {
                        if (req in names && needs !in names) {
                            warnings.add("группа $gi: $req без $needs (инертна в группе)")
                        }
                    }
                    for ((req, opts) in GROUP_REQ_ANY) {
                        if (req in names && opts.none { it in names }) {
                            warnings.add("группа $gi: $req без любого из $opts (инертна в группе)")
                        }
                    }
                }
                return errors to warnings
            }
        }
    }
}
