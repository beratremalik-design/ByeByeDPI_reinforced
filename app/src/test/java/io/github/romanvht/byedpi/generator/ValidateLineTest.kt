package io.github.romanvht.byedpi.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Порт TestValidateLine эталона: группы -A, жёсткое исключение
 *  fake-ttl-rand × ttl, контекстные предупреждения (не ошибки). */
class ValidateLineTest {

    private fun errors(line: String) = TestSupport.validateLine(line).first
    private fun warnings(line: String) = TestSupport.validateLine(line).second

    @Test
    fun plainOk() {
        assertEquals(emptyList<String>(), errors("-s1"))
        assertEquals(emptyList<String>(), errors("-s1 -d3+s -s5"))
    }

    @Test
    fun unknownFlag() {
        assertTrue(errors("-z 1").any { "неизвестный" in it })
    }

    @Test
    fun fakeTtlRandConflictsTtl() {
        val e = errors("--fake-ttl-rand 4:12 -t 8")
        assertTrue(e.any { "fake-ttl-rand" in it && "ttl" in it })
    }

    @Test
    fun groupBoundaries() {
        assertEquals(emptyList<String>(), errors("-An -o1 -At,r,s -d1 -An -o1"))
    }

    @Test
    fun groupContextWarningsNotErrors() {
        // С Шага 2 тексты предупреждений — из constraints.yaml
        // (group_context_warnings, «%1» → номер группы); суть проверки
        // прежняя: предупреждения не блокируют.
        assertEquals(emptyList<String>(), errors("-t 10"))
        assertTrue(warnings("-t 10").any { "-t без -f" in it })

        assertEquals(emptyList<String>(), errors("-J 3"))
        assertTrue(warnings("-J 3").any { "-J без parts" in it })

        assertEquals(emptyList<String>(), errors("-S"))
        assertTrue(warnings("-S").any { "-S без -f" in it })
    }

    @Test
    fun multiFakeSni() {
        assertEquals(emptyList<String>(), errors("-f1 -n pool -n ya.ru"))
    }

    @Test
    fun wildcardSniFullLine() {
        assertEquals(emptyList<String>(), errors("-f1 -n go?gle.com"))
    }

    @Test
    fun v21HardCases() {
        assertTrue(errors("-V 65536").isNotEmpty())
        assertTrue(errors("-B 0").isNotEmpty())
        assertTrue(errors("-A t,p=1.5,r").isNotEmpty())
        assertEquals(emptyList<String>(), errors("-A t,p=1.5"))
    }

    @Test
    fun boolFlagWithValue() {
        assertTrue(errors("--drop-quic=1").isNotEmpty())
    }

    @Test
    fun emptyLine() {
        assertEquals(emptyList<String>(), errors(""))
        assertEquals(emptyList<String>(), warnings(""))
    }

    @Test
    fun bareValueRequiresFlag() {
        assertTrue(errors("naked_value").any { "неизвестный" in it })
    }
}
