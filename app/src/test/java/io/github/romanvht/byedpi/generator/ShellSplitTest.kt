package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.utility.shellSplit
import org.junit.Assert.assertEquals
import org.junit.Test

/** Порт TestShellSplit эталона (test_param_space_v2.py) на СУЩЕСТВУЮЩУЮ
 *  реализацию ArgumentsUtils.shellSplit — переиспользуется, не дублируется. */
class ShellSplitTest {

    @Test
    fun simple() {
        assertEquals(listOf("-s1", "-d", "2", "-k"), shellSplit("-s1 -d 2 -k"))
    }

    @Test
    fun quotedSpaces() {
        assertEquals(listOf("-H", ":a.com b.com", "-s1"), shellSplit("-H \":a.com b.com\" -s1"))
    }

    @Test
    fun singleQuotes() {
        assertEquals(listOf("-n", "x.y", "-n", "z.w"), shellSplit("-n 'x.y' -n \"z.w\""))
    }

    @Test
    fun backslashPreservedInsideQuotes() {
        // КЛЮЧЕВАЯ правка v2.1: бэкслеш НЕ перед кавычкой копируется
        // буквально (cform-эскейпы \xHH, \r доезжают до ядра).
        assertEquals(listOf("-l", ":a\\tb"), shellSplit("-l \":a\\tb\""))
        assertEquals(listOf("-l", ":h\\x2Ei"), shellSplit("-l \":h\\x2Ei\""))
    }

    @Test
    fun escapedQuoteInsideQuotes() {
        assertEquals(listOf("-l", ":ab\"cd"), shellSplit("-l \":ab\\\"cd\""))
        assertEquals(listOf("-l", ":ab'cd"), shellSplit("-l ':ab\\'cd'"))
    }

    @Test
    fun emptyTokenBetweenQuotesAndSpace() {
        assertEquals(listOf("", "x"), shellSplit("\"\" x"))
        assertEquals(listOf("x", ""), shellSplit("x \"\""))
    }

    @Test
    fun adjacentQuotesMerge() {
        assertEquals(listOf("ab"), shellSplit("'a'\"b\""))
    }

    @Test
    fun unterminatedQuoteKeepsToken() {
        assertEquals(listOf("-H", ":abc"), shellSplit("-H \":abc"))
    }

    @Test
    fun quoteAloneIsEmptyToken() {
        assertEquals(listOf(""), shellSplit("\"\""))
    }
}
