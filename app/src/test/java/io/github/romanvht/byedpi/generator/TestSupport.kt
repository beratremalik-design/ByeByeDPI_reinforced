package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.generator.constraints.ConstraintRulesSpec
import io.github.romanvht.byedpi.generator.constraints.ConstraintsLoader
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.constraints.WarningKind
import io.github.romanvht.byedpi.generator.space.ParamSpaceLoader
import io.github.romanvht.byedpi.generator.space.ParamSpaceSpec
import io.github.romanvht.byedpi.generator.space.ParseOutcome
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import java.io.File
import java.util.Base64

/** Общая инфраструктура тестов генератора: доступ к ассетам (JVM), паки,
 *  движок валидации Шага 2 и порт эталонного стенда validate_v2_packs.py
 *  (регрессия 52/52). */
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

    /** Текст ассета constraints (та же схема путей, что [assetText]). */
    fun constraintsAssetText(): String {
        val f = File("src/main/assets/generator/constraints.yaml")
        val path = if (f.exists()) f
        else generateSequence(File(".").absoluteFile) { it.parentFile }
            .take(5)
            .map { File(it, "app/src/main/assets/generator/constraints.yaml") }
            .firstOrNull { it.exists() }
            ?: throw IllegalStateException("не найден assets/generator/constraints.yaml")
        return path.readText(Charsets.UTF_8)
    }

    /** Правила constraints из АССЕТ-копии (Шаг 2). */
    val constraints: ConstraintRulesSpec by lazy {
        ConstraintsLoader.parse(constraintsAssetText())
    }

    /** Движок валидации над ассет-копиями обоих YAML. */
    val engine: StrategyConstraintEngine by lazy {
        StrategyConstraintEngine(space, constraints)
    }

    /** Стратегии legacy 30 — открытый текст из эталонного пака (фикстура). */
    val legacy30: List<Pair<String, String>> by lazy {
        val text = javaClass.getResourceAsStream("/generator/default_pack_30.txt")!!
            .readBytes().toString(Charsets.UTF_8)
        text.lines().filter { it.isNotBlank() }
            .mapIndexed { i, l -> "legacy ${i + 1}" to l.trim() }
    }

    /**
     * Реальные X2-отчёты пользователя — фикстуры Шага 3 (вопрос №3 закрыт:
     * архив test_result.zip, 2026-12-25/26, Ростелеком/Wi-Fi).
     * Имена: x2_report_A1_full.txt (полный runX2Single, 2 прогона,
     * чекер+проба+DNS), x2_report_A1_youtubei.txt (youtubei FAIL —
     * строка-подсказка «→ …» после пробы), x2_report_custom.txt
     * («Своя стратегия+chaos», 11/27), x2_pack_excerpt.txt (выборка
     * runX2FullPack: A1+B4+C10 × 2 прогона, без секций пробы/DNS).
     */
    fun x2Report(name: String): String =
        javaClass.getResourceAsStream("/generator/x2/$name")!!
            .readBytes().toString(Charsets.UTF_8)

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

    // Контекстные правила с Шага 2 живут в constraints.yaml
    // (group_context_warnings) и вычисляются движком — TestSupport больше
    // не хранит порт GROUP_REQUIRE/GROUP_REQ_ANY (перенос завершён в S2).

    /**
     * Порт эталонной validate_line: жёсткие ошибки (неизвестный флаг,
     * битое значение, исключение fake-ttl-rand × ttl) + контекстные
     * предупреждения групп. Возвращает (errors, warnings).
     * ПАРИТЕТ С ЭТАЛОНОМ: считаются ТОЛЬКО GROUP_CONTEXT-предупреждения
     * (semantic_warnings эталон не считает; статистика 54 — по ctx).
     */
    fun validateLine(line: String): Pair<List<String>, List<String>> {
        return when (val outcome = space.parseDetailed(line)) {
            is ParseOutcome.Failure -> outcome.errors to emptyList()
            is ParseOutcome.Success -> when (val result = engine.validate(outcome.strategy)) {
                is io.github.romanvht.byedpi.generator.constraints.ValidationResult.Invalid ->
                    result.reasons to result.warnings
                        .filter { it.kind == WarningKind.GROUP_CONTEXT }
                        .map { it.text }
                is io.github.romanvht.byedpi.generator.constraints.ValidationResult.Valid ->
                    emptyList<String>() to result.warnings
                        .filter { it.kind == WarningKind.GROUP_CONTEXT }
                        .map { it.text }
            }
        }
    }
}
