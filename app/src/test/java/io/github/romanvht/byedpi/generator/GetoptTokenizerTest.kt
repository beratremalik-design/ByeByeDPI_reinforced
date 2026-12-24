package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.space.GetoptTokenizer
import io.github.romanvht.byedpi.generator.space.ParamType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Порт TestGetoptTokens эталона: getopt-семантика ядра. */
class GetoptTokenizerTest {

    private fun tokens(vararg t: String) = GetoptTokenizer.tokenize(t.toList(), TestSupport.spec)

    private fun fv(flag: String, value: String?) = GetoptTokenizer.FlagValue(flag, value)

    @Test
    fun attachedShortValue() {
        assertEquals(listOf(fv("-s", "1")), tokens("-s1"))
    }

    @Test
    fun shortValueNextToken() {
        assertEquals(listOf(fv("-d", "2")), tokens("-d", "2"))
    }

    @Test
    fun longSpaceAndEq() {
        assertEquals(
            listOf(fv("--split", "3"), fv("--fake-ttl-rand", "4:12")),
            tokens("--split", "3", "--fake-ttl-rand=4:12"),
        )
    }

    @Test
    fun boolClustering() {
        // -Sa1 == -S -a1: булев в кластере, значение прикреплено к следующей
        assertEquals(listOf(fv("-S", null), fv("-a", "1")), tokens("-Sa1"))
    }

    @Test
    fun longOnlyBool() {
        assertEquals(listOf(fv("-k", null)), tokens("-k"))
        assertEquals(
            listOf(fv("--fake-ttl-rand", "4:12"), fv("--pool-random", "conn")),
            tokens("--fake-ttl-rand", "4:12", "--pool-random", "conn"),
        )
    }

    @Test
    fun emptyTokensSkipped() {
        assertEquals(listOf(fv("-s", "1")), tokens("", "-s1", ""))
    }

    @Test
    fun unknownLongConsumesValue() {
        assertEquals(listOf(fv("--foo", "bar")), tokens("--foo", "bar"))
    }

    @Test
    fun terminator() {
        // POSIX '--': getopt останавливает разбор, хвост игнорируется ядром
        assertEquals(emptyList<GetoptTokenizer.FlagValue>(), tokens("--", "-s1"))
        val (errors, _) = TestSupport.validateLine("-- -s1")
        assertTrue(errors.isEmpty())
    }

    @Test
    fun specialShortFlagsHashSlash() {
        // Особые флаги getopt ядра: -# (--comment) и -/ (--cache-merge)
        assertEquals(listOf(fv("-#", "g1")), tokens("-#g1"))
        assertEquals(listOf(fv("-/", "16")), tokens("-/16"))
    }

    @Test
    fun unknownShortInsideCluster() {
        // Неизвестный короткий флаг не прерывает сканирование кластера
        assertEquals(listOf(fv("-z", null), f1("1")), tokens("-z1"))
    }

    private fun f1(v: String) = GetoptTokenizer.FlagValue("-1", null)

    @Test
    fun boolTypesInSpace() {
        // Санити: опоры токенизатора действительно BOOL_FLAG в YAML
        assertEquals(ParamType.BOOL_FLAG, TestSupport.spec.byFlag["-S"]!!.type)
        assertEquals(ParamType.BOOL_FLAG, TestSupport.spec.byFlag["-k"]!!.type)
        assertEquals(ParamType.INT_RANGE, TestSupport.spec.byFlag["-a"]!!.type)
    }
}
