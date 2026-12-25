package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.constraints.ValidationResult
import io.github.romanvht.byedpi.generator.constraints.WarningKind
import io.github.romanvht.byedpi.generator.sampler.StrategySampler
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.Scope
import io.github.romanvht.byedpi.generator.space.Strategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Тесты StrategySampler (Шаг 2): property-тест «100% сэмплированных
 * стратегий проходят validate()» (N ≥ 500, seed фиксирован — детерминизм);
 * weight 0.0 / server-scope / {sni} не сэмплируются; достройка предпосылок
 * sampling_rules (инертных ручек у сгенерированных НЕТ — нюансы п. 4).
 */
class StrategySamplerTest {

    /** Фиксированный seed — детерминизм (ПЛАН S2: «seed фиксирован»). */
    private fun sampler(seed: Long) = StrategySampler(
        TestSupport.space, TestSupport.engine, Random(seed)
    )

    // -------------------------------------------- property (критерий №2)

    @Test
    fun sampledStrategies100PercentValid_N1000() {
        val s = sampler(0xC0FFEE)
        repeat(1000) { i ->
            val strategy = s.buildRandom() // сборка ДО фолбэка — честный критерий
            val result = TestSupport.engine.validate(strategy)
            assertTrue(
                "сэмпл #$i невалиден: " +
                    (result as? ValidationResult.Invalid)?.reasons?.joinToString("; "),
                result is ValidationResult.Valid,
            )
        }
    }

    @Test
    fun sampledStrategiesHaveNoGroupContextWarnings() {
        // Достроение sampling_rules: у сгенерированных инертных ручек НЕТ
        // (нюансы_v2.md п. 4, «Проверка»).
        val s = sampler(0xC0FFEE)
        repeat(500) { i ->
            val result = TestSupport.engine.validate(s.buildRandom())
            val ctx = result.warnings.filter { it.kind == WarningKind.GROUP_CONTEXT }
            assertTrue("сэмпл #$i: недостроенные предпосылки: ${ctx.map { it.text }}", ctx.isEmpty())
        }
    }

    @Test
    fun determinismWithFixedSeed() {
        val a = sampler(42)
        val b = sampler(42)
        repeat(50) {
            assertEquals(
                TestSupport.space.toCli(a.buildRandom()),
                TestSupport.space.toCli(b.buildRandom()),
            )
        }
    }

    @Test
    fun sampleValidNeverNullAndValid() {
        val s = sampler(7)
        repeat(100) {
            val strategy = s.sampleValid()
            assertNotNull(strategy)
            assertTrue(TestSupport.engine.validate(strategy!!) is ValidationResult.Valid)
        }
    }

    // --------------------------------- weight 0.0 / server / шаблоны

    @Test
    fun weightZeroAndServerAndTemplatesNotSampled() {
        // weight 0.0 (md5sig, tfo, hosts, fake-data, round, pf, auto-mode,
        // структурные — нюансы п. 5), server-scope, SNI-шаблон {sni} —
        // никогда не в сэмплированных стратегиях.
        val neverNames = TestSupport.spec.parameters
            .filter { it.samplingWeight <= 0.0 || it.scope == Scope.SERVER }
            .map { it.name }.toSet()
        assertTrue("md5sig" in neverNames && "tfo" in neverNames && "hosts" in neverNames)

        val s = sampler(0xBEEF)
        repeat(500) {
            val strategy = s.buildRandom()
            val names = strategy.globals.map { it.name } +
                strategy.groups.flatMap { g -> g.entries.map { it.name } }
            assertTrue(
                "weight-0/server просочился: ${names intersect neverNames}",
                names.none { it in neverNames },
            )
            // {sni} и wildcard не сэмплируются: значения -n — пул или домены пула.
            for (g in strategy.groups) {
                for (e in g.entries.filter { it.name == "fake-sni" }) {
                    assertTrue(e.value is ParamValue.PoolOrSni.Pool ||
                        e.value is ParamValue.PoolOrSni.Domain)
                }
            }
            // server-опций нет в globals (scope GLOBAL только).
            assertTrue(strategy.globals.all {
                TestSupport.spec.byName[it.name]!!.scope == Scope.GLOBAL
            })
        }
    }

    // ------------------------------------- достройка (sampling_rules)

    @Test
    fun prerequisitesCompletedSameGroup() {
        // ttl → fake; oob-data → oob|disoob; jitter → любая part — В ТУ ЖЕ
        // группу (нюансы п. 4: group-scope — в ту же группу).
        val s = sampler(0x5EED)
        var sawTtl = false; var sawOobData = false; var sawJitter = false
        repeat(500) {
            val strategy = s.buildRandom()
            strategy.groups.forEach { g ->
                val names = g.entries.map { it.name }.toSet()
                if ("ttl" in names) {
                    sawTtl = true
                    assertTrue("ttl без fake", "fake" in names)
                }
                if ("oob-data" in names) {
                    sawOobData = true
                    assertTrue("oob-data без oob/disoob",
                        ("oob" in names) || ("disoob" in names))
                }
                if ("jitter" in names) {
                    sawJitter = true
                    assertTrue(
                        "jitter без parts",
                        listOf("split", "disorder", "oob", "disoob", "fake").any { it in names },
                    )
                }
                if ("fake-sni" in names) assertTrue("fake-sni без fake", "fake" in names)
                if ("fake-tls-mod" in names) assertTrue("fake-tls-mod без fake", "fake" in names)
                if ("fake-offset" in names) assertTrue("fake-offset без fake", "fake" in names)
                if ("split-jitter" in strategy.globals.map { it.name }) {
                    assertTrue("split-jitter без split где-либо",
                        strategy.groups.any { g2 -> g2.entries.any { it.name == "split" } })
                }
                if ("tlsrec-jitter" in strategy.globals.map { it.name }) {
                    assertTrue("tlsrec-jitter без tlsrec где-либо",
                        strategy.groups.any { g2 -> g2.entries.any { it.name == "tlsrec" } })
                }
                if ("fake-ttl-rand" in strategy.globals.map { it.name }) {
                    assertTrue("fake-ttl-rand без fake где-либо",
                        strategy.groups.any { g2 -> g2.entries.any { it.name == "fake" } })
                }
            }
        }
        // За 500 сэмплов все три «сложных» правила реально покрываются.
        assertTrue(sawTtl); assertTrue(sawOobData); assertTrue(sawJitter)
    }

    @Test
    fun mutualExclusionsNeverProduced() {
        // Сэмплер не производит пары mutual_exclusions (ttl × fake-ttl-rand).
        val s = sampler(0xD1CE)
        repeat(500) {
            val strategy = s.buildRandom()
            val hasRand = strategy.globals.any { it.name == "fake-ttl-rand" }
            val hasTtl = strategy.groups.any { g -> g.entries.any { it.name == "ttl" } }
            assertTrue("сэмплер произвёл fake-ttl-rand + ttl", !(hasRand && hasTtl))
        }
    }

    @Test
    fun toCliRoundTripPreservesValidity() {
        // Канонизация (Шаг 1) не ломает валидность (Шаг 2).
        val s = sampler(0x1111)
        repeat(200) {
            val strategy = s.buildRandom()
            val cli = TestSupport.space.toCli(strategy)
            val reparsed = TestSupport.space.fromCli(cli)
            assertNotNull("toCli не репарсится: $cli", reparsed)
            assertTrue(
                TestSupport.engine.validateCli(cli) is ValidationResult.Valid,
            )
        }
    }
}
