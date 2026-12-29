package io.github.romanvht.byedpi.generator.cache

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.generator.x2.X2Result
import io.github.romanvht.byedpi.utility.AndroidAtomicReplace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Кэш оценок стратегий — JSON-файл в filesDir по образцу NetworkProfiles
 * (Gson уже в проекте; Room/DataStore НЕ добавляются — master-promt_v2
 * «АРХИТЕКТУРА» §4).
 *
 * КЛЮЧ: sha256(каноничной toCli-строки + "|" + profileHash) — [keyOf].
 * Канонизация делает -s 1+s ≡ --split 1+s (нюансы п. 2), эквивалентные
 * стратегии делят одну запись. ПРОФИЛЬ ТЕСТИРОВАНИЯ (P1, этап 9):
 * [io.github.romanvht.byedpi.generator.x2.BenchmarkProfile] — условия
 * оценки (домены/таймаут/SNI/веса fitness/прогоны/версия/chaos); записи
 * с другим профилем — несовместимы и не переиспользуются.
 *
 * ЗАПИСЬ ([CacheEntry]): снапшот X2Result БЕЗ rawLog ([X2Snapshot] —
 * приватность §9) + fitness + timestamp + networkFingerprint (ТОЛЬКО
 * sha256-хэш) + profileHash + schemaVersion + x2TestId + каноничная
 * cli-строка (восстановление стратегий «истории» Шагом 5).
 *
 * ИНВАЛИДАЦИЯ (§4):
 * - смена networkFingerprint → записи с fitness ≤ [CacheConfig
 *   .minTrustedFitness] (0.3) помечаются stale=true ([invalidateStale];
 *   P1: граница унифицирована — раньше запись ровно 0.3 не
 *   переиспользовалась и не инвалидиовалась — «мёртвая»);
 * - записи с fitness > порога переживают смену сети — сильные стратегии
 *   остаются кандидатами «истории» для seeding Шага 5;
 * - TTL записи — [CacheConfig.ttlDays] (7 дней, преф
 *   [PREF_CACHE_TTL_DAYS]); просроченные записи не отдаются [get] даже
 *   без инвалидации (ленивая проверка TTL);
 * - get() отдаёт запись только при: !stale, fingerprint совпал, ПРОФИЛЬ
 *   совпал, версия схемы текущая, fitness > порога, не просрочена.
 *
 * ПОЛИТИКА РАЗМЕРА (P1, этап 9): максимум [MAX_ENTRIES] записей (500);
 * при переполнении вытесняются сначала stale (старейшие), затем самые
 * слабые по fitness, затем старейшие; stale-записи старше 30 дней
 * удаляются при сохранении. Политика документирована в README (этап 16).
 *
 * API — suspend ([get]/[put]/[invalidateStale]/[all]/[getAny]); файловый
 * I/O — в Dispatchers.IO; состояние — ОБЩИЙ на файл репозиторий
 * ([repoFor]): мьютекс и in-memory копия записей делится между всеми
 * экземплярами StrategyCache одного файла (две сессии/сервис+Activity
 * не теряют обновления — P1); повторный get/all НЕ перечитывает файл.
 * КАЖДЫЙ метод никогда не бросает: ошибка кэша → log + null/0/false
 * (§9: «ошибка кэша → fallback на X2-прогон»). Битый JSON-файл = пустой
 * кэш (парсинг целиком в try/catch, по образцу NetworkProfiles.loadAll).
 *
 * ХРАНЕНИЕ: один JSON-файл [FILE_NAME] (Map<String, CacheEntry>); атомарная
 * запись — tmp + fsync + атомарная замена ([AtomicReplace], этап 1/P7.1 —
 * стратегия инжектируется; Android-фабрика [forContext] передаёт
 * платформенную реализацию вне ядра кэша, JVM-тесты используют
 * [AtomicReplace.DEFAULT] на Files.move; File.renameTo не заменяет
 * существующий файл на Windows).
 */
class StrategyCache(
    private val file: File,
    private val config: CacheConfig = CacheConfig(),
    /** Часы (мс epoch) — инъекция для тестов TTL. */
    private val now: () -> Long = System::currentTimeMillis,
    /** Приёмник логов (Log недоступен в JVM-тестах). */
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    /**
     * Стратегия атомарной замены файла — инъекция для тестов отказа записи
     * (P7.1): по умолчанию [AtomicReplace.DEFAULT] (чистая JVM-реализация
     * на Files.move; Android-фабрика [forContext] передаёт платформенную).
     */
    private val atomicReplace: AtomicReplace = AtomicReplace.DEFAULT,
) {

    /**
     * Чистая конфигурация кэша (по умолчанию — master-promt §4).
     * Чтение префов (ключи [PREF_CACHE_TTL_DAYS], [PREF_CACHE_MIN_FITNESS])
     * — GeneratorOrchestrator (решение S3/S4).
     */
    data class CacheConfig(
        /** TTL записи, дней (преф, default 7 — «TTL записи 7 дней»). */
        val ttlDays: Long = DEFAULT_TTL_DAYS,
        /**
         * Порог доверия fitness (default 0.3): [get] переиспользует записи
         * со строго БОЛЬШЕ порога; [invalidateStale] при смене fingerprint
         * помечает stale записи ≤ порога (P1: граница унифицирована —
         * запись ровно 0.3 не переиспользуется, но и не «мёртвая»).
         */
        val minTrustedFitness: Float = DEFAULT_MIN_FITNESS,
        /** Максимум записей (P1, этап 9; default [StrategyCache.MAX_ENTRIES]). */
        val maxEntries: Int = MAX_ENTRIES,
    ) {
        val ttlMs: Long get() = ttlDays * 86_400_000L
    }

    /** Общий на файл репозиторий (мьютекс + in-memory копия) — P1. */
    private val repo = repoFor(file, log)

    // ------------------------------------------------------------- API

    /**
     * Ключ записи: sha256(cli + "|" + profileHash), 64 hex-символа.
     * Чистая JVM-функция. Профиль входит в ключ — две оценки одной
     * стратегии при разных условиях тестирования живут раздельно.
     */
    fun keyOf(cli: String, profileHash: String): String =
        NetworkFingerprint.sha256Hex("$cli|$profileHash")

    /**
     * Запись кэша: снапшот [result] БЕЗ rawLog + [fitness] + timestamp +
     * [networkFingerprint] + [profileHash] + [x2TestId]. Повторная запись
     * того же ключа перезаписывает (свежий timestamp, stale=false).
     * Возвращает true, если запись сохранена; ошибка — false + log,
     * НИКОГДА не бросает.
     */
    suspend fun put(
        cli: String,
        result: X2Result,
        fitness: Float,
        networkFingerprint: String,
        x2TestId: String? = null,
        profileHash: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val key = keyOf(cli, profileHash)
            val entry = CacheEntry(
                cli = cli,
                result = X2Snapshot.of(result),
                fitness = fitness,
                timestamp = now(),
                networkFingerprint = networkFingerprint,
                x2TestId = x2TestId,
                stale = false,
                profileHash = profileHash,
                schemaVersion = CacheEntry.SCHEMA_VERSION,
            )
            repo.withLock {
                val map = repo.entriesLocked().toMutableMap()
                map[key] = entry
                repo.saveLocked(pruneLocked(map), atomicReplace)
            }
            true
        } catch (e: Exception) {
            log("cache put failed (${e.javaClass.simpleName})", e)
            false
        }
    }

    /**
     * Запись по ключу sha256([cli] + "|" + [profileHash]) с ПОЛИТИКОЙ
     * попадания: !stale + совпадение [networkFingerprint] + совпадение
     * [profileHash] + текущая версия схемы + fitness > порога + TTL.
     * null — попадания нет (нужен прогон X2), НИКОГДА не бросает.
     */
    suspend fun get(
        cli: String,
        networkFingerprint: String,
        profileHash: String = "",
    ): CacheEntry? = withContext(Dispatchers.IO) {
        try {
            val entry = repo.withLock { repo.entriesLocked()[keyOf(cli, profileHash)] }
            if (entry == null) return@withContext null
            val nowMs = now()
            when {
                entry.stale -> null
                entry.networkFingerprint != networkFingerprint -> null
                entry.profileHash != profileHash -> null
                entry.schemaVersion != CacheEntry.SCHEMA_VERSION -> null
                entry.fitness <= config.minTrustedFitness -> null
                nowMs - entry.timestamp > config.ttlMs -> null
                else -> entry
            }
        } catch (e: Exception) {
            log("cache get failed (${e.javaClass.simpleName})", e)
            null
        }
    }

    /**
     * Адресная запись для ОТОБРАЖЕНИЯ метрик UI (P5/P1, этапы 9/14):
     * запись для [cli] — сначала с совпадающим [profileHash], иначе
     * последняя по timestamp. НЕ для reuse-политики fitness (политика —
     * [get]); НИКОГДА не бросает.
     */
    suspend fun getAny(cli: String, profileHash: String? = null): CacheEntry? =
        withContext(Dispatchers.IO) {
            try {
                repo.withLock {
                    val entries = repo.entriesLocked().values
                        .filter { it.cli == cli && !it.stale }
                    entries.firstOrNull { profileHash != null && it.profileHash == profileHash }
                        ?: entries.maxByOrNull { it.timestamp }
                }
            } catch (e: Exception) {
                log("cache getAny failed (${e.javaClass.simpleName})", e)
                null
            }
        }

    /**
     * Инвалидация: записи ЧУЖОГО fingerprint с fitness ≤ порога (P1:
     * граница унифицирована) и записи старше TTL помечаются stale=true
     * (остаются в файле как история; в [get] не попадают). Возвращает
     * число ПОМЕЧЕННЫХ этим вызовом; ошибка — 0 + log, НИКОГДА не бросает.
     * Идемпотентен (уже stale не считаются).
     */
    suspend fun invalidateStale(currentFingerprint: String): Int = withContext(Dispatchers.IO) {
        try {
            val nowMs = now()
            var marked = 0
            repo.withLock {
                val map = repo.entriesLocked().toMutableMap()
                for ((key, entry) in map) {
                    if (entry.stale) continue
                    val staleByNetwork = entry.networkFingerprint != currentFingerprint &&
                        entry.fitness <= config.minTrustedFitness
                    val staleByTtl = nowMs - entry.timestamp > config.ttlMs
                    if (staleByNetwork || staleByTtl) {
                        map[key] = entry.copy(stale = true)
                        marked++
                    }
                }
                if (marked > 0) repo.saveLocked(pruneLocked(map), atomicReplace)
            }
            if (marked > 0) log("cache invalidated: $marked entries marked stale", null)
            marked
        } catch (e: Exception) {
            log("cache invalidateStale failed (${e.javaClass.simpleName})", e)
            0
        }
    }

    /**
     * Все записи файла (включая stale) — seeding «историей» Шага 5 и
     * диагностики. НИКОГДА не бросает.
     */
    suspend fun all(): List<CacheEntry> = withContext(Dispatchers.IO) {
        try {
            repo.withLock { repo.entriesLocked().values.toList() }
        } catch (e: Exception) {
            log("cache all() failed (${e.javaClass.simpleName})", e)
            emptyList()
        }
    }

    /**
     * ПОЛНАЯ очистка кэша (P5, этап 14 — кнопка «Очистить кэш» в настройках
     * генератора): удаляются ВСЕ записи, включая stale-историю. Возвращает
     * число удалённых записей; ошибка — −1 + log, НИКОГДА не бросает.
     * Осознанное действие пользователя (диалог подтверждения на экране
     * настроек) — переоценка всех стратегий после очистки неизбежна.
     */
    suspend fun clear(): Int = withContext(Dispatchers.IO) {
        try {
            val removed = repo.withLock {
                val count = repo.entriesLocked().size
                repo.saveLocked(emptyMap(), atomicReplace)
                count
            }
            if (removed > 0) log("cache cleared: $removed entries removed", null)
            removed
        } catch (e: Exception) {
            log("cache clear failed (${e.javaClass.simpleName})", e)
            -1
        }
    }

    // ---------------------------------------------- политика размера (P1)

    /**
     * Вытеснение сверх [MAX_ENTRIES] + удаление stale-записей старше
     * [STALE_HISTORY_DAYS]: сначала stale (старейшие), затем самые слабые
     * по fitness, затем старейшие. Чистая функция — вызывается ПОД
     * мьютексом репозитория.
     */
    private fun pruneLocked(map: MutableMap<String, CacheEntry>): Map<String, CacheEntry> {
        val cutoff = now() - STALE_HISTORY_DAYS * 86_400_000L
        val cleaned = map.filterValues { !(it.stale && it.timestamp < cutoff) }
        val limit = config.maxEntries.coerceAtLeast(1)
        if (cleaned.size <= limit) return cleaned
        val surplus = cleaned.size - limit
        val evictKeys = cleaned.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, CacheEntry>> { it.value.stale }
                    .thenBy { it.value.fitness }
                    .thenBy { it.value.timestamp },
            )
            .take(surplus)
            .map { it.key }
        return cleaned.filterKeys { it !in evictKeys }
    }

    // -------------------------------------------------------- репозиторий

    /**
     * Общий на файл репозиторий (P1): мьютекс + in-memory копия записей.
     * Ключ — канонический путь файла: экземпляры StrategyCache одного
     * файла разделяют состояние и сериализуют запись (раньше мьютекс был
     * полем экземпляра — два экземпляра теряли обновления).
     */
    private class Repo(
        val file: File,
        val log: (String, Throwable?) -> Unit,
    ) {
        val mutex = Mutex()
        private val gson = Gson()
        private val mapType = object : TypeToken<MutableMap<String, CacheEntry>>() {}.type
        private var cache: Map<String, CacheEntry>? = null

        /**
         * In-memory записи (под мьютексом вызывающего): первая загрузка
         * читает файл; записи с ЧУЖОЙ версией схемы отбрасываются при
         * загрузке (P1: старые записи несовместимы).
         */
        fun entriesLocked(): Map<String, CacheEntry> {
            cache?.let { return it }
            val loaded: Map<String, CacheEntry> = try {
                if (!file.exists()) {
                    emptyMap()
                } else {
                    file.bufferedReader(Charsets.UTF_8).use { reader ->
                        @Suppress("UNCHECKED_CAST")
                        gson.fromJson<MutableMap<String, CacheEntry>>(reader.readText(), mapType)
                            ?.filterValues { it.schemaVersion == CacheEntry.SCHEMA_VERSION }
                            ?: emptyMap()
                    }
                }
            } catch (e: Exception) {
                log("cache file unreadable, starting empty (${e.javaClass.simpleName})", e)
                emptyMap()
            }
            cache = loaded
            return loaded
        }

        /**
         * Атомарная запись + обновление in-memory копии (под мьютексом).
         * [replace] — стратегия ВЫЗЫВАЮЩЕГО экземпляра (инъекция для
         * тестов отказа записи — P7.1).
         */
        fun saveLocked(map: Map<String, CacheEntry>, replace: AtomicReplace) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(gson.toJson(map).toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                replace.replace(tmp, file)
                cache = map
            } catch (e: Exception) {
                tmp.delete()
                throw IOException("cache atomic replace failed: ${file.name}", e)
            }
        }

        suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
    }

    companion object {
        const val FILE_NAME = "generator_strategy_cache.json"

        /** TTL записи, дней (default 7 — master-promt §4). */
        const val DEFAULT_TTL_DAYS = 7L

        /**
         * Порог доверия fitness (default 0.3): reuse строго больше;
         * stale-пометка при смене сети — ≤ порога (P1: граница 0.3
         * унифицирована — «мёртвых» записей нет).
         */
        const val DEFAULT_MIN_FITNESS = 0.3f

        /** Максимум записей кэша (P1, этап 9; см. KDoc «ПОЛИТИКА РАЗМЕРА»). */
        const val MAX_ENTRIES = 500

        /** Сколько дней хранится история stale-записей (P1, этап 9). */
        const val STALE_HISTORY_DAYS = 30L

        /** Ключ префа TTL (дней) — default-SharedPreferences, Шаг 6. */
        const val PREF_CACHE_TTL_DAYS = "byedpi_gen_cache_ttl_days"

        /** Ключ префа порога доверия fitness — default-SharedPreferences, Шаг 6. */
        const val PREF_CACHE_MIN_FITNESS = "byedpi_gen_cache_min_fitness"

        /** Репозитории по каноническому пути файла (общий мьютекс/копия). */
        private val repos = ConcurrentHashMap<String, Repo>()

        private fun repoFor(file: File, log: (String, Throwable?) -> Unit): Repo {
            // computeIfAbsent — API 24 (lint NewApi при minSdk 21) —
            // эквивалент через putIfAbsent (API 1+).
            val path = file.canonicalPath
            val existing = repos[path]
            if (existing != null) return existing
            val created = Repo(file, log)
            return repos.putIfAbsent(path, created) ?: created
        }

        /** Фабрика для приложения: файл в filesDir, логи в Log-паттерн проекта. */
        fun forContext(context: Context, config: CacheConfig = CacheConfig()): StrategyCache =
            StrategyCache(
                file = File(context.applicationContext.filesDir, FILE_NAME),
                config = config,
                log = { msg, t ->
                    if (t == null) Log.i(TAG, msg) else Log.w(TAG, msg, t)
                },
                atomicReplace = AndroidAtomicReplace,
            )
    }
}

private const val TAG = "StrategyCache"
