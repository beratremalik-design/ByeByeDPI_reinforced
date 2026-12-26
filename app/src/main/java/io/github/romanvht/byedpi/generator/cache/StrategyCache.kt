package io.github.romanvht.byedpi.generator.cache

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.generator.x2.X2Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Кэш оценок стратегий — JSON-файл в filesDir по образцу NetworkProfiles
 * (Gson уже в проекте; Room/DataStore НЕ добавляются — master-promt_v2
 * «АРХИТЕКТУРА» §4).
 *
 * КЛЮЧ: sha256(КАНОНИЗИРОВАННОЙ toCli-строки) — [keyOf]. Вызывающий код
 * (Шаги 5/6) обязан передавать строку из StrategyParamSpace.toCli:
 * канонизация делает -s 1+s ≡ --split 1+s (нюансы п. 2), поэтому
 * эквивалентные стратегии делят одну запись.
 *
 * ЗАПИСЬ ([CacheEntry]): снапшот X2Result БЕЗ rawLog ([X2Snapshot] —
 * приватность §9: «rawLog не хранится») + fitness + timestamp +
 * networkFingerprint ([NetworkFingerprint] — ТОЛЬКО хэш, компоненты сети
 * наружу не пишутся) + x2TestId (имя папки отчёта X2, если прогон шёл
 * через полный X2 — грилинг B7, закладка warm-start) + канонизированная
 * cli-строка (восстановление стратегий «истории» для Шага 5; не является
 * приватной — OwnList хранит такие же строки).
 *
 * ИНВАЛИДАЦИЯ (§4):
 * - смена networkFingerprint → записи с fitness < [CacheConfig
 *   .minTrustedFitness] (0.3) помечаются stale=true ([invalidateStale]);
 *   записи с fitness ≥ 0.3 переживают смену сети — сильные стратегии
 *   остаются кандидатами «истории» для seeding Шага 5;
 * - TTL записи — [CacheConfig.ttlDays] (7 дней, преф
 *   [PREF_CACHE_TTL_DAYS]; чтение префов — на Шаге 6, как в
 *   FitnessCalculator); просроченные записи помечаются stale при
 *   [invalidateStale] и не отдаются [get] даже без него (ленивая
 *   проверка TTL прямо в get);
 * - get() отдаёт запись только при: !stale, fingerprint совпал с
 *   текущим, fitness > порога (§9: «повтор с тем же fingerprint не
 *   переоценивает fitness > 0.3»), не просрочена.
 *
 * API — suspend ([get]/[put]/[invalidateStale]/[all]); файловый I/O — в
 * Dispatchers.IO; параллельные put (concurrency 3 на Шаге 5) сериализуются
 * [Mutex]. КАЖДЫЙ метод никогда не бросает: ошибка кэша → log + null/0/false
 * (§9: «ошибка кэша → fallback на X2-прогон»). Битый JSON-файл = пустой
 * кэш (парсинг целиком в try/catch, по образцу NetworkProfiles.loadAll).
 *
 * ХРАНЕНИЕ: один JSON-файл [FILE_NAME] (Map<String, CacheEntry>); атомарная
 * запись — временный файл + fsync + rename на той же ФС (POSIX rename
 * атомарен). Отличие от образца NetworkProfiles (AtomicFile):
 * android.util.AtomicFile недоступен в JVM-юнит-тестах (stub android.jar
 * бросает RuntimeException, новых тестовых зависимостей не добавляем —
 * master-promt §9), поэтому схема tmp+rename повторяет поведение
 * AtomicFile вручную: сбой записи оставляет нетронутым предыдущий файл,
 * хвостовой .tmp игнорируется чтением.
 */
class StrategyCache(
    private val file: File,
    private val config: CacheConfig = CacheConfig(),
    /** Часы (мс epoch) — инъекция для тестов TTL. */
    private val now: () -> Long = System::currentTimeMillis,
    /** Приёмник логов (Log недоступен в JVM-тестах). */
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {

    /**
     * Чистая конфигурация кэша (по умолчанию — master-promt §4).
     * Чтение префов (ключи [PREF_CACHE_TTL_DAYS], [PREF_CACHE_MIN_FITNESS])
     * подключается на Шаге 6 — как у FitnessCalculator (решение S3).
     */
    data class CacheConfig(
        /** TTL записи, дней (преф, default 7 — «TTL записи 7 дней»). */
        val ttlDays: Long = DEFAULT_TTL_DAYS,
        /**
         * Порог доверия fitness: [get] переиспользует записи со строго
         * БОЛЬШЕ порога (0.3); [invalidateStale] при смене fingerprint
         * помечает stale записи строго МЕНЬШЕ порога (0.3 — ни то, ни
         * другое; согласовано с §9).
         */
        val minTrustedFitness: Float = DEFAULT_MIN_FITNESS,
    ) {
        val ttlMs: Long get() = ttlDays * 86_400_000L
    }

    private val gson = Gson()
    private val mapType = object : TypeToken<MutableMap<String, CacheEntry>>() {}.type
    private val mutex = Mutex()

    // ------------------------------------------------------------- API

    /** Ключ записи: sha256(cli), 64 hex-символа. Чистая JVM-функция. */
    fun keyOf(cli: String): String = NetworkFingerprint.sha256Hex(cli)

    /**
     * Запись кэша: снапшот [result] БЕЗ rawLog + [fitness] + timestamp +
     * [networkFingerprint] + [x2TestId]. Повторная запись того же ключа
     * перезаписывает (свежий timestamp, stale=false — запись «восстанавливается»
     * после инвалидации, если стратегию переоценили). Возвращает true,
     * если запись сохранена; ошибка — false + log, НИКОГДА не бросает.
     */
    suspend fun put(
        cli: String,
        result: X2Result,
        fitness: Float,
        networkFingerprint: String,
        x2TestId: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val key = keyOf(cli)
            val entry = CacheEntry(
                cli = cli,
                result = X2Snapshot.of(result),
                fitness = fitness,
                timestamp = now(),
                networkFingerprint = networkFingerprint,
                x2TestId = x2TestId,
                stale = false,
            )
            mutex.withLock {
                val map = load().toMutableMap()
                map[key] = entry
                save(map)
            }
            true
        } catch (e: Exception) {
            log("cache put failed (${e.javaClass.simpleName})", e)
            false
        }
    }

    /**
     * Запись по ключу sha256([cli]) с ПОЛИТИКОЙ попадания (см. KDoc класса):
     * !stale + совпадение [networkFingerprint] + fitness > порога + TTL.
     * null — попадания нет (нужен прогон X2), НИКОГДА не бросает.
     */
    suspend fun get(cli: String, networkFingerprint: String): CacheEntry? =
        withContext(Dispatchers.IO) {
            try {
                val entry = mutex.withLock { load()[keyOf(cli)] } ?: return@withContext null
                val nowMs = now()
                when {
                    entry.stale -> null
                    entry.networkFingerprint != networkFingerprint -> null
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
     * Инвалидация: записи ЧУЖОГО fingerprint с fitness < порога и записи
     * старше TTL помечаются stale=true (остаются в файле — история
     * x2TestId/стратегий для диагностики; в [get] не попадают).
     * Возвращает число ПОМЕЧЕННЫХ этим вызовом; ошибка — 0 + log,
     * НИКОГДА не бросает. Идемпотентен (уже stale не считаются).
     */
    suspend fun invalidateStale(currentFingerprint: String): Int = withContext(Dispatchers.IO) {
        try {
            val nowMs = now()
            var marked = 0
            mutex.withLock {
                val map = load().toMutableMap()
                for ((key, entry) in map) {
                    if (entry.stale) continue
                    val staleByNetwork = entry.networkFingerprint != currentFingerprint &&
                        entry.fitness < config.minTrustedFitness
                    val staleByTtl = nowMs - entry.timestamp > config.ttlMs
                    if (staleByNetwork || staleByTtl) {
                        map[key] = entry.copy(stale = true)
                        marked++
                    }
                }
                if (marked > 0) save(map)
            }
            if (marked > 0) log("cache invalidated: $marked entries marked stale", null)
            marked
        } catch (e: Exception) {
            log("cache invalidateStale failed (${e.javaClass.simpleName})", e)
            0
        }
    }

    /**
     * Все записи файла (включая stale) — закладка Шага 5 (seeding
     * «историей») и диагностики; расширяет минимальный API §4
     * (get/put/invalidateStale) осознанно. НИКОГДА не бросает.
     */
    suspend fun all(): List<CacheEntry> = withContext(Dispatchers.IO) {
        try {
            mutex.withLock { load().values.toList() }
        } catch (e: Exception) {
            log("cache all() failed (${e.javaClass.simpleName})", e)
            emptyList()
        }
    }

    // -------------------------------------------------------- хранение

    /** Чтение файла: отсутствующий/битый/падающий при чтении → пустой кэш. */
    private fun load(): Map<String, CacheEntry> {
        if (!file.exists()) return emptyMap()
        return try {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                gson.fromJson<MutableMap<String, CacheEntry>>(reader.readText(), mapType)
            } ?: emptyMap()
        } catch (e: Exception) {
            log("cache file unreadable, starting empty (${e.javaClass.simpleName})", e)
            emptyMap()
        }
    }

    /**
     * Атомарная запись: tmp-файл + fsync + rename. Сбой на любом шаге —
     * исключение наружу (ловится вызывающим put/invalidateStale),
     * предыдущий файл не тронут rename'ом.
     */
    private fun save(map: Map<String, CacheEntry>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(gson.toJson(map).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw java.io.IOException("cache rename failed: ${file.name}")
        }
    }

    companion object {
        const val FILE_NAME = "generator_strategy_cache.json"

        /** TTL записи, дней (default 7 — master-promt §4). */
        const val DEFAULT_TTL_DAYS = 7L

        /**
         * Порог доверия fitness (default 0.3): reuse строго больше,
         * stale-пометка при смене сети — строго меньше.
         */
        const val DEFAULT_MIN_FITNESS = 0.3f

        /** Ключ префа TTL (дней) — default-SharedPreferences, Шаг 6. */
        const val PREF_CACHE_TTL_DAYS = "byedpi_gen_cache_ttl_days"

        /** Ключ префа порога доверия fitness — default-SharedPreferences, Шаг 6. */
        const val PREF_CACHE_MIN_FITNESS = "byedpi_gen_cache_min_fitness"

        /** Фабрика для приложения: файл в filesDir, логи в Log-паттерн проекта. */
        fun forContext(context: Context, config: CacheConfig = CacheConfig()): StrategyCache =
            StrategyCache(
                file = File(context.applicationContext.filesDir, FILE_NAME),
                config = config,
                log = { msg, t ->
                    if (t == null) Log.i(TAG, msg) else Log.w(TAG, msg, t)
                },
            )
    }
}

private const val TAG = "StrategyCache"
