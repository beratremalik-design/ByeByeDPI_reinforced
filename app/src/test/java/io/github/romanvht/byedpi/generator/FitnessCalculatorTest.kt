package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator.FitnessConfig
import io.github.romanvht.byedpi.generator.x2.X2Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты FitnessCalculator (Шаг 3): формула master-promt §3 —
 * fitness = (w_https·https + w_video·videoStart)·(0.5+0.5·stability)
 * − λ·latencyMs/1000 — с нормировкой на долю присутствующих слагаемых
 * (грилинг B2/B4: null-слагаемые выпадают, итог масштабируется).
 * Ожидаемые значения записаны ТОЙ ЖЕ формулой явно — читаемость/документация.
 */
class FitnessCalculatorTest {

    // ----------------------------------------------------- полные данные

    @Test
    fun fitnessOfFullA1Report() {
        // A1 полный: https=1.0, video=1.0 (оба слагаемых), stability=1−1/27,
        // latency=286 мс → base=(1+1)/2, factor=0.5+0.5·stability.
        val r = io.github.romanvht.byedpi.generator.x2.X2ResultParser
            .parse(TestSupport.x2Report("x2_report_A1_full.txt")).result
        val expected = ((1f * 1f + 1f * 1f) / 2f) *
            (0.5f + 0.5f * (1f - 1f / 27f)) - 0.05f * 286f / 1000f
        assertEquals(expected, FitnessCalculator.calculate(r), 1e-6f)
        assertTrue(expected in 0f..1f)
    }

    @Test
    fun fitnessOfWeakCustomReport() {
        // Своя стратегия: https=11/27, video=0.5, stability=1.0, latency=5296 мс
        // — штраф λ уводит fitness заметно вниз, но в ноль не зажимает.
        val r = io.github.romanvht.byedpi.generator.x2.X2ResultParser
            .parse(TestSupport.x2Report("x2_report_custom.txt")).result
        val expected = ((1f * (11f / 27f) + 1f * 0.5f) / 2f) * (0.5f + 0.5f * 1f) -
            0.05f * 5296f / 1000f
        assertEquals(expected, FitnessCalculator.calculate(r), 1e-6f)
        assertTrue(expected > 0f)
        assertTrue(expected < 0.5f)
    }

    @Test
    fun calculateFromReportMatchesParseThenCalculate() {
        val report = TestSupport.x2Report("x2_report_A1_full.txt")
        val viaParse = FitnessCalculator.calculate(
            io.github.romanvht.byedpi.generator.x2.X2ResultParser.parse(report).result,
        )
        assertEquals(viaParse, FitnessCalculator.calculateFromReport(report), 0f)
    }

    // ------------------------------------------- null-слагаемые и масштаб

    @Test
    fun nullTermsDropOutAndScale() {
        // Только https (паковый случай, пробы/DNS нет): base=https/1 —
        // нормировка НЕ топит частичный отчёт до половины.
        val onlyHttps = X2Result(
            https = 0.8f, videoStart = null, dnsMedianMs = null,
            latencyMs = null, pass1 = 21, pass2 = null,
            stability = null, rawLog = "",
        )
        assertEquals(0.8f, FitnessCalculator.calculate(onlyHttps), 1e-6f)

        // Только videoStart: base=video/1.
        val onlyVideo = onlyHttps.copy(https = null, videoStart = 0.6f)
        assertEquals(0.6f, FitnessCalculator.calculate(onlyVideo), 1e-6f)

        // Оба null → 0.0 (нюансы п. 0.4: пустой результат — fitness 0.0).
        val nothing = onlyHttps.copy(https = null)
        assertEquals(0f, FitnessCalculator.calculate(nothing), 0f)
    }

    @Test
    fun stabilityNullMeansNoPenalty() {
        // Один прогон (stability null) → фактор 1.0: наказывать не за что.
        val r = X2Result(
            https = 0.9f, videoStart = 1.0f, dnsMedianMs = 6L,
            latencyMs = 0L, pass1 = 24, pass2 = null,
            stability = null, rawLog = "",
        )
        val expected = ((1f * 0.9f + 1f * 1f) / 2f) * 1f
        assertEquals(expected, FitnessCalculator.calculate(r), 1e-6f)
    }

    @Test
    fun weightsNormalizeByPresentTerms() {
        // Кастомные веса: только https при w_https=2 → base=2·h/2=h;
        // оба при w_https=2, w_video=1 → base=(2h+v)/3.
        val cfg = FitnessConfig(wHttps = 2f, wVideo = 1f)
        val onlyHttps = X2Result(
            https = 0.7f, videoStart = null, dnsMedianMs = null,
            latencyMs = null, pass1 = null, pass2 = null,
            stability = null, rawLog = "",
        )
        assertEquals(0.7f, FitnessCalculator.calculate(onlyHttps, cfg), 1e-6f)
        val both = onlyHttps.copy(videoStart = 0.4f, stability = 1f)
        val expected = (2f * 0.7f + 1f * 0.4f) / 3f
        assertEquals(expected, FitnessCalculator.calculate(both, cfg), 1e-6f)
    }

    // ------------------------------------------------- стабильность/штраф

    @Test
    fun bestRunPlusStabilityEqualsAverageOfRuns() {
        // ДОКАЗАТЕЛЬСТВО РЕШЕНИЯ (ЖУРНАЛ S3, представительный прогон =
        // best-of-two): при равных весах base(best)·(0.5+0.5·stability)
        // == (best+worst)/2. Фикстура B4 пака: 26/27 и 27/27 (latency 344).
        val pack = io.github.romanvht.byedpi.generator.x2.X2ResultParser
            .parsePack(TestSupport.x2Report("x2_pack_excerpt.txt"))
        val b4 = pack.getValue("B4").result
        val fitness = FitnessCalculator.calculate(b4)
        val averageOfRuns = (26f + 27f) / 54f - 0.05f * 344f / 1000f
        assertEquals(averageOfRuns, fitness, 1e-6f)
    }

    @Test
    fun latencyPenaltyClampsAtZero() {
        // Провал (0/27) с огромной медианой: 0·factor − λ·20 = −1 → зажим в 0.
        val r = X2Result(
            https = 0f, videoStart = 0f, dnsMedianMs = null,
            latencyMs = 20_000L, pass1 = 0, pass2 = 0,
            stability = 1f, rawLog = "",
        )
        assertEquals(0f, FitnessCalculator.calculate(r), 0f)
    }

    @Test
    fun unstableStrategyDiscounted() {
        // 27/27 → 13/27 (адаптация ТСПУ): https берётся из ЛУЧШЕГО прогона
        // (1.0), но фактор стабильности 0.5+0.5·(13/27) занижает итог;
        // стабильная стратегия (27/27) не теряет ничего.
        val stable = X2Result(
            https = 1f, videoStart = 1f, dnsMedianMs = null,
            latencyMs = 0L, pass1 = 27, pass2 = 27, stability = 1f, rawLog = "",
        )
        val adapted = stable.copy(pass1 = 27, pass2 = 13, stability = 1f - 14f / 27f)
        val fStable = FitnessCalculator.calculate(stable)
        val fAdapted = FitnessCalculator.calculate(adapted)
        assertEquals(1f, fStable, 1e-6f)
        assertEquals(0.5f + 0.5f * (13f / 27f), fAdapted, 1e-6f)
        assertTrue(fAdapted < fStable)
    }

    @Test
    fun stabilityFloorConfigurable() {
        // floor=1 → фактор всегда 1 (стабильность отключена).
        val cfg = FitnessConfig(stabilityFloor = 1f)
        val r = X2Result(
            https = 0.5f, videoStart = null, dnsMedianMs = null,
            latencyMs = 0L, pass1 = 27, pass2 = 0, stability = 0f, rawLog = "",
        )
        assertEquals(0.5f, FitnessCalculator.calculate(r, cfg), 1e-6f)
    }

    // ------------------------------------------------------- runs = 1 (этап 11)

    @Test
    fun `один прогон - stability null даёт фактор 1`() {
        // Этап 11 (P3): runs = 1 (черновая оценка) — stability = null,
        // фактор стабильности = 1.0 (наказывать не за что).
        val single = X2Result(
            https = 0.8f, videoStart = 0.5f, dnsMedianMs = null,
            latencyMs = 0L, pass1 = 22, pass2 = null, stability = null,
            rawLog = "",
        )
        assertEquals("фактор 1.0 → fitness = base", 0.65f, FitnessCalculator.calculate(single), 1e-6f)
        // С runs = 2 и stability = 1.0 — тот же base, тот же fitness.
        val double = single.copy(pass2 = 22, stability = 1f)
        assertEquals(FitnessCalculator.calculate(single), FitnessCalculator.calculate(double), 1e-6f)
        // Низкая стабильность при 2 прогонах снижает fitness (штраф работает).
        val unstable = double.copy(pass2 = 0, stability = 0f)
        assertTrue("стабильность = 0 снижает fitness",
            FitnessCalculator.calculate(unstable) < FitnessCalculator.calculate(double))
    }

    // ---------------------------------------------------------- диапазон

    @Test
    fun fitnessAlwaysInRangeForRealFixtures() {
        for (name in listOf(
            "x2_report_A1_full.txt",
            "x2_report_A1_youtubei.txt",
            "x2_report_custom.txt",
        )) {
            val f = FitnessCalculator.calculateFromReport(TestSupport.x2Report(name))
            assertTrue("$name: $f", f in 0f..1f)
        }
        val pack = io.github.romanvht.byedpi.generator.x2.X2ResultParser
            .parsePack(TestSupport.x2Report("x2_pack_excerpt.txt"))
        pack.values.forEach {
            assertTrue(it.result.pass1.toString(), FitnessCalculator.calculate(it.result) in 0f..1f)
        }
    }
}
