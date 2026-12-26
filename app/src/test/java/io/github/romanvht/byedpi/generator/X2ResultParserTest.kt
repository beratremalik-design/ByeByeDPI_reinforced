package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.x2.X2Result
import io.github.romanvht.byedpi.generator.x2.X2ResultParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты X2ResultParser (Шаг 3) на РЕАЛЬНЫХ отчётах пользователя
 * (вопрос №3 закрыт: test_result.zip, 2026-12-25/26). Ожидаемые значения
 * выписаны из текстов отчётов вручную и сверены с форматом
 * DiagnosticsEngine.appendChecks @ 669cd66.
 */
class X2ResultParserTest {

    // ------------------------------------------------------ полный отчёт

    @Test
    fun parseFullA1Report() {
        // report_A1.txt: прогон 1 — 26/27 (медиана 505), прогон 2 — 27/27
        // (медиана 286); проба 6/6 в обоих; DNS 6/6 мс.
        val p = X2ResultParser.parse(TestSupport.x2Report("x2_report_A1_full.txt"))
        val r = p.result
        assertEquals(26, r.pass1)
        assertEquals(27, r.pass2)
        assertEquals(1f - 1f / 27f, r.stability!!, 1e-6f)
        // представительный прогон = 2 (балл выше): https = 27/27
        assertEquals(1.0f, r.https!!, 1e-6f)
        assertEquals(286L, r.latencyMs)
        assertEquals(1.0f, r.videoStart!!, 1e-6f)
        assertEquals(6L, r.dnsMedianMs)
        assertTrue(!p.partial)
        assertTrue(p.problems.isEmpty())
        assertEquals(
            TestSupport.x2Report("x2_report_A1_full.txt"),
            r.rawLog,
        )
    }

    @Test
    fun parseYoutubeiHintReport() {
        // report_A1 (2).txt: 27/27 и 27/27 (медианы 730/326); youtubei FAIL
        // в пробе → 5/6; строка-подсказка «→ youtubei не отвечает…» после
        // строки пробы не должна ломать разбор; равные баллы → представительный
        // прогон 1 (медиана 730, DNS 10).
        val p = X2ResultParser.parse(TestSupport.x2Report("x2_report_A1_youtubei.txt"))
        val r = p.result
        assertEquals(27, r.pass1)
        assertEquals(27, r.pass2)
        assertEquals(1.0f, r.stability!!, 1e-6f)
        assertEquals(1.0f, r.https!!, 1e-6f)
        assertEquals(730L, r.latencyMs)
        assertEquals(5f / 6f, r.videoStart!!, 1e-6f)
        assertEquals(10L, r.dnsMedianMs)
        assertTrue(!p.partial)
        assertTrue(p.problems.isEmpty())
    }

    @Test
    fun parseCustomReport() {
        // report_custom.txt («Своя стратегия+chaos»): 11/27 оба прогона
        // (медианы 5296/5138); проба 3/6; DNS 6/8. Секция «— Напрямую —»
        // (site: OK/FAIL (N мс)) обязана НЕ смешаться с пробой — иначе
        // videoStart стал бы 4/9, а не 3/6.
        val p = X2ResultParser.parse(TestSupport.x2Report("x2_report_custom.txt"))
        val r = p.result
        assertEquals(11, r.pass1)
        assertEquals(11, r.pass2)
        assertEquals(1.0f, r.stability!!, 1e-6f)
        assertEquals(11f / 27f, r.https!!, 1e-6f)
        assertEquals(5296L, r.latencyMs) // равные баллы → прогон 1
        assertEquals(0.5f, r.videoStart!!, 1e-6f)
        assertEquals(6L, r.dnsMedianMs)
        assertTrue(!p.partial)
        assertTrue(p.problems.isEmpty())
    }

    // ----------------------------------------------------------- полный пак

    @Test
    fun parsePackExcerpt() {
        // Выборка runX2FullPack: A1 + B4 + C10 × 2 прогона; секций пробы/DNS
        // в полном паке НЕТ (appendChecks не используется) → video/dns null,
        // partial=true. Порядок меток — порядок появления в отчёте.
        val pack = X2ResultParser.parsePack(TestSupport.x2Report("x2_pack_excerpt.txt"))
        assertEquals(listOf("A1", "B4", "C10"), pack.keys.toList())

        val a1 = pack["A1"]!!.result
        assertEquals(26, a1.pass1)
        assertEquals(26, a1.pass2)
        assertEquals(1.0f, a1.stability!!, 1e-6f)
        assertEquals(26f / 27f, a1.https!!, 1e-6f)
        assertEquals(472L, a1.latencyMs) // равные баллы → прогон 1
        assertNull(a1.videoStart)
        assertNull(a1.dnsMedianMs)
        assertTrue(pack["A1"]!!.partial)

        val b4 = pack["B4"]!!.result
        assertEquals(26, b4.pass1)
        assertEquals(27, b4.pass2)
        assertEquals(1f - 1f / 27f, b4.stability!!, 1e-6f)
        assertEquals(1.0f, b4.https!!, 1e-6f) // представительный = прогон 2
        assertEquals(344L, b4.latencyMs)

        val c10 = pack["C10"]!!.result
        assertEquals(26, c10.pass1)
        assertEquals(26, c10.pass2)
        assertEquals(383L, c10.latencyMs)
    }

    @Test
    fun packRawLogContainsOnlyOwnRuns() {
        // rawLog стратегии пака — только её блоки (87 КБ не дублируются 30 раз).
        val pack = X2ResultParser.parsePack(TestSupport.x2Report("x2_pack_excerpt.txt"))
        val a1 = pack["A1"]!!.result.rawLog
        val b4 = pack["B4"]!!.result.rawLog
        assertTrue(a1.contains("Стратегия A1"))
        assertTrue(!a1.contains("Стратегия B4"))
        assertTrue(b4.contains("Стратегия B4"))
        assertTrue(!b4.contains("Стратегия A1"))
    }

    // -------------------------------------------------- частичный и битый

    @Test
    fun parseRun1OnlyTruncatedReport() {
        // Обрыв отчёта после прогона 1: pass2/stability null, остальное —
        // из прогона 1 (26/27, медиана 505, проба 6/6, DNS 6).
        val full = TestSupport.x2Report("x2_report_A1_full.txt")
        val cut = full.substringBefore("— Стратегия A1+chaos — запуск 2 —")
        val p = X2ResultParser.parse(cut)
        val r = p.result
        assertEquals(26, r.pass1)
        assertNull(r.pass2)
        assertNull(r.stability)
        assertEquals(26f / 27f, r.https!!, 1e-6f)
        assertEquals(505L, r.latencyMs)
        assertEquals(1.0f, r.videoStart!!, 1e-6f)
        assertEquals(6L, r.dnsMedianMs)
        assertTrue(p.partial)
        assertTrue(p.problems.isNotEmpty())
    }

    @Test
    fun parseEmptyReport() {
        val p = X2ResultParser.parse("")
        assertNull(p.result.https)
        assertNull(p.result.videoStart)
        assertNull(p.result.dnsMedianMs)
        assertNull(p.result.latencyMs)
        assertNull(p.result.pass1)
        assertNull(p.result.pass2)
        assertNull(p.result.stability)
        assertTrue(p.partial)
        assertTrue(p.problems.isNotEmpty())
        assertEquals("", p.result.rawLog)
    }

    @Test
    fun parseGarbageNeverThrows() {
        // Битый отчёт: парсер не бросает, возвращает null-поля + problems.
        val p = X2ResultParser.parse("мусор без меток прогонов\nБалл: …мс")
        assertNull(p.result.https)
        assertTrue(p.partial)
        assertTrue(p.problems.isNotEmpty())
    }

    @Test
    fun parseProbeHeaderWithoutEntries() {
        // Синтетика: секция пробы есть, строки результатов нет (обрыв).
        val synthetic = """
            — Стратегия A1 — запуск 1 —
            Балл: 10/27; медиана: 900 мс; общее время: 1,0 с
            — Проба старта видео (6 доменов) —
        """.trimIndent()
        val p = X2ResultParser.parse(synthetic)
        assertNull(p.result.videoStart)
        assertEquals(10f / 27f, p.result.https!!, 1e-6f)
        assertTrue(p.problems.any { it.contains("пробы") })
    }

    @Test
    fun parseErrorRunInPack() {
        // Синтетика: прогон пака упал («ERROR: …» вместо Балла) — второй
        // прогон обеспечивает представительные поля, проблемы фиксируются.
        val synthetic = """
            — Стратегия A1 — запуск 1 —
            ERROR: engine died
            — Стратегия A1 — запуск 2 —
            Балл: 20/27; медиана: 700 мс; общее время: 2,0 с
        """.trimIndent()
        val pack = X2ResultParser.parsePack(synthetic)
        val a1 = pack.getValue("A1")
        assertEquals(20, a1.result.pass2)
        assertNull(a1.result.pass1)
        assertNull(a1.result.stability)
        assertEquals(20f / 27f, a1.result.https!!, 1e-6f)
        assertTrue(a1.problems.any { it.contains("ERROR") })
    }

    // -------------------------------------------------------- стабильность

    @Test
    fun stabilityZeroScoresIsOne() {
        // Оба балла 0 → |s1−s2|/max(…,0.001) = 0 → stability 1.0
        // (0.001 — защита от деления на ноль, master-promt §3).
        val synthetic = """
            — Стратегия A1 — запуск 1 —
            Балл: 0/27; медиана: 5000 мс; общее время: 5,0 с
            — Стратегия A1 — запуск 2 —
            Балл: 0/27; медиана: 5000 мс; общее время: 5,0 с
        """.trimIndent()
        val r = X2ResultParser.parse(synthetic).result
        assertNotNull(r.stability)
        assertEquals(1.0f, r.stability!!, 1e-6f)
    }

    @Test
    fun stabilityWorseSecondRun() {
        // Адаптация ТСПУ: 27/27 → 13/27 → stability = 1 − 14/27.
        val synthetic = """
            — Стратегия A1 — запуск 1 —
            Балл: 27/27; медиана: 300 мс; общее время: 1,0 с
            — Стратегия A1 — запуск 2 —
            Балл: 13/27; медиана: 300 мс; общее время: 5,0 с
        """.trimIndent()
        val r = X2ResultParser.parse(synthetic).result
        assertEquals(1f - 14f / 27f, r.stability!!, 1e-6f)
        // представительный = прогон 1 (27 > 13)
        assertEquals(300L, r.latencyMs)
    }

    // ------------------------------------ модель: X2Result как data class

    @Test
    fun resultSnapshotWithoutRawLogIsConstructible() {
        // Снапшот БЕЗ rawLog (Шаг 4 будет хранить именно его) собирается
        // из полей результата.
        val r = X2ResultParser.parse(TestSupport.x2Report("x2_report_A1_full.txt")).result
        val snapshot = r.copy(rawLog = "")
        assertEquals(27, snapshot.pass2)
        assertEquals("", snapshot.rawLog)
    }
}
