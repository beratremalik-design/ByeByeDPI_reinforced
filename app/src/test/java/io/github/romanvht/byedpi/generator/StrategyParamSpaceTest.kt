package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.ParamEntry
import io.github.romanvht.byedpi.generator.space.ParamValue
import io.github.romanvht.byedpi.generator.space.ParseOutcome
import io.github.romanvht.byedpi.generator.space.Strategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Контракт fromCli/toCli — юнит-тесты «Тестируемость» master-promt §1:
 * edge-cases POS_T, канонизация алиасов, кластеризация, --opt=value,
 * сортировка MULTI_ENUM, -Q нормализация, порядок повторяемых опций,
 * границы групп -A. Регрессия 52/52 — в PackRegressionTest.
 */
class StrategyParamSpaceTest {

    private val space get() = TestSupport.space

    private fun fromCli(line: String) = space.fromCli(line)

    private fun ok(line: String): Strategy {
        val outcome = space.parseDetailed(line)
        assertTrue("ожидался Success: $outcome", outcome is ParseOutcome.Success)
        return (outcome as ParseOutcome.Success).strategy
    }

    // ------------------------------------------------------------- POS_T

    @Test
    fun posTRoundTrip() {
        assertEquals("-s 1+s", space.toCli(ok("-s 1+s")))
        assertEquals("-s 1+s", space.toCli(ok("-s1+s")))
        assertEquals("-d -16:2+hm", space.toCli(ok("-d -16:2+hm")))
        assertEquals("-r 1:4:4+ns", space.toCli(ok("-r 1:4:4+ns")))
        assertEquals("-f -5+se", space.toCli(ok("-f -5+se")))
        assertEquals("-O 1+s", space.toCli(ok("--fake-offset 1+s")))
    }

    @Test
    fun posTRejects() {
        // regex отвергает (нюансы_v2.md п. 1, «Проверка»)
        assertNull(fromCli("-s 1:0"))
        assertNull(fromCli("-s 1::2"))
        assertNull(fromCli("-s 1 + s"))
        assertNull(fromCli("-s 1+S"))
        assertNull(fromCli("-s 1+sxyz"))
        assertNull(fromCli("-s 1:2:3:4"))
        // флаги +ns/+hm/+se принимаются (в тесте выше); +e/+m/+r без F1 — нет
        assertNull(fromCli("-s 1+e"))
        assertNull(fromCli("-s 1+m"))
        assertNull(fromCli("-s 1+r"))
    }

    // ------------------------------------------------- канонизация алиасов

    @Test
    fun aliasCanonicalization() {
        // -s 1 ≡ --split 1 → один канонический ключ
        assertEquals("-s 1", space.toCli(ok("--split 1")))
        assertEquals(space.toCli(ok("-s 1")), space.toCli(ok("--split 1")))
        assertEquals("-t 8", space.toCli(ok("--ttl=8")))
    }

    @Test
    fun boolClusteringLine() {
        // -Sa1 ≡ -S -a1 (getopt-семантика, нюансы_v2.md п. 6)
        val s = ok("-Sa1")
        assertEquals(listOf("md5sig", "udp-fake"), s.groups[0].entries.map { it.name })
        assertEquals("-S -a 1", space.toCli(s))
    }

    @Test
    fun longOptValueForm() {
        val s = ok("--fake-ttl-rand=4:12")
        assertEquals(
            ParamValue.RangePair(4, 12),
            s.globals.single { it.name == "fake-ttl-rand" }.value,
        )
        assertEquals("--fake-ttl-rand 4:12", space.toCli(s))
    }

    // -------------------------------------------------------- MULTI_ENUM

    @Test
    fun multiEnumSortedByValues() {
        // -K values: t,h,u,i → u,t канонизируется к t,u (нюансы_v2.md п. 6b)
        assertEquals("-K t,u", space.toCli(ok("-K u,t")))
        // -L values: o,s,n → n,o канонизируется к o,n
        assertEquals("-L o,n", space.toCli(ok("-L n,o")))
        // -M values: r,h,d → h,d без изменений
        assertEquals("-M h,d", space.toCli(ok("-M h,d")))
        // буквы без запятых отвергаются
        assertNull(fromCli("-K thu"))
    }

    @Test
    fun tlsModNormalization() {
        // '-Q — без пробелов вокруг запятой' (master-promt §1):
        // fromCli строг (эталон отвергает 'r, m=1:2' — pattern), toCli
        // канонизирует значение, собранное программно.
        val handBuilt = Strategy(
            groups = listOf(
                DesyncGroup(
                    null,
                    listOf(ParamEntry("fake-tls-mod", ParamValue.PatternValue("r, m=1:2"))),
                )
            )
        )
        assertEquals("-Q r,m=1:2", space.toCli(handBuilt))
        // одиночная форма m=N остаётся m=N (не расширяется до m=N:N)
        val fixed = Strategy(
            groups = listOf(
                DesyncGroup(
                    null,
                    listOf(ParamEntry("fake-tls-mod", ParamValue.PatternValue("m=100"))),
                )
            )
        )
        assertEquals("-Q m=100", space.toCli(fixed))
    }

    @Test
    fun repeatedTlsModOrderPreserved() {
        // Повторные -Q разрешены (накопление ядра): порядок сохраняется
        val s = ok("-Qr -Q m=450:650")
        assertEquals(
            listOf("r", "m=450:650"),
            s.groups[0].entries.map { (it.value as ParamValue.PatternValue).raw },
        )
        assertEquals("-Q r -Q m=450:650", space.toCli(s))
    }

    // -------------------------------------------------------- RANGE_PAIR

    @Test
    fun fakeTtlRandSingleFormCanonicalizes() {
        // одиночная форма lo → lo:lo (нюансы_v2.md п. 14)
        val s = ok("--fake-ttl-rand 4")
        assertEquals(ParamValue.RangePair(4, 4), s.globals[0].value)
        assertEquals("--fake-ttl-rand 4:4", space.toCli(s))
    }

    // ---------------------------------------------------------- BOOL_FLAG

    @Test
    fun boolFlagRendering() {
        val s = ok("-k")
        assertEquals(ParamValue.BoolValue, s.globals[0].value)
        assertEquals("-k", space.toCli(s))
        assertNull(fromCli("--drop-quic=1")) // булев флаг со значением
    }

    // ------------------------------------------------- группы и порядок

    @Test
    fun groupBoundariesPreserved() {
        // нюансы_v2.md п. 1b, «Проверка»: каждое -A открывает группу; строка
        // даёт 3 группы от -A ПЛЮС пустую базовую (опций до первого -A нет)
        val s = ok("-An -o1 -At,r,s -d1 -An -o1")
        assertEquals(4, s.groups.size)
        assertEquals(null, s.groups[0].autoProfile?.raw)
        assertEquals(emptyList<ParamEntry>(), s.groups[0].entries)
        assertEquals("n", s.groups[1].autoProfile?.raw)
        assertEquals(listOf("oob"), s.groups[1].entries.map { it.name })
        assertEquals("t,r,s", s.groups[2].autoProfile?.raw)
        assertEquals(listOf("disorder"), s.groups[2].entries.map { it.name })
        assertEquals("n", s.groups[3].autoProfile?.raw)
        assertEquals(listOf("oob"), s.groups[3].entries.map { it.name })
        assertEquals("-A n -o 1 -A t,r,s -d 1 -A n -o 1", space.toCli(s))
    }

    @Test
    fun multiOccurrenceOrderPreserved() {
        // parts[] ядра — один упорядоченный массив; порядок вхождений = семантика
        val s = ok("-s1 -d3+s -s5")
        assertEquals(
            listOf("split", "disorder", "split"),
            s.groups[0].entries.map { it.name },
        )
        assertEquals("-s 1 -d 3+s -s 5", space.toCli(s))
    }

    @Test
    fun cacheKeyOrderSensitivity() {
        // Ключ кэша -s 1 -d 1 ≠ -d 1 -s 1 (порядок семантичен!)
        val key1 = space.toCli(ok("-s 1 -d 1"))
        val key2 = space.toCli(ok("-d 1 -s 1"))
        assertNotEquals(key1, key2)
    }

    @Test
    fun autoProfileCanonicalLetterOrder() {
        // Сырой токен хранится как есть; канонизация — в toCli: буквы профиля
        // в порядке ядра t,r,s,c,n; p= остаётся последним токеном (v2.1,
        // main.c:921–927).
        val s = ok("-As,t")
        assertEquals("s,t", s.groups[1].autoProfile?.raw)
        assertEquals("-A t,s", space.toCli(s))
        val p = ok("-At,p=1.5")
        assertEquals("t,p=1.5", p.groups[1].autoProfile?.raw)
        assertEquals("-A t,p=1.5", space.toCli(p))
        // p= НЕ последним токеном — отвергается ещё на fromCli (v2.1)
        assertNull(fromCli("-Ap=1.5,t"))
    }

    // --------------------------------------------------------- fake-sni

    @Test
    fun poolOrSniVariants() {
        // нюансы_v2.md п. 2, «Проверка»
        assertEquals(ParamValue.PoolOrSni.Pool, (ok("-n pool").groups[0].entries[0].value))
        assertEquals(
            ParamValue.PoolOrSni.Domain("ya.ru"),
            (ok("-n ya.ru").groups[0].entries[0].value),
        )
        assertEquals(
            ParamValue.PoolOrSni.Wildcard("go?gle.com"),
            (ok("-n go?gle.com").groups[0].entries[0].value),
        )
        assertEquals(
            ParamValue.PoolOrSni.AppTemplate("{sni}"),
            (ok("-n {sni}").groups[0].entries[0].value),
        )
        assertNull(fromCli("-n 123!!@#"))
        assertNull(fromCli("-n .a"))
        assertNull(fromCli("-n a..b"))
    }

    @Test
    fun multiFakeSniList() {
        // Два -n в одной группе → два вхождения в порядке парсинга (ядро:
        // выбор случайный из объединения)
        val s = ok("-f1 -n pool -n ya.ru")
        assertEquals(
            listOf("fake", "fake-sni", "fake-sni"),
            s.groups[0].entries.map { it.name },
        )
        assertEquals("-f 1 -n pool -n ya.ru", space.toCli(s))
    }

    // -------------------------------------------------- global-scope (модель)

    @Test
    fun globalsOutsideGroups() {
        // global-параметры не входят ни в одну группу (расширение модели v2)
        val s = ok("--fake-ttl-rand 4:12 -An -t 6 -d 1 --split-jitter 2")
        assertEquals(
            listOf("fake-ttl-rand", "split-jitter"),
            s.globals.map { it.name },
        )
        assertEquals(2, s.groups.size)
    }

    @Test
    fun globalsRenderedFirst() {
        val s = ok("-An -t 6 --fake-ttl-rand 4:12")
        assertEquals("--fake-ttl-rand 4:12 -A n -t 6", space.toCli(s))
        // Обратный разбор канонической строки — та же семантика
        val reread = ok(space.toCli(s))
        assertEquals(s.globals.map { it.name }, reread.globals.map { it.name })
    }

    // ------------------------------------------------------- hosts quoting

    @Test
    fun hostsValueWithSpacesQuoted() {
        // -H ':список' содержит пробелы → кавычки; обратный разбор восстанавливает
        val s = ok("-H \":a.com b.com\"")
        assertEquals(
            ParamValue.PatternValue(":a.com b.com"),
            s.groups[0].entries[0].value,
        )
        assertEquals("-H \":a.com b.com\"", space.toCli(s))
        val reread = ok(space.toCli(s))
        assertEquals(s, reread)
    }

    // --------------------------------------------- граничные случаи разбора

    @Test
    fun terminatorStopsParsing() {
        // POSIX '--': хвост игнорируется ядром → пустая стратегия без ошибок
        val s = ok("-- -s1")
        assertEquals(emptyList<ParamEntry>(), s.globals)
        assertEquals(listOf(emptyList<ParamEntry>()), s.groups.map { it.entries })
    }

    @Test
    fun emptyLineIsEmptyStrategy() {
        val s = ok("")
        assertEquals("-s 1", space.toCli(ok(" -s1 "))) // окружающие пробелы съедаются
        assertEquals("", space.toCli(s))
    }

    @Test
    fun unknownFlagFails() {
        assertNull(fromCli("-z 1"))
        val outcome = space.parseDetailed("-z 1")
        assertTrue(outcome is ParseOutcome.Failure)
        assertTrue((outcome as ParseOutcome.Failure).errors.any { "неизвестный" in it })
    }

    @Test
    fun bareValueFails() {
        assertNull(fromCli("naked_value"))
    }

    @Test
    fun exclusionBelongsToStep2NotFromCli() {
        // Жёсткое исключение fake-ttl-rand × ttl — слой Шага 2 (движок);
        // fromCli его НЕ отвергает (контракт Шага 1). Стенд-порт
        // (TestSupport.validateLine) добавляет ошибку как эталон.
        assertNotNull(fromCli("--fake-ttl-rand 4:12 -t 8"))
        assertTrue(TestSupport.validateLine("--fake-ttl-rand 4:12 -t 8").first.isNotEmpty())
    }

    @Test
    fun parseWarningsNeverFail() {
        // Контекстные наблюдения не влияют на успех разбора (Шаг 2 превратит
        // их в декларативные group_context_warnings)
        val outcome = space.parseDetailed("-t 10")
        assertTrue(outcome is ParseOutcome.Success)
        assertTrue((outcome as ParseOutcome.Success).warnings.isEmpty())
    }

    @Test
    fun fullRoundTripRealPackLine() {
        // Полный цикл: реальная строка пака → модель → каноническая строка →
        // та же модель (стабильность канонизации на реальном полотне паков)
        val (_, line) = TestSupport.all52[0]
        val s1 = ok(line)
        val canonical = space.toCli(s1)
        val s2 = ok(canonical)
        assertEquals(s1, s2)
        assertEquals(canonical, space.toCli(s2))
    }
}
