package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.space.Cform
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/** Порт TestCformDecode эталона: нотация parse_cform ядра. */
class CformTest {

    @Test
    fun plain() {
        assertArrayEquals(byteArrayOf('a'.code.toByte()), Cform.decode("a"))
    }

    @Test
    fun hex() {
        assertArrayEquals(byteArrayOf(0x41), Cform.decode("\\x41"))
        assertArrayEquals(byteArrayOf(0x2E), Cform.decode("\\x2e"))
    }

    @Test
    fun octal() {
        assertArrayEquals(byteArrayOf(0x41), Cform.decode("\\101"))
        assertArrayEquals(byteArrayOf(0x00), Cform.decode("\\0"))
    }

    @Test
    fun escapes() {
        assertArrayEquals(byteArrayOf(13, 10), Cform.decode("\\r\\n"))
        assertArrayEquals(byteArrayOf(9), Cform.decode("\\t"))
        assertArrayEquals(byteArrayOf(92), Cform.decode("\\\\"))
    }

    @Test
    fun unknownEscapeIsLiteral() {
        assertArrayEquals(byteArrayOf(92, 'z'.code.toByte()), Cform.decode("\\z"))
        assertArrayEquals(byteArrayOf(92, '8'.code.toByte()), Cform.decode("\\8"))
    }

    @Test
    fun octalWrapLikeHhFormat() {
        // %3hho в sscanf заворачивает 511 -> 255, как и & 0xFF
        assertArrayEquals(byteArrayOf(0xFF.toByte()), Cform.decode("\\777"))
    }
}
