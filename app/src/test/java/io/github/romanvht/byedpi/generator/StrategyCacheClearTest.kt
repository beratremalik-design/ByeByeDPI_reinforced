package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.cache.AtomicReplace
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.generator.x2.X2ResultParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Тесты ПОЛНОЙ очистки кэша (P5, этап 14 — кнопка «Очистить кэш» в
 * настройках генератора): [StrategyCache.clear] удаляет ВСЕ записи,
 * включая stale-историю, идемпотентен и не роняет поиск при ошибке.
 * Паттерн — [StrategyCacheTest]: файл во временной папке JUnit, без
 * Robolectric/новых зависимостей.
 */
class StrategyCacheClearTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val canonicalCli: String by lazy {
        val line = TestSupport.packS22.first().second
        val strategy = TestSupport.space.fromCli(line)
        assertNotNull(strategy)
        TestSupport.space.toCli(strategy!!)
    }

    private val realA1Result by lazy {
        X2ResultParser.parse(TestSupport.x2Report("x2_report_A1_full.txt")).result
    }

    private fun newCache(): StrategyCache = StrategyCache(
        file = File(tmp.root, StrategyCache.FILE_NAME),
        config = StrategyCache.CacheConfig(),
    )

    private fun putTwoEntries(cache: StrategyCache) = runBlocking {
        val fitness = FitnessCalculator.calculate(realA1Result)
        assertTrue(cache.put(canonicalCli, realA1Result, fitness, "fp_A", profileHash = "p1"))
        assertTrue(
            cache.put(
                TestSupport.packS22[1].second.let { line ->
                    val strategy = TestSupport.space.fromCli(line)
                    TestSupport.space.toCli(strategy!!)
                },
                realA1Result, 0.4f, "fp_A", profileHash = "p1",
            ),
        )
    }

    @Test
    fun clearRemovesAllEntriesIncludingStale() = runBlocking {
        val cache = newCache()
        putTwoEntries(cache)
        assertEquals(2, cache.all().size)
        assertEquals(2, cache.clear())
        assertEquals(0, cache.all().size)
        // записи недоступны ни по какому профилю
        assertNull(cache.get(canonicalCli, "fp_A", profileHash = "p1"))
        assertNull(cache.getAny(canonicalCli, profileHash = "p1"))
    }

    @Test
    fun clearIsIdempotent_andFileBecomesEmpty() = runBlocking {
        val cache = newCache()
        putTwoEntries(cache)
        assertEquals(2, cache.clear())
        assertEquals(0, cache.clear())
        assertEquals(0, cache.all().size)
        // файл существует (пустой JSON) — перезапуск сессии не ломается
        val text = File(tmp.root, StrategyCache.FILE_NAME).readText()
        assertTrue(text.contains("{"))
    }

    @Test
    fun cacheWorksAfterClear() = runBlocking {
        val cache = newCache()
        putTwoEntries(cache)
        cache.clear()
        val fitness = FitnessCalculator.calculate(realA1Result)
        assertTrue(cache.put(canonicalCli, realA1Result, fitness, "fp_B", profileHash = "p2"))
        assertEquals(fitness, cache.get(canonicalCli, "fp_B", profileHash = "p2")!!.fitness, 1e-6f)
    }

    @Test
    fun clearFailureReturnsMinusOneSentinel() = runBlocking {
        val failing = StrategyCache(
            file = File(tmp.root, StrategyCache.FILE_NAME),
            config = StrategyCache.CacheConfig(),
            atomicReplace = AtomicReplace { _, _ ->
                throw IOException("simulated clear failure")
            },
        )
        // -1 — признак ошибки для UI (не «успех с -1 записью»)
        assertEquals(-1, failing.clear())
    }
}
