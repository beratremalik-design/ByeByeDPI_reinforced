package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.constraints.ConstraintRulesSpec
import io.github.romanvht.byedpi.generator.constraints.SemanticWarningRule
import io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine
import io.github.romanvht.byedpi.generator.constraints.ValidationResult
import io.github.romanvht.byedpi.generator.constraints.WarningKind
import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.ParamEntry
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.Strategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты StrategyConstraintEngine (Шаг 2, master-promt §2): mutual
 * exclusions в обе стороны; платформа ANDROID forbidden пусто (md5sig/tfo —
 * Valid + warnings); дубликаты скаляров; group_context_warnings как
 * НЕ-ошибки; semantic_warnings when_value_* (AND при нескольких);
 * validateCli; «пустые» группы-перехватчики легальны.
 */
class StrategyConstraintEngineTest {

    private fun validateCli(cli: String) = TestSupport.engine.validateCli(cli)

    private fun warningsOf(result: ValidationResult, kind: WarningKind? = null) =
        result.warnings.filter { kind == null || it.kind == kind }

    // ---------------------------------------------- mutual_exclusions

    @Test
    fun mutualExclusionBothDirections() {
        // Глобальный fake-ttl-rand + ttl в группе — отвергается в любом
        // порядке токенов (нормализация пары при загрузке).
        for (cli in listOf(
            "--fake-ttl-rand 4:12 -An -t 5",   // rand раньше ttl
            "-An -t 5 --fake-ttl-rand 4:12",   // ttl раньше rand
            "--fake-ttl-rand 4 -An -t 255",    // одиночная форма rand
        )) {
            val r = validateCli(cli)
            assertTrue("ожидался Invalid для: $cli", r is ValidationResult.Invalid)
            assertTrue(
                (r as ValidationResult.Invalid).reasons.any { "fake-ttl-rand" in it && "ttl" in it }
            )
        }
    }

    @Test
    fun mutualExclusionMembersSeparatelyValid() {
        // Каждый участник по отдельности — валиден (пак №2/№5 с -t; №9/№16
        // с rand — реальные стратегии).
        assertTrue(validateCli("-An -t 5 -f 1") is ValidationResult.Valid)
        assertTrue(validateCli("--fake-ttl-rand 4:12 -An -f 1") is ValidationResult.Valid)
    }

    // ---------------------------------------------- platform rules

    @Test
    fun platformAndroidForbiddenEmpty() {
        assertTrue(TestSupport.constraints.platformRules["ANDROID"]!!.forbidden.isEmpty())
    }

    @Test
    fun md5sigAndTfoAreValidWithSemanticWarnings() {
        // нюансы п. 8: -S парсится и валидируется как Valid + warning;
        // запрет v1 делал невалидными реальные пак №5/№7.
        val r = validateCli("-An -S -f 1")
        assertTrue(r is ValidationResult.Valid)
        assertTrue("md5sig" in warningsOf(r, WarningKind.SEMANTIC).map { it.param })

        val r2 = validateCli("--tfo -An -f 1")
        assertTrue(r2 is ValidationResult.Valid)
        assertTrue("tfo" in warningsOf(r2, WarningKind.SEMANTIC).map { it.param })
    }

    // ---------------------------------------------- дубликаты скаляров

    @Test
    fun duplicateScalarSameValueAllowed() {
        // РЕШЕНИЕ (ЖУРНАЛ S2): одинаковое значение — легально (ядро
        // перезаписывает последним, поведение детерминировано).
        assertTrue(validateCli("-An -t 5 -t 5") is ValidationResult.Valid)
        assertTrue(
            validateCli("-An --fake-ttl-rand 4:12 --fake-ttl-rand 4:12")
                is ValidationResult.Valid
        )
    }

    @Test
    fun duplicateScalarDifferentValuesRejected() {
        // РЕШЕНИЕ (ЖУРНАЛ S2): разные значения одного скаляра в одном
        // контейнере — Invalid (неоднозначное намерение). В 52 реальных
        // стратегиях таких дубликатов нет — регрессия не затронута.
        val r = validateCli("-An -t 5 -t 12")
        assertTrue(r is ValidationResult.Invalid)
        assertTrue((r as ValidationResult.Invalid).reasons.any { "'ttl'" in it })

        val rg = validateCli("-An --fake-ttl-rand 4:12 --fake-ttl-rand 6:15")
        assertTrue(rg is ValidationResult.Invalid)
    }

    @Test
    fun duplicatesAllowedAcrossDifferentGroups() {
        // Контейнер — группа: одинаковый параметр в РАЗНЫХ группах легален
        // (это разные desync_params ядра).
        assertTrue(validateCli("-An -t 5 -Ar -t 8") is ValidationResult.Valid)
    }

    @Test
    fun multiAndAccumulateExemptFromDuplicateRule() {
        // multi (parts[]) и accumulate (-Q — «повторные разрешены, накопление
        // ядра», master-promt §1) не скаляры: разные значения легальны.
        assertTrue(validateCli("-An -s 1 -s 3:2 -d 5") is ValidationResult.Valid)
        assertTrue(validateCli("-An -f 1 -Q r -Q m=300:500") is ValidationResult.Valid)
    }

    // ---------------------------------------- group_context_warnings

    @Test
    fun groupContextWarningNotAnError() {
        // «-t без -f в группе» — Valid + GROUP_CONTEXT (инертная ручка).
        val r = validateCli("-An -t 5")
        assertTrue(r is ValidationResult.Valid)
        val ctx = warningsOf(r, WarningKind.GROUP_CONTEXT)
        assertEquals(1, ctx.size)
        assertEquals("ttl", ctx[0].param)
        assertEquals(1, ctx[0].groupIndex)
        assertTrue(ctx[0].text.startsWith("группа 1:"))
    }

    @Test
    fun groupContextBaseGroupIndexZero() {
        // Базовая группа (без -A) имеет индекс 0 (эталон).
        val r = validateCli("-t 5")
        assertTrue(r is ValidationResult.Valid)
        val ctx = warningsOf(r, WarningKind.GROUP_CONTEXT)
        assertEquals(1, ctx.size)
        assertEquals(0, ctx[0].groupIndex)
    }

    @Test
    fun noGroupContextWarningWhenPrerequisitePresent() {
        assertTrue(warningsOf(validateCli("-An -f 1 -t 5"), WarningKind.GROUP_CONTEXT).isEmpty())
    }

    @Test
    fun emptyInterceptorGroupsAreLegal() {
        // Финальные группы паков («-As -J 3 -S -a1» без parts) — намеренные
        // перехватчики: Valid с предупреждениями, НЕ Invalid (master-promt §2).
        val r = validateCli("-As -J 3 -S -a1")
        assertTrue(r is ValidationResult.Valid)
        val ctx = warningsOf(r, WarningKind.GROUP_CONTEXT)
        // группа 1: -J без parts; -S без -f (инертны в перехватчике)
        assertEquals(2, ctx.size)
        assertTrue(ctx.all { it.groupIndex == 1 })
    }

    // -------------------------------------------- semantic_warnings

    @Test
    fun semanticWhenValueIncludesMultiEnum() {
        // proto (-K) с элементом «u» — правило срабатывает; без «u» — нет.
        val withU = validateCli("-An -K t,u")
        assertTrue("proto" in warningsOf(withU, WarningKind.SEMANTIC).map { it.param })
        val withoutU = validateCli("-An -K t,h")
        assertTrue("proto" !in warningsOf(withoutU, WarningKind.SEMANTIC).map { it.param })
    }

    @Test
    fun semanticWhenValueIncludesSubstringOfPattern() {
        // fake-tls-mod: when_value_includes "m=" по каноническому рендеру.
        val withM = validateCli("-An -f 1 -Q r,m=1:2")
        val params = warningsOf(withM, WarningKind.SEMANTIC).map { it.param }
        assertEquals(2, params.count { it == "fake-tls-mod" }) // безусловное + m=
        val withoutM = validateCli("-An -f 1 -Q r")
        assertEquals(
            1, warningsOf(withoutM, WarningKind.SEMANTIC).count { it.param == "fake-tls-mod" }
        )
    }

    @Test
    fun semanticWhenValueIncludesAutoProfile() {
        // auto: «p=» — приоритет ПРЕДЫДУЩЕЙ группы (нюансы п. 6b).
        // Внимание: безусловное правило auto срабатывает для КАЖДОГО профиля
        // -A (здесь их два: «n» и «t,p=1.5»), правило p= — только для
        // второго.
        val withP = validateCli("-An -A t,p=1.5")
        val params = warningsOf(withP, WarningKind.SEMANTIC).map { it.param }
        assertEquals(3, params.count { it == "auto" }) // 2 безусловных + p=
        val withoutP = validateCli("-An -A t,r")
        assertEquals(2, warningsOf(withoutP, WarningKind.SEMANTIC).count { it.param == "auto" })
    }

    @Test
    fun semanticWarningSkipsInactiveValue() {
        // Активность значения: пустой MULTI_ENUM — не активен (нюансы п. 4b).
        val strategy = Strategy(
            groups = listOf(
                DesyncGroup(
                    null,
                    listOf(ParamEntry("proto", ParamValue.ListValue(emptyList()))),
                )
            )
        )
        val result = TestSupport.engine.validate(strategy)
        assertTrue(warningsOf(result, WarningKind.SEMANTIC).none { it.param == "proto" })
    }

    @Test
    fun semanticMultipleWhenConditionsAreAnd() {
        // Несколько when_* — AND (нюансы п. 4b): синтетическое правило с
        // when_value_equals + when_value_includes на программной модели
        // (ассет не меняется).
        val synthetic = ConstraintRulesSpec(
            version = "test", schemaVersion = 2,
            requirements = emptyList(), requirementsAny = emptyList(),
            samplingRules = emptyList(), mutualExclusions = emptySet(),
            platformRules = emptyMap(), groupContextWarnings = emptyList(),
            semanticWarnings = listOf(
                SemanticWarningRule(
                    ifParam = "fake-tls-mod",
                    warning = "тест AND: рендер равен r,m=1:2 И содержит m=",
                    whenValueEquals = "r,m=1:2",
                    whenValueIncludes = "m=",
                    whenValueIsTemplate = null,
                )
            ),
        )
        val engine = StrategyConstraintEngine(TestSupport.space, synthetic)
        val hit = TestSupport.space.fromCli("-An -f 1 -Q r,m=1:2")!!
        assertEquals(
            1, engine.validate(hit).warnings.filter { it.param == "fake-tls-mod" }.size
        )
        // Рендер другой → when_value_equals не совпал → правило молчит.
        val miss = TestSupport.space.fromCli("-An -f 1 -Q r,m=2:2")!!
        assertEquals(
            0, engine.validate(miss).warnings.filter { it.param == "fake-tls-mod" }.size
        )
    }

    @Test
    fun semanticAppTemplateOnlyForTemplateType() {
        // when_value_is_template: только AppTemplate ('{sni}'); wildcard и
        // домен — не template (нюансы п. 2/4b, v2.1).
        val synthetic = ConstraintRulesSpec(
            version = "test", schemaVersion = 2,
            requirements = emptyList(), requirementsAny = emptyList(),
            samplingRules = emptyList(), mutualExclusions = emptySet(),
            platformRules = emptyMap(), groupContextWarnings = emptyList(),
            semanticWarnings = listOf(
                SemanticWarningRule(
                    ifParam = "fake-sni",
                    warning = "тест: шаблон приложения",
                    whenValueEquals = null,
                    whenValueIncludes = null,
                    whenValueIsTemplate = "true",
                )
            ),
        )
        val engine = StrategyConstraintEngine(TestSupport.space, synthetic)
        fun sni(v: ParamValue.PoolOrSni) = Strategy(
            groups = listOf(DesyncGroup(null, listOf(ParamEntry("fake-sni", v))))
        )
        assertEquals(
            1, engine.validate(sni(ParamValue.PoolOrSni.AppTemplate("{sni}")))
                .warnings.filter { it.param == "fake-sni" }.size
        )
        assertEquals(
            0, engine.validate(sni(ParamValue.PoolOrSni.Wildcard("*.example.org")))
                .warnings.filter { it.param == "fake-sni" }.size
        )
        assertEquals(
            0, engine.validate(sni(ParamValue.PoolOrSni.Domain("ya.ru")))
                .warnings.filter { it.param == "fake-sni" }.size
        )
    }

    // ------------------------------------------------ validateCli

    @Test
    fun validateCliRejectsParseErrors() {
        val r = validateCli("--no-such-flag 5")
        assertTrue(r is ValidationResult.Invalid)
        assertTrue((r as ValidationResult.Invalid).reasons.any { "неизвестный флаг" in it })
    }

    @Test
    fun validateCliValidLine() {
        val r = validateCli("-An -f 1+s -s 1+s")
        assertTrue(r is ValidationResult.Valid)
    }

    @Test
    fun reasonsAndWarningsCoexist() {
        // Warnings вычисляются и для Invalid (не блокируются ошибкой).
        val r = validateCli("--fake-ttl-rand 4:12 -An -t 5")
        assertTrue(r is ValidationResult.Invalid)
        assertNotNull((r as ValidationResult.Invalid).warnings)
    }
}
