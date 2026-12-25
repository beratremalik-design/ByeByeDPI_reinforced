package io.github.romanvht.byedpi.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты загрузчика constraints.yaml (Шаг 2): структура v2, симметризация
 * и нормализация mutual_exclusions (нюансы_v2.md п. 7), состав разделов
 * эталонного ассета.
 */
class ConstraintsLoaderTest {

    @Test
    fun versionAndSchema() {
        assertEquals("2.0", TestSupport.constraints.version)
        assertEquals(2, TestSupport.constraints.schemaVersion)
    }

    @Test
    fun requirementsAreEmptyInV2() {
        // КЛЮЧЕВОЕ ИЗМЕНЕНИЕ v2 (шапка constraints): жёсткие requirements
        // удалены — инертные опции легальны (пак S №5/№6/№7).
        assertTrue(TestSupport.constraints.requirements.isEmpty())
        assertTrue(TestSupport.constraints.requirementsAny.isEmpty())
    }

    @Test
    fun mutualExclusionsNormalizedAndSymmetric() {
        val ex = TestSupport.constraints.mutualExclusions
        // В v2 ровно ОДНА пара [fake-ttl-rand, ttl] (нюансы п. 7:
        // [fake-tls-mod, fake-sni] удалена — пак №12/№17/№21/№22).
        assertEquals(2, ex.size) // симметризация: (a,b) + (b,a)
        assertTrue(ex.contains("fake-ttl-rand" to "ttl"))
        assertTrue(ex.contains("ttl" to "fake-ttl-rand"))
    }

    @Test
    fun loaderNormalizesArbitraryPairOrder() {
        // Нормализация при загрузке: порядок в паре не важен, самопары
        // отвергаются.
        val rules = io.github.romanvht.byedpi.generator.constraints.ConstraintsLoader.parse(
            """
            version: "2.0"
            schema_version: 2
            requirements: []
            requirements_any: []
            sampling_rules: []
            mutual_exclusions:
              - [ttl, fake-ttl-rand]
            platform_rules:
              ANDROID:
                forbidden: []
            group_context_warnings: []
            semantic_warnings: []
            """.trimIndent()
        )
        assertTrue(rules.mutualExclusions.contains("fake-ttl-rand" to "ttl"))
        assertTrue(rules.mutualExclusions.contains("ttl" to "fake-ttl-rand"))
        var rejected = false
        try {
            io.github.romanvht.byedpi.generator.constraints.ConstraintsLoader.parse(
                """
                version: "2.0"
                schema_version: 2
                mutual_exclusions:
                  - [ttl, ttl]
                """.trimIndent()
            )
        } catch (e: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("самопарная запись должна отвергаться", rejected)
    }

    @Test
    fun platformRulesAndroidForbiddenEmpty() {
        // нюансы_v2.md п. 8: жёстких запретов для ANDROID в v2 НЕТ.
        val android = TestSupport.constraints.platformRules["ANDROID"]
        assertNotNull(android)
        assertTrue(android!!.forbidden.isEmpty())
    }

    @Test
    fun sectionCountsMatchAsset() {
        // Состав эталонного constraints_v2.yaml (тело ассета байт-в-байт).
        assertEquals(13, TestSupport.constraints.samplingRules.size)
        assertEquals(8, TestSupport.constraints.groupContextWarnings.size)
        assertEquals(14, TestSupport.constraints.semanticWarnings.size)
    }

    @Test
    fun samplingRulesHaveAddXorThenAny() {
        for (rule in TestSupport.constraints.samplingRules) {
            assertTrue("правило ${rule.ifParam}: add XOR then_any",
                (rule.add == null) != rule.thenAny.isEmpty())
        }
    }

    @Test
    fun groupContextWarningTemplateHasGroupPlaceholder() {
        // Текст с номером группы: «%1» подставляется движком.
        for (rule in TestSupport.constraints.groupContextWarnings) {
            assertTrue("правило ${rule.ifParam}: текст без %1", "%1" in rule.warning)
        }
    }
}
