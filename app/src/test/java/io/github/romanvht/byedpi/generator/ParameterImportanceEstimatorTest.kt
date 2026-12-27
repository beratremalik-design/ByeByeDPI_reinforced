package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.importance.ParameterImportanceEstimator
import io.github.romanvht.byedpi.generator.space.ParamEntry
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.Strategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Тесты ParameterImportanceEstimator (Шаг 5, master-promt §6, нюансы п. 12):
 * метрики (point-biserial / NMI / Spearman) на векторах с известным
 * ответом; ансамбль на синтетике с ИЗВЕСТНОЙ важностью; low-confidence
 * при n < 2·population; агрегация фичей по имени (split целиком).
 */
class ParameterImportanceEstimatorTest {

    private val est = ParameterImportanceEstimator(TestSupport.spec)

    private fun sample(features: Map<String, Pair<Double, Double>>, fitness: Double) =
        ParameterImportanceEstimator.Sample(
            features = features.mapValues { (n, pc) ->
                ParameterImportanceEstimator.FeatureStats(pc.first, pc.second)
            },
            fitness = fitness,
        )

    private fun feat(name: String, presence: Double, count: Double) =
        name to (presence to count)

    // --------------------------------------------------------- метрики

    @Test
    fun `point-biserial на векторе с известным ответом`() {
        // x=[0,0,1,1], y=[2,4,6,8]: r = 4/sqrt(1*20) = 0.894427...
        val r = est.pointBiserial(listOf(0.0, 0.0, 1.0, 1.0), listOf(2.0, 4.0, 6.0, 8.0))
        assertEquals(4.0 / sqrt(20.0), r, 1e-9)
    }

    @Test
    fun `point-biserial вырожденные ряды — ноль`() {
        assertEquals(0.0, est.pointBiserial(listOf(1.0, 1.0, 1.0), listOf(1.0, 2.0, 3.0)), 1e-9)
        assertEquals(0.0, est.pointBiserial(listOf(0.0, 1.0), listOf(5.0, 5.0)), 1e-9)
    }

    @Test
    fun `spearman монотонная связь — единица, с повторами — средние ранги`() {
        assertEquals(
            1.0, est.spearman(listOf(1.0, 2.0, 3.0, 4.0, 5.0), listOf(10.0, 20.0, 30.0, 40.0, 50.0)),
            1e-9,
        )
        // x=[1,1,2,2] (ранги 1.5,1.5,3.5,3.5) против y=[1,2,3,4]:
        // r = 4/sqrt(4*5) = 0.894427...
        assertEquals(
            4.0 / sqrt(20.0),
            est.spearman(listOf(1.0, 1.0, 2.0, 2.0), listOf(1.0, 2.0, 3.0, 4.0)),
            1e-9,
        )
    }

    @Test
    fun `NMI полная зависимость — единица, постоянный ряд — ноль`() {
        // x полностью определяется тертильным бином y (бины [0,0,1,1,2,2]).
        val perfect = est.normalizedMutualInformation(
            listOf(1.0, 1.0, 0.0, 0.0, 1.0, 1.0),
            listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0),
        )
        assertEquals(1.0, perfect, 1e-9)
        assertEquals(
            0.0,
            est.normalizedMutualInformation(listOf(1.0, 1.0, 1.0, 1.0), listOf(1.0, 2.0, 3.0, 4.0)),
            1e-9,
        )
        assertEquals(
            0.0,
            est.normalizedMutualInformation(listOf(1.0, 0.0, 1.0, 0.0), listOf(2.0, 2.0, 2.0, 2.0)),
            1e-9,
        )
    }

    // --------------------------------------------------------- ансамбль

    /**
     * Синтетика с ИЗВЕСТНОЙ важностью (критерий тестов Шага 5): f1 —
     * presence полностью определяет fitness; f2 — шум (некоррелирован);
     * f3 — «вредный» (только у низких fitness). Ожидание: f1 — топ-1,
     * f3 — выше шума, шум — последний.
     */
    @Test
    fun `ансамбль на синтетике с известной важностью — сильный сигнал наверху`() {
        // 24 образца, детерминированный «шум» (баланс 50/50, без связи с y).
        val noise = listOf(1, 0, 0, 1, 0, 1, 1, 0, 0, 1, 1, 0, 1, 0, 0, 1, 0, 1, 1, 0, 1, 0, 0, 1)
        val samples = (0 until 24).map { i ->
            val f1 = if (i % 2 == 0) 1.0 else 0.0 // присутствует у половины
            val y = if (i % 2 == 0) 0.9 else 0.1  // f1 полностью определяет fitness
            val f2 = noise[i].toDouble()          // шум: 50/50 в обеих группах
            val f3 = if (i % 2 == 0) 0.0 else 1.0 // вредный: только у низких
            sample(
                features = mapOf(
                    feat("good", f1, f1),
                    feat("noise", f2, f2),
                    feat("harmful", f3, f3),
                ),
                fitness = y,
            )
        }
        val report = est.estimate(samples, lowConfidenceThreshold = 24)
        assertFalse(report.lowConfidence) // n = 24 = 2·population(12)
        val imp = report.importance
        assertEquals(3, imp.size)
        assertTrue("все важности в [0..1]", imp.values.all { it in 0.0..1.0 })
        // good и harmful оба имеют идеальную связь (по модулю) — делят
        // верхние ранги: |point-biserial| = |spearman| = 1, NMI = 1 у обоих.
        assertEquals(0.75, imp["good"]!!, 1e-9)
        assertEquals(imp["good"], imp["harmful"])
        assertTrue(
            "полезный выше шума (${imp["good"]} vs ${imp["noise"]})",
            imp["good"]!! > imp["noise"]!!,
        )
        assertTrue(
            "вредный (по модулю) выше шума (${imp["harmful"]} vs ${imp["noise"]})",
            imp["harmful"]!! > imp["noise"]!!,
        )
        assertEquals("шум без сигнала — нулевая важность", 0.0, imp["noise"]!!, 1e-9)
    }

    @Test
    fun `low-confidence при n меньше порога и при недостатке данных`() {
        val two = listOf(
            sample(mapOf(feat("a", 1.0, 1.0)), 0.5),
            sample(mapOf(feat("a", 0.0, 0.0)), 0.2),
        )
        val report = est.estimate(two, lowConfidenceThreshold = 24)
        assertTrue(report.lowConfidence)
        // n < 2 — пустой отчёт
        val empty = est.estimate(emptyList(), lowConfidenceThreshold = 24)
        assertTrue(empty.lowConfidence)
        assertTrue(empty.importance.isEmpty())
        val single = est.estimate(two.take(1), lowConfidenceThreshold = 24)
        assertTrue(single.lowConfidence)
        assertTrue(single.importance.isEmpty())
        // порог достигнут
        val enough = est.estimate(
            List(24) { i -> sample(mapOf(feat("a", if (i % 2 == 0) 1.0 else 0.0, 1.0)), if (i % 2 == 0) 0.9 else 0.1) },
            lowConfidenceThreshold = 24,
        )
        assertFalse(enough.lowConfidence)
    }

    @Test
    fun `равные score — средний ранг, важности совпадают и в границах`() {
        // Два параметра с идентичной (нулевой) связью и один сильный.
        val samples = (0 until 12).map { i ->
            val strong = if (i < 6) 1.0 else 0.0
            val y = if (i < 6) 0.9 else 0.1
            sample(
                features = mapOf(
                    feat("strong", strong, strong),
                    feat("flat1", 1.0, 1.0), // константа — score 0 у всех метрик
                    feat("flat2", 1.0, 1.0), // такой же константный
                ),
                fitness = y,
            )
        }
        val report = est.estimate(samples, lowConfidenceThreshold = 24)
        val imp = report.importance
        assertEquals("равные score → одинаковая важность", imp["flat1"], imp["flat2"])
        assertTrue(imp["flat1"]!! < imp["strong"]!!)
        // У константных средний ранг 2.5 из 3 → (3-2.5)/2 = 0.25
        assertEquals(0.25, imp["flat1"]!!, 1e-9)
    }

    // -------------------------------------------------- извлечение фичей

    @Test
    fun `фичи по имени — split целиком, авто как параметр, глобалы`() {
        val strategy = TestSupport.space.fromCli(
            "--split-jitter 2 -An -f1 -s1+s -s2+s -s3+s -n pool",
        ) ?: error("стратегия должна парситься")
        val f = est.extractFeatures(strategy)
        // split (multi) — ТРИ вхождения, важность на уровне имени (не -s по одному)
        assertEquals(1.0, f.getValue("split").presence, 1e-9)
        assertEquals(3.0, f.getValue("split").count, 1e-9)
        // глобалы
        assertEquals(1.0, f.getValue("split-jitter").presence, 1e-9)
        // авто (профиль группы -An) — вхождение параметра "auto"
        assertEquals(1.0, f.getValue("auto").presence, 1e-9)
        assertEquals(1.0, f.getValue("auto").count, 1e-9)
        assertFalse("отсутствующего параметра в фичах нет", "oob" in f.keys)
    }

    @Test
    fun `две группы с профилями — auto count равен двум`() {
        val strategy = TestSupport.space.fromCli(
            "-An -f1 -At,r -s1+s -d2+s",
        ) ?: error("стратегия должна парситься")
        val f = est.extractFeatures(strategy)
        assertEquals(2.0, f.getValue("auto").count, 1e-9)
        assertEquals(1.0, f.getValue("fake").count, 1e-9)
    }
}
