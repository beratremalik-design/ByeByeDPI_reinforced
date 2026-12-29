package io.github.romanvht.byedpi.generator.cache

import com.google.gson.annotations.SerializedName
import io.github.romanvht.byedpi.generator.x2.X2Result

/**
 * Снапшот [X2Result] ДЛЯ КЭША — все поля X2Result, КРОМЕ rawLog
 * (master-promt_v2 «АРХИТЕКТУРА» §4: «X2Result-снапшот (без rawLog)»;
 * приватность §9: rawLog не хранится дольше сессии — в файле кэша его
 * нет вообще, проверяется юнит-тестом noRawLogOrPrivateDataInCacheFile).
 *
 * Semantics полей — см. KDoc [X2Result]: все nullable, отсутствие секции
 * отчёта = null; поля http/dns/tls/udp-долей v1 НЕ эмулируются.
 */
data class X2Snapshot(
    val https: Float?,
    val videoStart: Float?,
    val dnsMedianMs: Long?,
    val latencyMs: Long?,
    val pass1: Int?,
    val pass2: Int?,
    val stability: Float?,
) {
    /** Срез rawLog при помещении в кэш: снимок строится из полного X2Result. */
    companion object {
        fun of(result: X2Result): X2Snapshot = X2Snapshot(
            https = result.https,
            videoStart = result.videoStart,
            dnsMedianMs = result.dnsMedianMs,
            latencyMs = result.latencyMs,
            pass1 = result.pass1,
            pass2 = result.pass2,
            stability = result.stability,
        )
    }

    /**
     * Обратная сборка X2Result (rawLog утрачен принципиально — передаётся
     * пустая строка): для пересчёта fitness / отображения на Шагах 5–7.
     */
    fun toX2Result(): X2Result = X2Result(
        https = https,
        videoStart = videoStart,
        dnsMedianMs = dnsMedianMs,
        latencyMs = latencyMs,
        pass1 = pass1,
        pass2 = pass2,
        stability = stability,
        rawLog = "",
    )
}

/**
 * Запись кэша стратегий ([StrategyCache], Шаг 4): что, когда, где и как
 * было оценено. JSON-представление — Gson (snake_case именует поля Kotlin
 * напрямую; [@SerializedName] фиксирует имена от обфускации/переименований).
 *
 * Поле [cli] — канонизированная строка StrategyParamSpace.toCli: ключ
 * записи = sha256(cli), а сама строка нужна Шагу 5 (восстановление
 * стратегий «истории» из кэша через fromCli) и диагностике файла.
 *
 * Поле [stale] — инвалидация по смене networkFingerprint (fitness <
 * порога) или по TTL ([StrategyCache.invalidateStale]); stale-записи
 * остаются в файле как история и никогда не отдаются [StrategyCache.get].
 */
data class CacheEntry(
    /** Канонизированная CLI-строка стратегии (ключ = sha256(cli|profile)). */
    @SerializedName("cli") val cli: String,
    /** Снапшот X2Result БЕЗ rawLog. */
    @SerializedName("result") val result: X2Snapshot,
    /** Fitness [0..1] на момент прогона (FitnessCalculator, сеть записи). */
    @SerializedName("fitness") val fitness: Float,
    /** Момент прогона, мс epoch (для TTL 7 дней). */
    @SerializedName("timestamp") val timestamp: Long,
    /** sha256-отпечаток сети БЕЗ компонент (NetworkFingerprint, п. 11). */
    @SerializedName("network_fingerprint") val networkFingerprint: String,
    /** Имя папки отчёта X2, если прогон шёл через полный X2 (грилинг B7). */
    @SerializedName("x2_test_id") val x2TestId: String? = null,
    /** Инвалидация: смена сети при fitness ≤ 0.3 (P1) или TTL. */
    @SerializedName("stale") val stale: Boolean = false,
    /**
     * Профиль тестирования (P1, этап 9): sha256 условий оценки
     * (BenchmarkProfile). Записи с другим профилем несовместимы —
     * [StrategyCache.get] их не отдаёт. Дефолт "" — старые записи
     * (schema_version < 2) несовместимы по версии схемы и отбрасываются
     * при загрузке.
     */
    @SerializedName("profile_hash") val profileHash: String = "",
    /**
     * Версия схемы записи кэша (P1, этап 9): несовпадение с
     * [SCHEMA_VERSION] → запись отбрасывается при загрузке (миграция не
     * требуется — оценки переисполняются).
     */
    @SerializedName("schema_version") val schemaVersion: Int = SCHEMA_VERSION,
) {
    companion object {
        /** Текущая версия схемы записи кэша (этап 9 поднял с 1 до 2 —
         *  профиль тестирования в ключе/записи). */
        const val SCHEMA_VERSION = 2
    }
}
