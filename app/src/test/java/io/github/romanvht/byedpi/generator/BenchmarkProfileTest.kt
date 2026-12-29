package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.x2.BenchmarkProfile
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты ПРОФИЛЯ ТЕСТИРОВАНИЯ (P1, этап 9) — чистый JVM, этап 15.
 *
 * benchmarkProfile.computeHash — sha256 канонического описания условий
 * оценки; ключ/запись кэша учитывают профиль. Здесь фиксируется
 * контрактом: детерминизм, порядок доменов НЕ важен (каноническая
 * сортировка), а изменение ЛЮБОГО условия (домены, проба, таймаут, SNI,
 * веса fitness, число прогонов, версия приложения, chaos) даёт ДРУГОЙ
 * профиль — промах кэша вместо переиспользования чужой оценки.
 * Приватность: в канонической строке нет сетевых компонент — она
 * собирается ТОЛЬКО из перечисленных аргументов (SSID/IP туда не входят).
 */
class BenchmarkProfileTest {

    private val domains = listOf("youtube.com", "google.com", "ya.ru")
    private val probe = listOf("vk.com", "ok.ru")
    private val config = FitnessCalculator.FitnessConfig()

    private fun hash(
        d: List<String> = domains,
        p: List<String> = probe,
        timeout: Long = 30,
        sni: String = "ya.ru",
        cfg: FitnessCalculator.FitnessConfig = config,
        runs: Int = 2,
        appVersion: String = "2.1.0",
        chaos: Boolean = false,
    ): String = BenchmarkProfile.computeHash(d, p, timeout, sni, cfg, runs, appVersion, chaos)

    // ------------------------------------------------------- детерминизм

    @Test
    fun hashIsStableOnRepeat() {
        assertEquals(hash(), hash())
    }

    @Test
    fun hashIs64HexLowercase() {
        assertTrue(hash().matches(Regex("[0-9a-f]{64}")))
    }

    // ------------------------------------------ порядок доменов не важен

    @Test
    fun domainOrderDoesNotMatter() {
        assertEquals(hash(), hash(domains.reversed()))
        assertEquals(hash(probe), hash(probe.reversed()))
    }

    // ------------------------------- каждое условие меняет профиль (P1)

    @Test
    fun addedDomainChangesProfile() {
        assertNotEquals(hash(), hash(domains + "netflix.com"))
    }

    @Test
    fun removedDomainChangesProfile() {
        assertNotEquals(hash(), hash(domains.dropLast(1)))
    }

    @Test
    fun timeoutChangesProfile() {
        assertNotEquals(hash(), hash(timeout = 10))
    }

    @Test
    fun sniChangesProfile() {
        assertNotEquals(hash(), hash(sni = "google.com"))
    }

    @Test
    fun fitnessWeightsChangeProfile() {
        assertNotEquals(hash(), hash(cfg = config.copy(wHttps = 0.8f)))
        assertNotEquals(hash(), hash(cfg = config.copy(wVideo = 0.9f)))
        assertNotEquals(hash(), hash(cfg = config.copy(latencyLambda = 0.06f)))
        assertNotEquals(hash(), hash(cfg = config.copy(stabilityFloor = 0.4f)))
    }

    @Test
    fun runsCountChangesProfile() {
        assertNotEquals(hash(), hash(runs = 1))
    }

    @Test
    fun appVersionChangesProfile() {
        assertNotEquals(hash(), hash(appVersion = "2.1.1"))
    }

    @Test
    fun chaosFlagChangesProfile() {
        assertNotEquals(hash(), hash(chaos = true))
    }
}
