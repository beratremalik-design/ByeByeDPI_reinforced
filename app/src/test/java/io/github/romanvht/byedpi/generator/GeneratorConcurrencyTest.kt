package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.FacadeX2Runner
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.orchestrator.SessionGuard
import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.search.X2RunOutcome
import io.github.romanvht.byedpi.generator.x2.X2Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Тесты «один активный X2-прогон» (этап 2, K1a — idea.md):
 * - дефолт [SearchConfig.concurrency] и [GenerationParams.concurrency] = 1
 *   (параллельные прогоны не поддерживаются односессионным движком);
 * - [FacadeX2Runner] сериализует вызовы общим на процесс шлюзом —
 *   параллельные вызовы не перекрываются (max concurrent == 1), в том
 *   числе между РАЗНЫМИ экземплярами раннера (две сессии/две Activity);
 * - [SessionGuard] — fail-fast: второй запуск при активной первой сессии
 *   получает отказ, после освобождения шлюза старт снова возможен.
 *
 * Политика «fail-fast вместо ожидания в очереди» зафиксирована в KDoc
 * [SessionGuard] (решение этапа 2).
 */
class GeneratorConcurrencyTest {

    // ------------------------------------------------------- дефолты (K1a)

    @Test
    fun `дефолтная конфигурация поиска - concurrency 1`() {
        assertEquals("SearchConfig.DEFAULT_CONCURRENCY должен быть 1 (K1a)",
            1, SearchConfig.DEFAULT_CONCURRENCY)
        assertEquals("дефолт SearchConfig() — 1", 1, SearchConfig().concurrency)
        assertEquals("дефолт GenerationParams() — 1",
            1, GenerationParams().concurrency)
        // Границы 1..4 остаются зарезервированными (этап 2).
        assertEquals(1, SearchConfig.CONC_MIN)
        assertEquals(4, SearchConfig.CONC_MAX)
    }

    // ---------------------------------------- сериализация раннера (K1a)

    /**
     * Максимум одновременных вызовов бенчмарка — [FacadeX2Runner]
     * обязан сериализовать даже параллельных вызывающих.
     */
    private class ConcurrencyProbe {
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val started = AtomicInteger()

        suspend fun probe(cli: String, delayMs: Long): X2RunOutcome? {
            started.incrementAndGet()
            val current = inFlight.incrementAndGet()
            maxInFlight.updateAndGet { prev -> maxOf(prev, current) }
            try {
                delay(delayMs)
                return X2RunOutcome(
                    result = X2Result(
                        https = 0.5f, videoStart = null, dnsMedianMs = null,
                        latencyMs = 0L, pass1 = null, pass2 = null,
                        stability = null, rawLog = "probe: $cli",
                    ),
                )
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    @Test
    fun `параллельные вызовы одного раннера не перекрываются`() = runBlocking {
        val probe = ConcurrencyProbe()
        val runner = FacadeX2Runner { cli -> probe.probe(cli, delayMs = 25) }

        val outcomes = coroutineScope {
            (1..6).map { i -> async(Dispatchers.IO) { runner.run("cli-$i") } }.awaitAll()
        }

        assertEquals("все вызовы выполнены", 6, probe.started.get())
        assertEquals("максимум одновременных X2-прогонов — 1 (K1a)",
            1, probe.maxInFlight.get())
        assertTrue("все прогоны вернули результат", outcomes.all { it != null })
    }

    @Test
    fun `два экземпляра раннера сериализуются общим шлюзом`() = runBlocking {
        // K1a: две сессии (два экземпляра FacadeX2Runner — сервис + Activity)
        // не должны получить два одновременных X2-прогона.
        val probe = ConcurrencyProbe()
        val runnerA = FacadeX2Runner { cli -> probe.probe(cli, delayMs = 25) }
        val runnerB = FacadeX2Runner { cli -> probe.probe(cli, delayMs = 25) }

        coroutineScope {
            val a = async(Dispatchers.IO) { runnerA.run("cli-A") }
            val b = async(Dispatchers.IO) { runnerB.run("cli-B") }
            listOf(a, b).awaitAll()
        }

        assertEquals(2, probe.started.get())
        assertEquals("шлюз общий на процесс — прогоны не перекрываются",
            1, probe.maxInFlight.get())
    }

    // ---------------------------------------------------- SessionGuard (K1a)

    @Test
    fun `второй старт сессии при активной первой - fail fast отказ`() {
        val guard = SessionGuard()
        assertTrue("первый старт захватывает шлюз", guard.tryAcquire())
        assertFalse("второй запуск при активной первой — немедленный отказ",
            guard.tryAcquire())
        guard.release()
        assertTrue("после освобождения шлюза старт снова возможен",
            guard.tryAcquire())
        guard.release()
        // Двойное release безвредно (идемпотентно): шлюз остаётся свободным.
        guard.release()
        assertTrue(guard.tryAcquire())
        guard.release()
    }

    @Test
    fun `процессный шлюз - один экземпляр на процесс`() {
        // forProcess() возвращает один и тот же экземпляр — шлюз общий
        // для всех экземпляров оркестратора (переживает пересоздание UI).
        val a = SessionGuard.forProcess()
        val b = SessionGuard.forProcess()
        assertTrue(a === b)
        // Освобождаем, если параллельный тест оставил занятым (свойство
        // singleton — аккуратность в общей инфраструктуре тестов).
        a.release()
        assertTrue(a.tryAcquire())
        assertFalse(b.tryAcquire())
        a.release()
    }
}
