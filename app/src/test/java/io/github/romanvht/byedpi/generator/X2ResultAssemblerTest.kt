package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.x2.X2ResultAssembler
import io.github.romanvht.byedpi.generator.x2.X2ResultParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты [X2ResultAssembler] (K2, этап 5) — единые правила сборки
 * X2Result из сырых чисел:
 * - ПАРИТЕТ с [X2ResultParser]: сборка из чисел РЕАЛЬНОЙ фикстуры
 *   отчёта совпадает с разбором текста (все поля, кроме rawLog);
 * - представительный прогон — max балл, при равенстве — меньший номер;
 * - stability/partial/проблемы — те же правила, что у парсера;
 * - генераторный путь (dnsMedianMs = null) — partial=true, НЕ ошибка.
 */
class X2ResultAssemblerTest {

    // ------------------------------------------------------- паритет (K2)

    /**
     * Числа фикстуры x2_report_custom.txt (11/27 × 2 прогона, проба 3/6,
     * DNS 6/8 мс) — выписаны из текста отчёта вручную.
     */
    private val customRun1 = X2ResultAssembler.RunData(
        runNo = 1, score = 11, total = 27, medianMs = 5296L,
        probeOk = 3, probeTotal = 6, dnsMedianMs = 6L,
    )
    private val customRun2 = X2ResultAssembler.RunData(
        runNo = 2, score = 11, total = 27, medianMs = 5138L,
        probeOk = 3, probeTotal = 6, dnsMedianMs = 8L,
    )

    @Test
    fun `паритет - сборка из чисел фикстуры совпадает с разбором текста`() {
        val parsed = X2ResultParser.parse(TestSupport.x2Report("x2_report_custom.txt"))
        val assembled = X2ResultAssembler.assemble(
            runs = listOf(customRun1, customRun2),
            rawLog = parsed.result.rawLog,
        )

        assertEquals("все поля совпадают (кроме rawLog, передан идентичным)",
            parsed.result, assembled.result)
        assertEquals(parsed.partial, assembled.partial)
        assertEquals(parsed.problems, assembled.problems)
        assertFalse(parsed.partial)
        assertEquals("представительный прогон — медиана первого (баллы равны)",
            5296L, assembled.result.latencyMs)
        assertEquals(11f / 27f, assembled.result.https!!, 1e-6f)
        assertEquals(3f / 6f, assembled.result.videoStart!!, 1e-6f)
        assertEquals(6L, assembled.result.dnsMedianMs)
        assertNotNull(assembled.result.stability)
        assertEquals(assembled.result.pass1, 11)
        assertEquals(assembled.result.pass2, 11)
    }

    @Test
    fun `паритет - полный X2-отчёт A1`() {
        val parsed = X2ResultParser.parse(TestSupport.x2Report("x2_report_A1_full.txt"))
        // Баллы из фикстуры (паритет по https/pass1/pass2/stability);
        // медианы синтетические — сравнение latencyMs не участвует,
        // т.к. представительный прогон фикстуры неизвестен из raw-чисел.
        val runs = listOf(
            X2ResultAssembler.RunData(
                runNo = 1, score = parsed.result.pass1!!, total = 27,
                medianMs = 500L, probeOk = null, probeTotal = null, dnsMedianMs = null,
            ),
            X2ResultAssembler.RunData(
                runNo = 2, score = parsed.result.pass2!!, total = 27,
                medianMs = 600L, probeOk = null, probeTotal = null, dnsMedianMs = null,
            ),
        )
        val assembled = X2ResultAssembler.assemble(runs, rawLog = parsed.result.rawLog)
        assertEquals(parsed.result.https, assembled.result.https)
        assertEquals(parsed.result.pass1, assembled.result.pass1)
        assertEquals(parsed.result.pass2, assembled.result.pass2)
        assertEquals(parsed.result.stability, assembled.result.stability)
        // Представительный прогон в сборке = тот же, что выбрал парсер
        // (баллы совпадают с фикстурой): https сборки = score/total этого прогона.
        val repScore = maxOf(parsed.result.pass1!!, parsed.result.pass2!!)
        assertEquals(repScore.toFloat() / 27f, assembled.result.https!!, 1e-6f)
    }

    // --------------------------------------- представительный прогон

    @Test
    fun `представительный прогон - максимальный балл при равенстве меньший номер`() {
        val runs = listOf(
            X2ResultAssembler.RunData(1, 20, 27, 900L, 2, 6, 5L),
            X2ResultAssembler.RunData(2, 24, 27, 1100L, 4, 6, 7L),
        )
        val p = X2ResultAssembler.assemble(runs, rawLog = "")
        assertEquals("макс балл — прогон 2", 24f / 27f, p.result.https!!, 1e-6f)
        assertEquals(1100L, p.result.latencyMs)
        assertEquals(7L, p.result.dnsMedianMs)
        assertEquals(4f / 6f, p.result.videoStart!!, 1e-6f)
        // Не «худший» прогон не теряется: stability учитывает оба.
        assertEquals(1f - (24 - 20).toFloat() / 24f, p.result.stability!!, 1e-6f)

        val tie = listOf(
            X2ResultAssembler.RunData(1, 24, 27, 900L, 2, 6, 5L),
            X2ResultAssembler.RunData(2, 24, 27, 1100L, 4, 6, 7L),
        )
        val pt = X2ResultAssembler.assemble(tie, rawLog = "")
        assertEquals("при равенстве — меньший номер (прогон 1)",
            900L, pt.result.latencyMs)
        assertEquals(5L, pt.result.dnsMedianMs)
    }

    // --------------------------------------- stability/partial/проблемы

    @Test
    fun `второй прогон отсутствует - stability null и problem`() {
        val runs = listOf(
            X2ResultAssembler.RunData(1, 20, 27, 900L, 4, 6, 5L),
            X2ResultAssembler.RunData(3, 22, 27, 950L, 4, 6, 6L), // runNo 3 — не pass2
        )
        val p = X2ResultAssembler.assemble(runs, rawLog = "")
        assertNull(p.result.stability)
        assertEquals("runNo == 3 не считается pass2", null, p.result.pass2)
        assertEquals("pass1 из runNo == 1", 20, p.result.pass1)
        assertTrue(p.partial)
        assertTrue(p.problems.any { it.contains("второй прогон отсутствует") })
    }

    @Test
    fun `пустой список прогонов - null-поля и problem`() {
        val p = X2ResultAssembler.assemble(emptyList(), rawLog = "")
        assertNull(p.result.https)
        assertNull(p.result.videoStart)
        assertTrue(p.partial)
        assertTrue(p.problems.any { it.contains("не найдено ни одного прогона") })
    }

    @Test
    fun `полный формат без пробы и DNS - partial честно отражает полноту`() {
        // Как в отчёте runX2FullPack: только баллы чекера.
        val runs = listOf(
            X2ResultAssembler.RunData(1, 20, 27, 900L, null, null, null),
            X2ResultAssembler.RunData(2, 22, 27, 950L, null, null, null),
        )
        val p = X2ResultAssembler.assemble(runs, rawLog = "")
        assertEquals(22f / 27f, p.result.https!!, 1e-6f)
        assertNotNull(p.result.stability)
        assertNull(p.result.videoStart)
        assertTrue("проба/DNS отсутствуют ПО ФОРМАТУ — не ошибка прогона",
            p.problems.isEmpty())
        assertTrue(p.partial)
    }

    @Test
    fun `генераторный путь - dns null даёт partial но не problem`() {
        val runs = listOf(
            X2ResultAssembler.RunData(1, 20, 27, 900L, 4, 6, dnsMedianMs = null),
            X2ResultAssembler.RunData(2, 22, 27, 950L, 4, 6, dnsMedianMs = null),
        )
        val p = X2ResultAssembler.assemble(runs, rawLog = "")
        assertTrue(p.partial)
        assertTrue("DNS null — не ошибка для генератора", p.problems.isEmpty())
        assertEquals("https валиден — критерий несостоявшегося прогона не сработал",
            22f / 27f, p.result.https!!, 1e-6f)
    }

    @Test
    fun `прогон с баллом без total - https null`() {
        val runs = listOf(
            X2ResultAssembler.RunData(1, score = 20, total = 0, medianMs = 900L,
                probeOk = 4, probeTotal = 6, dnsMedianMs = null),
            X2ResultAssembler.RunData(2, score = 20, total = 0, medianMs = 950L,
                probeOk = 4, probeTotal = 6, dnsMedianMs = null),
        )
        val p = X2ResultAssembler.assemble(runs, rawLog = "")
        assertNull("total <= 0 → https null (нужен X2-прогон, не кэш)",
            p.result.https)
        assertTrue(p.partial)
    }
}
