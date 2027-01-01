package io.github.romanvht.byedpi.utility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * B (план 2027-01-01 §2.4): строка «Команда: …» шапки X2-отчёта —
 * только для своей стратегии (isCustom) и непустой команды (SNI уже
 * подставлен вызывающим); для кодов пака и пустой строки — null
 * (строка в отчёт не добавляется).
 *
 * qualifiers = "ru": проверяется фактический текст подписи и подстановка
 * %1$s (аргумент, не шаблон — «%» внутри команды безопасен).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "ru")
class DiagCommandLineTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `своя стратегия с командой даёт строку с раскрытым текстом`() {
        val line = DiagnosticsEngine.customCommandLine(
            context, isCustom = true, command = "-q -H \"ya.ru\" -s5",
        )
        assertNotNull(line)
        assertEquals("Команда: -q -H \"ya.ru\" -s5", line)
    }

    @Test
    fun `подставленный SNI в кавычках печатается как есть`() {
        val line = DiagnosticsEngine.customCommandLine(
            context, isCustom = true, command = "-n \"ya.ru\" -s5 -r5",
        )
        assertNotNull(line)
        assertTrue(line!!.contains("-n \"ya.ru\""))
    }

    @Test
    fun `процент внутри команды не ломает формат`() {
        val line = DiagnosticsEngine.customCommandLine(
            context, isCustom = true, command = "-s 100% -q",
        )
        assertNotNull(line)
        assertEquals("Команда: -s 100% -q", line)
    }

    @Test
    fun `код пака — null (строка не добавляется)`() {
        assertNull(
            DiagnosticsEngine.customCommandLine(
                context, isCustom = false, command = "-q -s5",
            ),
        )
    }

    @Test
    fun `пустая команда — null`() {
        assertNull(
            DiagnosticsEngine.customCommandLine(context, isCustom = true, command = "   "),
        )
    }
}
