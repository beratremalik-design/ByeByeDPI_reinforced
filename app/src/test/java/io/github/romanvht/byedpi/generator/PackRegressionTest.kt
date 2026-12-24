package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.space.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Регрессия совместимости — критерий приёмки №3 (master-promt): 100% реальных
 * стратегий паков (52/52) проходят fromCli + стенд; verify паков 22/22 и 30/30
 * не ломается. Эталон — scripts/validate_v2_packs.py (стенд сессии 0).
 */
class PackRegressionTest {

    @Test
    fun packCount() {
        assertEquals(52, TestSupport.all52.size)
        assertEquals(22, TestSupport.packS22.size)
        assertEquals(30, TestSupport.legacy30.size)
    }

    @Test
    fun all52Pass() {
        val failures = ArrayList<Pair<String, List<String>>>()
        var totalWarn = 0
        for ((label, line) in TestSupport.all52) {
            val (errors, warnings) = TestSupport.validateLine(line)
            totalWarn += warnings.size
            if (errors.isNotEmpty()) failures.add(label to errors)
        }
        assertTrue(
            failures.joinToString("\n") { "${it.first}: ${it.second}" },
            failures.isEmpty(),
        )
        // Зафиксированная статистика инертных ручек паков (сессия 0)
        assertEquals(54, totalWarn)
    }

    @Test
    fun knownStrategies() {
        val labels = TestSupport.all52.map { it.first }
        assertTrue("S №1" in labels)
        assertTrue("legacy 1" in labels)
    }

    @Test
    fun packS22DecodedLinesAreWellFormed() {
        // Косвенная проверка decode-инфраструктуры (вопрос №2): декодированные
        // строки не пустые и все парсятся (мусорная XOR-развёртка сломала бы
        // регрессию выше — 22 строки из блоба обязаны быть валидными).
        for ((label, line) in TestSupport.packS22) {
            assertTrue("$label: пустая строка", line.isNotBlank())
            assertNotNull("$label: не парсится", TestSupport.space.fromCli(line))
        }
    }

    // ------------------------------------------- полнота спеки (TestSpecCompleteness)

    @Test
    fun allCoreFlagsInSpace() {
        val coreFlags = listOf(
            // серверные/глобальные
            "-i", "-p", "-I", "-b", "-c", "-x", "-g", "-N", "-X", "-U", "-E",
            "-P",
            // desync-ядро
            "-A", "-L", "-y", "-u", "-K", "-H", "-j", "-V", "-R", "-B", "-T",
            "-s", "-d", "-o", "-q", "-f", "-S", "-n", "-t", "-O", "-l", "-Q",
            "-e", "-M", "-r", "-m", "-J", "-a", "-k", "-Y", "-Z", "-W", "-C",
            "-#", "-/", "-F",
            // long-only (P10/P11)
            "--split-jitter", "--fake-ttl-rand", "--tlsrec-jitter",
            "--pool-random", "--doh",
        )
        val missing = coreFlags.filter { it !in TestSupport.spec.byFlag }
        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun metaFlagsExcludedConsciously() {
        // -h/--help, -v/--version, -D/--daemon, -w/--pidfile — не параметры
        // стратегий (DAEMON не определён на Android); их отсутствие норма.
        for (f in listOf("-h", "-v", "-D", "-w")) {
            assertFalse(f in TestSupport.spec.byFlag)
        }
    }

    @Test
    fun v21Markers() {
        assertEquals("2.1", TestSupport.spec.version)
        assertNotNull(TestSupport.spec.byName["fake-sni"]!!.wildcardPattern)
        assertEquals(0.0, TestSupport.spec.byName["protect-path"]!!.samplingWeight, 1e-9)
        assertEquals(65535L, TestSupport.spec.byName["pf"]!!.max)
        assertEquals(2147483647L, TestSupport.spec.byName["round"]!!.max)
    }

    @Test
    fun sniPoolMatchesKernel() {
        // packets.c:56-59
        assertEquals(
            listOf("google.com", "ya.ru", "microsoft.com", "huggingface.co"),
            TestSupport.spec.sniPool,
        )
        // '{sni}' — app-шаблон TestService (D-4)
        assertEquals("{sni}", TestSupport.spec.appTemplates["fake_sni"])
    }

    @Test
    fun scopesMatchSpec() {
        // Состав по scope (сверка ассета со спекой v2.1)
        assertEquals(53, TestSupport.spec.parameters.size)
        assertEquals(30, TestSupport.spec.parameters.count { it.scope == Scope.GROUP })
        assertEquals(17, TestSupport.spec.parameters.count { it.scope == Scope.GLOBAL })
        assertEquals(6, TestSupport.spec.parameters.count { it.scope == Scope.SERVER })
    }
}
