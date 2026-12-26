package io.github.romanvht.byedpi.generator

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.generator.cache.CacheEntry
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import io.github.romanvht.byedpi.generator.x2.X2Result
import io.github.romanvht.byedpi.generator.x2.X2ResultParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Тесты StrategyCache — Шаг 4 (master-promt_v2 §4, ПЛАН §2/S4):
 * - put/get roundtrip (реальная стратегия пака S + РЕАЛЬНЫЙ X2-отчёт
 *   фикстур Шага 3);
 * - stale при смене networkFingerprint (fitness < 0.3);
 * - TTL-инвалидация (7 дней, ленивая проверка в get + invalidateStale);
 * - в файле кэша НЕТ rawLog/IMEI/MAC/координат/компонент отпечатка
 *   (приватность §9, п. 11) — хэш-только хранение;
 * - политика попадания §9: повтор с тем же fingerprint не переоценивает
 *   fitness > 0.3;
 * - конкурентные put (concurrency 3 Шага 5) не теряют записи;
 * - «ошибка кэша → fallback»: битый файл = пустой кэш, самовосстановление.
 *
 * Тесты чистые JVM: вместо android.util.AtomicFile класс пишет tmp+rename
 * (см. KDoc StrategyCache), файл — во временную папку JUnit, часы —
 * инъекция. Robolectric/новые зависимости НЕ добавляются.
 */
class StrategyCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val gson = Gson()
    private val mapType = object : TypeToken<Map<String, CacheEntry>>() {}.type

    // ------------------------------------------------------------ фикс.

    /** Реальная стратегия пака S №1: fromCli → каноничный toCli (контракт ключа). */
    private val canonicalCli: String by lazy {
        val line = TestSupport.packS22.first().second
        val strategy = TestSupport.space.fromCli(line)
        assertNotNull("стратегия пака S №1 обязана парситься", strategy)
        TestSupport.space.toCli(strategy!!)
    }

    /** РЕАЛЬНЫЙ X2-результат фикстуры Шага 3 (A1 полный: 27/27, 2 прогона). */
    private val realA1Result: X2Result by lazy {
        X2ResultParser.parse(TestSupport.x2Report("x2_report_A1_full.txt")).result
    }

    private fun cacheFile(): File = File(tmp.root, StrategyCache.FILE_NAME)

    private fun newCache(
        now: () -> Long = System::currentTimeMillis,
        ttlDays: Long = StrategyCache.DEFAULT_TTL_DAYS,
        minTrustedFitness: Float = StrategyCache.DEFAULT_MIN_FITNESS,
        log: (String, Throwable?) -> Unit = { _, _ -> },
    ): StrategyCache = StrategyCache(
        file = cacheFile(),
        config = StrategyCache.CacheConfig(ttlDays = ttlDays, minTrustedFitness = minTrustedFitness),
        now = now,
        log = log,
    )

    private fun readJson(file: File): Map<String, CacheEntry> = gson.fromJson(file.readText(), mapType)

    // --------------------------------- roundtrip и структура файла (ПЛАН)

    @Test
    fun putGetRoundtripRealStrategyAndReport() = runBlocking {
        val cache = newCache()
        val fingerprint = NetworkFingerprintTestHash.sample
        val fitness = FitnessCalculator.calculate(realA1Result)
        val x2TestId = "20261226_101500_one_test"

        assertTrue(cache.put(canonicalCli, realA1Result, fitness, fingerprint, x2TestId))

        val hit = cache.get(canonicalCli, fingerprint)
        assertNotNull("запись должна попасть из кэша", hit)
        // Снапшот = X2Result БЕЗ rawLog: все остальные поля идентичны.
        assertEquals(realA1Result.copy(rawLog = ""), hit!!.result.toX2Result())
        assertEquals(fitness, hit.fitness, 1e-6f)
        assertEquals(fingerprint, hit.networkFingerprint)
        assertEquals(x2TestId, hit.x2TestId)
        assertFalse(hit.stale)
    }

    @Test
    fun fileKeyIsSha256OfCanonicalCli() = runBlocking {
        val cache = newCache()
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, NetworkFingerprintTestHash.sample))
        val json = readJson(cacheFile())
        assertEquals(1, json.size)
        // Ключ карты в файле = sha256(toCli(strategy)) — контракт §4.
        assertEquals(cache.keyOf(canonicalCli), json.keys.first())
        // В записи хранится и сама каноничная строка (Шаг 5: восстановление).
        assertEquals(canonicalCli, json.values.first().cli)
    }

    @Test
    fun missingFileStartsEmpty() = runBlocking {
        val cache = newCache()
        assertNull(cache.get(canonicalCli, NetworkFingerprintTestHash.sample))
        assertTrue(cache.all().isEmpty())
        assertEquals(0, cache.invalidateStale(NetworkFingerprintTestHash.sample))
        assertFalse(cacheFile().exists())
    }

    // -------------------------- приватность файла (ПЛАН: нет rawLog/IMEI/MAC/координат)

    @Test
    fun noRawLogOrPrivateDataInCacheFile() = runBlocking {
        val cache = newCache()
        // Компоненты отпечатка с «секретами» — в файле должен остаться
        // ТОЛЬКО хэш (NetworkFingerprint, п. 11: компоненты не пишутся).
        val secretSsid = "SecretHomeNet"
        val secretDns = "secret.dns.example"
        val secretRange = "192.168.77.0/24"
        val fingerprint = NetworkFingerprintTestHash.hashOfComponents(
            type = "wifi", ssid = secretSsid, privateDns = secretDns, ipRange = secretRange,
        )
        // rawLog с «чувствительным» содержимым — в кэш не попадает (§9).
        val rawLogSecret = "RAW_LOG_SECRET IMEI=356938035643809 MAC=a4:83:e7:xx MAC2=coords 55.75,37.61"
        val result = realA1Result.copy(rawLog = rawLogSecret)

        assertTrue(cache.put(canonicalCli, result, 0.9f, fingerprint))

        val text = cacheFile().readText(Charsets.UTF_8)
        for (secret in listOf(
            rawLogSecret, "rawLog", "IMEI", "356938035643809",
            "a4:83:e7", "55.75", secretSsid, secretDns, secretRange,
        )) {
            assertFalse("в файле кэша не должно быть «$secret»", text.contains(secret))
        }
        // ... но хэш отпечатка присутствует (инвалидация работает по нему).
        assertTrue(text.contains(fingerprint))
        // И структурные поля записи на месте.
        assertTrue(text.contains("\"network_fingerprint\"") &&
            text.contains("\"fitness\"") && text.contains("\"timestamp\""))
    }

    // ----------------------------------- политика попадания get (§9, §4)

    @Test
    fun getRejectsFitnessAtOrBelowTrustThreshold() = runBlocking {
        val cache = newCache()
        val fp = NetworkFingerprintTestHash.sample
        // fitness ровно 0.3 — НЕ переиспользуется (§9: строго «> 0.3»).
        cache.put(canonicalCli, realA1Result, 0.3f, fp)
        assertNull(cache.get(canonicalCli, fp))
        // 0.299 — тоже нет.
        cache.put(canonicalCli, realA1Result, 0.299f, fp)
        assertNull(cache.get(canonicalCli, fp))
        // 0.31 — переиспользуется.
        cache.put(canonicalCli, realA1Result, 0.31f, fp)
        assertNotNull(cache.get(canonicalCli, fp))
    }

    @Test
    fun getRejectsForeignFingerprint() = runBlocking {
        val cache = newCache()
        cache.put(canonicalCli, realA1Result, 0.9f, "fp_network_A")
        assertNull("чужая сеть — попадания нет (нужен прогон на этой сети)",
            cache.get(canonicalCli, "fp_network_B"))
        assertNotNull(cache.get(canonicalCli, "fp_network_A"))
    }

    @Test
    fun staleEntryIsNeverReturnedEvenWithMatchingFingerprint() = runBlocking {
        val cache = newCache()
        // Слабая запись сети A (fitness < 0.3) помечается stale при смене
        // сети → get на ИСХОДНОЙ сети тоже не отдаёт (статус сильнее ключа).
        cache.put(canonicalCli, realA1Result, 0.1f, "fp_network_A")
        assertEquals(1, cache.invalidateStale("fp_network_B"))
        assertNull(cache.get(canonicalCli, "fp_network_A"))
        assertNull(cache.get(canonicalCli, "fp_network_B"))
    }

    // ----------------------------------------- TTL-инвалидация (ПЛАН)

    @Test
    fun ttlExpiryRejectedLazilyInGet() = runBlocking {
        var t = 1_700_000_000_000L
        val cache = newCache(now = { t })
        cache.put(canonicalCli, realA1Result, 0.9f, NetworkFingerprintTestHash.sample)

        val ttlMs = 7L * 86_400_000L
        t += ttlMs - 1
        assertNotNull("запись на границе TTL жива", cache.get(canonicalCli, NetworkFingerprintTestHash.sample))
        t += 2 // ttl + 1
        assertNull("запись старше TTL не отдаётся даже без invalidateStale",
            cache.get(canonicalCli, NetworkFingerprintTestHash.sample))
    }

    @Test
    fun invalidateStaleMarksExpiredEntriesByTtl() = runBlocking {
        var t = 1_700_000_000_000L
        val cache = newCache(now = { t })
        cache.put(canonicalCli, realA1Result, 0.9f, NetworkFingerprintTestHash.sample)

        t += 8L * 86_400_000L // 8 дней > TTL 7
        assertEquals(1, cache.invalidateStale(NetworkFingerprintTestHash.sample))
        val entry = cache.all().single()
        assertTrue("просроченная запись помечена stale (остаётся как история)", entry.stale)
        // Идемпотентность: повторная инвалидация ничего не помечает.
        assertEquals(0, cache.invalidateStale(NetworkFingerprintTestHash.sample))
    }

    // ----------------------- смена networkFingerprint (ПЛАН: stale < 0.3)

    @Test
    fun networkChangeMarksOnlyLowFitnessEntriesStale() = runBlocking {
        val cache = newCache()
        // Слабая стратегия сети A (0.1) + сильная (0.8), обе с fp_network_A.
        cache.put("weak -s 1", realA1Result.copy(https = 0.1f), 0.1f, "fp_network_A")
        cache.put(canonicalCli, realA1Result, 0.8f, "fp_network_A")

        assertEquals(1, cache.invalidateStale("fp_network_B"))
        val byStale = cache.all().associateBy { it.cli }
        assertTrue("слабая запись чужой сети → stale", byStale["weak -s 1"]!!.stale)
        assertFalse("сильная запись переживает смену сети (кандидат истории Шага 5)",
            byStale[canonicalCli]!!.stale)
    }

    @Test
    fun sameFingerprintInvalidatesNothing() = runBlocking {
        val cache = newCache()
        // Тот же fingerprint: слабая запись остаётся не-stale (её просто
        // не отдаёт get по порогу fitness); сильная — переиспользуется.
        cache.put("weak -s 1", realA1Result.copy(https = 0.1f), 0.1f, "fp_network_A")
        cache.put(canonicalCli, realA1Result, 0.8f, "fp_network_A")
        assertEquals(0, cache.invalidateStale("fp_network_A"))
        assertTrue(cache.all().none { it.stale })
        assertNotNull(cache.get(canonicalCli, "fp_network_A"))
    }

    // ------------------------------------------- перезапись и восстановление

    @Test
    fun putOverwritesAndRestoresStaleEntry() = runBlocking {
        val cache = newCache()
        cache.put(canonicalCli, realA1Result, 0.1f, "fp_network_A")
        cache.invalidateStale("fp_network_B")
        assertTrue(cache.all().single().stale)

        // Переоценка на новой сети: запись перезаписывается, stale сбрасывается.
        assertTrue(cache.put(canonicalCli, realA1Result, 0.6f, "fp_network_B"))
        val entry = cache.all().single()
        assertFalse(entry.stale)
        assertEquals(0.6f, entry.fitness, 1e-6f)
        assertEquals("fp_network_B", entry.networkFingerprint)
        assertEquals(1, cache.all().size)
        assertNotNull(cache.get(canonicalCli, "fp_network_B"))
    }

    @Test
    fun distinctStrategiesGetDistinctEntries() = runBlocking {
        val cache = newCache()
        val secondCli = TestSupport.packS22[1].second
        val secondStrategy = TestSupport.space.fromCli(secondCli)!!
        val secondCanonical = TestSupport.space.toCli(secondStrategy)
        cache.put(canonicalCli, realA1Result, 0.9f, "fp_A")
        cache.put(secondCanonical, realA1Result, 0.7f, "fp_A")
        assertEquals(2, cache.all().size)
        // Разные ключи, обе доступны по своим строкам.
        assertNotEqualsRef(cache.keyOf(canonicalCli), cache.keyOf(secondCanonical))
        assertNotNull(cache.get(secondCanonical, "fp_A"))
    }

    // -------------------------------------- надёжность (§9: fallback на X2)

    @Test
    fun corruptedFileStartsEmptyAndSelfHeals() = runBlocking {
        cacheFile().writeText("{{{ не JSON вовсе", Charsets.UTF_8)
        val cache = newCache()
        assertNull("битый файл = пустой кэш, get не бросает",
            cache.get(canonicalCli, NetworkFingerprintTestHash.sample))
        assertTrue(cache.all().isEmpty())
        // put поверх битого файла самовосстанавливает хранилище.
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        assertNotNull(cache.get(canonicalCli, "fp_A"))
        assertEquals(1, readJson(cacheFile()).size)
    }

    @Test
    fun concurrentPutsDoNotLoseEntries() = runBlocking {
        val cache = newCache()
        // Шаг 5: до 3 параллельных X2-оценок → 3 параллельных put в один файл.
        val lines = TestSupport.packS22.take(3).map { TestSupport.space.toCli(TestSupport.space.fromCli(it.second)!!) }
        val results = lines.map { cli ->
            async(Dispatchers.IO) { cache.put(cli, realA1Result, 0.85f, "fp_A") }
        }.awaitAll()
        assertTrue("все put успешны", results.all { it })
        assertEquals("Mutex сериализует запись — ни одна стратегия не потеряна", 3, cache.all().size)
    }

    @Test
    fun x2TestIdSurvivesRoundtrip() = runBlocking {
        val cache = newCache()
        // null (прогон не через полный X2) и значение — оба случая.
        cache.put(canonicalCli, realA1Result, 0.9f, "fp_A", x2TestId = null)
        assertNull(cache.get(canonicalCli, "fp_A")!!.x2TestId)
        cache.put(canonicalCli, realA1Result, 0.9f, "fp_A", x2TestId = "20261226_120000_all_tests_of_the_pack")
        assertEquals("20261226_120000_all_tests_of_the_pack",
            cache.get(canonicalCli, "fp_A")!!.x2TestId)
    }

    /** Локальная обёртка assertNotEquals (модуль junit без корутин-ассертов). */
    private fun assertNotEqualsRef(a: String, b: String) = assertTrue(a != b)
}

/**
 * Хэши-константы для тестов кэша: чистый вызов [NetworkFingerprint.hash]
 * (internal — доступен тестам модуля). Отдельный объект — чтобы не
 * тащить в тесты кэша Android-часть поставщика отпечатка.
 */
object NetworkFingerprintTestHash {
    val sample: String = io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
        .hash("wifi", "HomeNet", "dns.google", "192.168.1.0/24")

    fun hashOfComponents(type: String, ssid: String, privateDns: String, ipRange: String): String =
        io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
            .hash(type, ssid, privateDns, ipRange)
}
