package io.github.romanvht.byedpi.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты согласованности спек (нюансы_v2.md п. 4, 7):
 * - каждое локальное requires/requires_any имеет эквивалент в
 *   constraints.sampling_rules (направление 1 — обязательное);
 * - каждое правило сэмплера ссылается на существующие параметры, а для
 *   параметра с непустыми requires/requires_any — совпадает с ними
 *   (направление 2 — полнота правил);
 * - локальные conflicts param_space ↔ mutual_exclusions constraints —
 *   В ОБЕ СТОРОНЫ (нюансы п. 7).
 */
class ConsistencyTest {

    // --------------------------------- requires ↔ sampling_rules

    @Test
    fun everyRequiresHasEquivalentSamplingRule() {
        // Направление 1 (нюансы п. 4, «Проверка»).
        val rules = TestSupport.constraints.samplingRules
        for (p in TestSupport.spec.parameters) {
            if (p.requires.isNotEmpty()) {
                val rule = rules.firstOrNull { it.ifParam == p.name }
                assertNotNull("параметр ${p.name}: нет правила сэмплера", rule)
                assertEquals("параметр ${p.name}: add правила != requires",
                    p.requires.single(), rule!!.add)
            }
            if (p.requiresAny.isNotEmpty()) {
                val rule = rules.firstOrNull { it.ifParam == p.name }
                assertNotNull("параметр ${p.name}: нет правила сэмплера (any)", rule)
                assertEquals("параметр ${p.name}: then_any != requires_any",
                    p.requiresAny.toSet(), rule!!.thenAny.toSet())
            }
        }
    }

    @Test
    fun everySamplingRuleConsistentWithSpec() {
        // Направление 2: параметры правил существуют; для параметра с
        // непустыми requires/requires_any правило совпадает.
        for (rule in TestSupport.constraints.samplingRules) {
            assertNotNull(
                "правило ${rule.ifParam}: параметр не существует",
                TestSupport.spec.byName[rule.ifParam],
            )
            rule.add?.let {
                assertNotNull("правило ${rule.ifParam}: add '$it' не существует",
                    TestSupport.spec.byName[it])
            }
            for (t in rule.thenAny) {
                assertNotNull("правило ${rule.ifParam}: then_any '$t' не существует",
                    TestSupport.spec.byName[t])
            }
            val p = TestSupport.spec.byName[rule.ifParam]!!
            if (p.requires.isNotEmpty()) {
                assertEquals("правило ${rule.ifParam}: add != requires",
                    p.requires.single(), rule.add)
            }
            if (p.requiresAny.isNotEmpty()) {
                assertEquals("правило ${rule.ifParam}: then_any != requires_any",
                    p.requiresAny.toSet(), rule.thenAny.toSet())
            }
        }
    }

    // -------------------------- локальные conflicts ↔ mutual_exclusions

    @Test
    fun localConflictsMatchMutualExclusionsBothWays() {
        // Нюансы п. 7: consistency_check в обе стороны.
        val local = HashSet<Pair<String, String>>()
        for (p in TestSupport.spec.parameters) {
            for (other in p.conflicts) {
                local.add(listOf(p.name, other).sorted().let { it[0] to it[1] })
            }
        }
        val global = TestSupport.constraints.mutualExclusions
            .map { (a, b) -> listOf(a, b).sorted().let { it[0] to it[1] } }
            .toSet()
        // В обе стороны: каждая пара локального conflicts — в mutual
        // exclusions и наоборот.
        assertEquals("локальные conflicts != mutual_exclusions", local, global)
        // Симметрия локальных conflicts (a→b влечёт b→a).
        for ((a, b) in local) {
            assertTrue("конфликт $a→$b несимметричен", b in (
                TestSupport.spec.byName[a]?.conflicts ?: emptyList()))
            assertTrue("конфликт $b→$a несимметричен", a in (
                TestSupport.spec.byName[b]?.conflicts ?: emptyList()))
        }
    }

    @Test
    fun excludedPairsAreReallyIncompatible() {
        // Обоснование единственной пары v2 (шапка constraints): rand
        // полностью перекрывает -t (conn_fake_ttl не читает dp->ttl).
        assertTrue(TestSupport.constraints.mutualExclusions.contains("ttl" to "fake-ttl-rand"))
        assertTrue("fake-ttl-rand" in TestSupport.spec.byName["ttl"]!!.conflicts)
        assertTrue("ttl" in TestSupport.spec.byName["fake-ttl-rand"]!!.conflicts)
    }
}
