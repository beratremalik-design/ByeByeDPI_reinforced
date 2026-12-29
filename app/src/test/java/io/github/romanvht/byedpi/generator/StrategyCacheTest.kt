package io.github.romanvht.byedpi.generator

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.generator.cache.AtomicReplace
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
import java.io.IOException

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
 * - конкурентные put (обвязка Шага 5/6) не теряют записи;
 * - «ошибка кэша → fallback»: битый файл = пустой кэш, самовосстановление.
 *
 * Тесты чистые JVM: вместо android.util.AtomicFile класс пишет tmp+
 * атомарную замену (AtomicReplace — Files.move на JVM; см. KDoc
 * StrategyCache), файл — во временную папку JUnit, часы —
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
        maxEntries: Int = StrategyCache.MAX_ENTRIES,
        log: (String, Throwable?) -> Unit = { _, _ -> },
        atomicReplace: AtomicReplace = AtomicReplace.DEFAULT,
    ): StrategyCache = StrategyCache(
        file = cacheFile(),
        config = StrategyCache.CacheConfig(
            ttlDays = ttlDays, minTrustedFitness = minTrustedFitness, maxEntries = maxEntries,
        ),
        now = now,
        log = log,
        atomicReplace = atomicReplace,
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
        // Ключ карты в файле = sha256(cli + "|" + profileHash) — контракт §4
        // + профиль тестирования (P1, этап 9; put без профиля → "").
        assertEquals(cache.keyOf(canonicalCli, ""), json.keys.first())
        // В записи хранится и сама каноничная строка (Шаг 5: восстановление).
        assertEquals(canonicalCli, json.values.first().cli)
        // Профиль и версия схемы фиксируются в записи.
        assertEquals("", json.values.first().profileHash)
        assertEquals(io.github.romanvht.byedpi.generator.cache.CacheEntry.SCHEMA_VERSION,
            json.values.first().schemaVersion)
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
        assertNotEqualsRef(cache.keyOf(canonicalCli, ""), cache.keyOf(secondCanonical, ""))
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

    // ------------------------- атомарная запись файла (этап 1, P7.1)

    @Test
    fun twoSequentialPutsOverwriteExistingFile() = runBlocking {
        val cache = newCache()
        // P7.1: File.renameTo не заменяет существующий файл на Windows —
        // атомарная замена обязана перезаписывать. Два put подряд в ОДИН файл.
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        assertTrue(cache.put(canonicalCli, realA1Result, 0.55f, "fp_A"))
        assertEquals(1, cache.all().size)
        assertEquals(0.55f, cache.get(canonicalCli, "fp_A")!!.fitness, 1e-6f)
    }

    @Test
    fun successfulPutLeavesNoTmpFiles() = runBlocking {
        val cache = newCache()
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        val leftovers = tmp.root.listFiles().orEmpty()
            .filter { it.name.endsWith(".tmp") }
        assertTrue("после успешного put не должно быть .tmp-мусора: $leftovers",
            leftovers.isEmpty())
        assertEquals(1, tmp.root.listFiles().orEmpty().count { !it.isDirectory })
    }

    @Test
    fun replaceFailureReturnsFalseAndKeepsTargetIntact() = runBlocking {
        // Первая запись — успешная (файл создан).
        val cache = newCache()
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        val before = cacheFile().readText(Charsets.UTF_8)

        // Второй экземпляр с ЗАВЕДОМО ОТКАЗНЫЙ заменой файла.
        val failing = newCache(atomicReplace = AtomicReplace { _, _ ->
            throw IOException("simulated atomic replace failure")
        })
        assertFalse("ошибка замены → put=false, без исключения наружу",
            failing.put("weak -s 1", realA1Result, 0.2f, "fp_A"))
        // Целевой файл не повреждён и не подменён частичной записью.
        assertEquals(before, cacheFile().readText(Charsets.UTF_8))
        // .tmp-мусор удалён, старая запись по-прежнему читается.
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        assertNotNull(newCache().get(canonicalCli, "fp_A"))
    }

    // ----------------------- профиль тестирования / границы / лимит (P1, этап 9)

    @Test
    fun `смена профиля тестирования - промах кэша`() = runBlocking {
        val cache = newCache()
        cache.put(canonicalCli, realA1Result, 0.9f, "fp_A", profileHash = "profile-1")
        assertNull("другой профиль (сменился SNI/домены/веса) — не переиспользуется",
            cache.get(canonicalCli, "fp_A", profileHash = "profile-2"))
        assertNotNull("тот же профиль — попадание",
            cache.get(canonicalCli, "fp_A", profileHash = "profile-1"))
        // Две записи одной стратегии при разных профилях живут раздельно.
        cache.put(canonicalCli, realA1Result, 0.5f, "fp_A", profileHash = "profile-2")
        assertEquals(2, cache.all().size)
        assertEquals(0.5f, cache.get(canonicalCli, "fp_A", "profile-2")!!.fitness, 1e-6f)
    }

    @Test
    fun `записи старой схемы - отбрасываются при загрузке`() = runBlocking {
        // Запись schema_version=1 (до этапа 9) — несовместима, в get не отдаётся.
        val legacyJson = """{"k":{"cli":"legacy -s 1","result":{"https":0.9,"videoStart":null,
            "dnsMedianMs":null,"latencyMs":100,"pass1":null,"pass2":null,"stability":null},
            "fitness":0.9,"timestamp":${System.currentTimeMillis()},
            "network_fingerprint":"fp_A","x2_test_id":null,"stale":false,"schema_version":1}}"""
        cacheFile().writeText(legacyJson, Charsets.UTF_8)
        val cache = newCache()
        assertNull("старая запись без профиля/схемы не возвращается",
            cache.get("legacy -s 1", "fp_A"))
        assertTrue(cache.all().isEmpty())
    }

    @Test
    fun `граница 03 - унифицирована get не переиспользует invalidate помечает stale`() = runBlocking {
        val cache = newCache()
        val fpA = "fp_network_A"
        // fitness РОВНО 0.3: get НЕ переиспользует (строго больше).
        cache.put(canonicalCli, realA1Result, 0.3f, fpA)
        assertNull(cache.get(canonicalCli, fpA))
        // P1: invalidateStale при смене сети помечает ≤ 0.3 (была «мёртвая»).
        assertEquals("запись ровно 0.3 инвалидируется при смене сети",
            1, cache.invalidateStale("fp_network_B"))
        assertTrue(cache.all().single().stale)
    }

    @Test
    fun `два экземпляра на один файл - общее состояние без потерь`() = runBlocking {
        // P1: мьютекс и in-memory копия общие на файл (канонический путь).
        val cache1 = newCache()
        val cache2 = newCache()
        assertTrue(cache1.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        assertNotNull("второй экземпляр видит запись первого (общая копия)",
            cache2.get(canonicalCli, "fp_A"))
        // drop(1): первая строка пака == canonicalCli — берём 3 ДРУГИЕ.
        val lines = TestSupport.packS22.drop(1).take(3)
            .map { TestSupport.space.toCli(TestSupport.space.fromCli(it.second)!!) }
        val results = lines.map { cli ->
            async(Dispatchers.IO) { cache2.put(cli, realA1Result, 0.8f, "fp_A") }
        }.awaitAll()
        assertTrue(results.all { it })
        assertEquals("put обоих экземпляров не теряют записи", 4, cache1.all().size)
    }

    @Test
    fun `in-memory копия - повторный get не перечитывает файл`() = runBlocking {
        val cache = newCache()
        assertTrue(cache.put(canonicalCli, realA1Result, 0.9f, "fp_A"))
        assertNotNull(cache.get(canonicalCli, "fp_A"))
        // Файл удалён — in-memory копия продолжает отдавать запись.
        cacheFile().delete()
        assertNotNull("get после удаления файла — из памяти", cache.get(canonicalCli, "fp_A"))
        // Следующий put восстанавливает файл.
        assertTrue(cache.put(canonicalCli, realA1Result, 0.95f, "fp_A"))
        assertTrue(cacheFile().exists())
    }

    @Test
    fun `лимит размера - вытесняются слабые и stale`() = runBlocking {
        val cache = newCache(maxEntries = 5)
        val fp = "fp_A"
        // 4 сильные + 1 слабая + 1 stale-старая; лимит 5 → слабая вытесняется.
        repeat(4) { i ->
            cache.put("strong-$i -s 1", realA1Result, 0.9f, fp)
        }
        cache.put("weak -s 1", realA1Result.copy(https = 0.05f), 0.05f, fp)
        cache.put("stale-old -s 1", realA1Result, 0.8f, fp)
        // Помечаем последнюю stale «вручную» через смену сети + слабый fitness.
        cache.put("stale-weak -s 1", realA1Result.copy(https = 0.1f), 0.1f, "fp_OLD")
        cache.invalidateStale(fp) // stale-weak помечена stale (0.1 ≤ 0.3, чужая сеть)

        val all = cache.all()
        assertTrue("записей не больше лимита", all.size <= 5)
        val clis = all.map { it.cli }
        assertTrue("сильные переживают вытеснение",
            (0 until 4).all { "strong-$it -s 1" in clis })
        assertTrue("слабые вытесняются первыми", "weak -s 1" !in clis)
    }

    @Test
    fun `getAny - совпадающий профиль или последняя запись`() = runBlocking {
        // Инъекция инкрементных часов: два put подряд на системных часах
        // могут получить ОДНУ метку (тай-брейк maxByOrNull неоднозначен —
        // флейк; этап 14: счётчик делает «последнюю запись» детерминированной)
        var clock = 1_000_000L
        val cache = newCache(now = { ++clock })
        cache.put(canonicalCli, realA1Result, 0.9f, "fp_A", profileHash = "p1")
        cache.put(canonicalCli, realA1Result.copy(https = 0.6f), 0.6f, "fp_A", profileHash = "p2")
        assertEquals("совпадающий профиль — приоритет",
            0.9f, cache.getAny(canonicalCli, "p1")!!.fitness, 1e-6f)
        assertEquals("без профиля — последняя по времени",
            0.6f, cache.getAny(canonicalCli)!!.fitness, 1e-6f)
        assertNull("чужая стратегия — null", cache.getAny("unknown -s 1"))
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
