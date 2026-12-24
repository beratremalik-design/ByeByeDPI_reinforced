package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.space.ParamChecks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Порт check_value-тестов эталона (TestPosT ... TestBoolTimeoutMisc). */
class ParamChecksTest {

    /** Список ошибок check_value для одной пары (имя, значение). */
    private fun check(pname: String, value: String?): List<String> =
        ParamChecks.checkValue(TestSupport.spec.byName[pname]!!, value)

    private fun assertOk(pname: String, vararg values: String) {
        for (v in values) assertEquals("$pname: $v", listOf<String>(), check(pname, v))
    }

    private fun assertFail(pname: String, vararg values: String) {
        for (v in values) assertTrue("$pname: $v", check(pname, v).isNotEmpty())
    }

    // ------------------------------------------------------------ POS_T

    @Test
    fun posTOk() {
        assertOk(
            "split", "0", "1", "-16", "1+s", "1+n", "1+se", "1+sm", "1+sr", "1+ss",
            "1:3+hm", "-16:2+hm", "1:4:4+ns", "3:2:1", "100",
        )
        assertOk(
            "fake", "0", "1", "-16", "1+s", "1+n", "1+se", "1:3+hm", "-16:2+hm",
            "1:4:4+ns", "3:2:1", "100",
        )
    }

    @Test
    fun posTRepeatsZeroRejected() {
        assertFail("split", "1:0", "1:0:2")
    }

    @Test
    fun posTBadFlags() {
        // F2='h' не существует (только e,m,r,s)
        assertFail("split", "1+sh")
        // мусорный хвост: ядро бы приняло, v2.1 отвергает (тихая потеря)
        assertFail("split", "1+sx", "1+sey")
        // F1 отсутствует / не существует / нечисловое
        assertFail("split", "1+", "1+x", "abc")
        // второй пропуск без повторов: pos::skip недопустим (repeats обязателен)
        assertFail("split", "1::2")
    }

    @Test
    fun tlsrec65535() {
        assertOk("tlsrec", "65535", "-100")
        assertFail("tlsrec", "65536")
    }

    @Test
    fun fakeOffsetSingleValue() {
        assertOk("fake-offset", "1+s")
    }

    // -------------------------------------------------------- RANGE_PAIR

    @Test
    fun rangePairOk() {
        assertOk("fake-ttl-rand", "4:12", "4", "255:255") // '4' == 4:4
    }

    @Test
    fun rangePairBoundsAndOrder() {
        assertFail("fake-ttl-rand", "12:4", "0:10", "4:256", "4:12:5")
    }

    // ------------------------------------------------------------ TLS_MOD

    @Test
    fun tlsModOk() {
        assertOk(
            "fake-tls-mod", "r", "o", "r,o", "m=100", "m=100:200", "m=0",
            "o,m=300:500", "r,o,m=200",
        )
    }

    @Test
    fun tlsModMLtNRejected() {
        assertFail("fake-tls-mod", "m=200:100")
    }

    @Test
    fun tlsModForms01DoNotExist() {
        // вымысел v1: форм «0»/«1» не существует
        assertFail("fake-tls-mod", "0", "1")
    }

    @Test
    fun tlsModNoCommaRejected() {
        // 'ro' ядро молча обрезает до 'r'; v2.1 отвергает
        assertFail("fake-tls-mod", "ro", "m=100 r")
    }

    // --------------------------------------------------------- CFORM_CHAR

    @Test
    fun cformCharOk() {
        assertOk("oob-data", "a", "Z", "0", "~", "\\x41", "\\101", "\\r", "\\n", "\\t", "\\x2e")
    }

    @Test
    fun cformCharLoneBackslashRejected() {
        // ядро: parse_cform вернёт 0 байт -> invalid; валидатор согласен
        assertFail("oob-data", "\\")
    }

    @Test
    fun cformCharMultiCharRejected() {
        // ядро приняло бы 'ab' (хвост молча игнорируется) — v2.1 отвергает
        assertFail("oob-data", "ab", "\\r\\n")
    }

    @Test
    fun cformCharBadHex() {
        assertFail("oob-data", "\\x4G", "\\x1")
    }

    @Test
    fun cformCharEmpty() {
        assertFail("oob-data", "")
    }

    // --------------------------------------------------------- POOL_OR_SNI

    @Test
    fun poolOrSniOk() {
        assertOk(
            "fake-sni", "pool", "ya.ru", "google.com", "a.b.c", "{sni}",
            "go?gle.com", "y#.ru", "a*", "?????.com", "x*#?y.ru",
        )
    }

    @Test
    fun wildcardsNowExist() {
        // v2.0 считал wildcard-ы несуществующими — исправлено (copy_name,
        // packets.c:163). Каждая из ?/#/* валидна.
        assertOk("fake-sni", "?", "#", "*")
    }

    @Test
    fun poolOrSniBad() {
        assertFail("fake-sni", "UPPER.RU", "123!!@#", "-bad", "", "a..b", ".a", "a.")
    }

    // --------------------------------------------------------- AUTO_PROFILE

    @Test
    fun autoProfileOk() {
        assertOk(
            "auto", "t", "n", "t,r,s", "c,n", "t,p=1.5", "p=1.5", "p=1",
            "t,r,s,c,n", "p=0.5",
        )
    }

    @Test
    fun autoProfilePMustBeLast() {
        // v2.1: после p=<float> любая запятая -> ядро invalid (main.c:921-927)
        assertFail("auto", "p=1.5,t", "t,p=1.5,r", "p=1,t,r")
    }

    @Test
    fun autoProfileWordValuesDoNotExist() {
        // вымысел v1: torst/redirect/ssl_err/none не являются значениями
        assertFail("auto", "torst", "redirect", "ssl_err", "none")
    }

    @Test
    fun autoProfileBad() {
        assertFail("auto", "", "p=1.5.2", "x", "t,,r")
    }

    // ------------------------------------------------------------ COPY_GROUP

    @Test
    fun copyGroupOk() {
        assertOk("copy", "i", "1", "22")
    }

    @Test
    fun copyGroupZeroRejected() {
        // ядро ищет группу id == val-1; '-B 0' -> id -1 -> invalid
        assertFail("copy", "0", "-1", "x")
    }

    // ------------------------------------------------- PORT/ROUND_RANGE

    @Test
    fun pfOk() {
        assertOk("pf", "443", "100-200", "65535")
    }

    @Test
    fun pfBounds() {
        // v2.1: 65536 ядро отвергает (USHRT_MAX), валидатор теперь тоже
        assertFail("pf", "65536", "1-65536", "0", "100-")
    }

    @Test
    fun roundOk() {
        assertOk("round", "1", "5-10", "2147483647")
    }

    @Test
    fun roundBounds() {
        // v2.1: > INT_MAX ядро отвергает (strtol overflow), валидатор тоже
        assertFail("round", "2147483648", "0", "5-0")
    }

    // ------------------------------------------------------------- INT_RANGE

    @Test
    fun ttlBounds() {
        assertOk("ttl", "1", "255")
        assertFail("ttl", "0", "256", "abc")
    }

    @Test
    fun tlsminorBounds() {
        assertOk("tlsminor", "1", "255", "200") // вымысел v1: 0..4; фактически 1..255
        assertFail("tlsminor", "0")
    }

    @Test
    fun bufSizeBounds() {
        assertOk("buf-size", "16384", "536870911")
        assertFail("buf-size", "536870912", "0")
    }

    @Test
    fun maxConnBounds() {
        assertOk("max-conn", "32767")
        assertFail("max-conn", "32768")
    }

    @Test
    fun cacheMergeBounds() {
        assertOk("cache-merge", "0", "32")
        assertFail("cache-merge", "33")
    }

    @Test
    fun udpFakeBounds() {
        assertOk("udp-fake", "0", "5")
        assertFail("udp-fake", "-1")
    }

    @Test
    fun jitterBounds() {
        assertOk("jitter", "0", "255", "100") // вымысел v1: 0..8; фактически 0..255
        assertFail("jitter", "256", "-1")
    }

    // ------------------------------------------------ MULTI_ENUM / ENUM

    @Test
    fun protoValues() {
        assertOk("proto", "t,h,u", "i")
        assertFail("proto", "thu", "t,h,x") // без запятых — отвергнуто
    }

    @Test
    fun autoModeValues() {
        assertOk("auto-mode", "o,s,n")
        assertFail("auto-mode", "osn")
    }

    @Test
    fun modHttpValues() {
        assertOk("mod-http", "h,d", "r")
        assertFail("mod-http", "s")
    }

    @Test
    fun poolRandomValues() {
        assertOk("pool-random", "conn", "fake")
        assertFail("pool-random", "conn,fake", "x")
    }

    // ------------------------------------------------- BOOL / TIMEOUT / misc

    @Test
    fun boolFlag() {
        assertEquals(listOf<String>(), check("md5sig", null))
        assertTrue(check("md5sig", "1").isNotEmpty()) // булев флаг со значением
        assertEquals(listOf<String>(), check("drop-quic", null))
    }

    @Test
    fun timeoutTriple() {
        assertOk("timeout", "30", "3.5", "30:10:5:1000000")
        assertFail("timeout", "-1", "30:")
    }

    @Test
    fun hostsListSpaces() {
        assertOk("hosts", ":a.com b.com c.com", ":a.com", "/data/hosts.txt")
    }

    @Test
    fun fakeData() {
        assertOk("fake-data", ":http\\x2F1", "/data/fake.bin")
    }

    @Test
    fun filePaths() {
        assertOk("ipset", "/data/ipset.txt")
        assertOk("cache-file", "-", "/data/cache.bin")
        assertOk("protect-path", "/data/protect.sock")
    }

    @Test
    fun dohUrl() {
        assertOk("doh", "https://8.8.8.8/dns-query")
        assertFail("doh", "http://8.8.8.8/dns-query")
    }
}
