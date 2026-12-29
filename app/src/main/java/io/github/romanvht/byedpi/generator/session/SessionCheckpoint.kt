package io.github.romanvht.byedpi.generator.session

import com.google.gson.annotations.SerializedName
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams

/**
 * Чекпоинт сессии генерации (K5b, этап 8): версионированный JSON в
 * filesDir (запись — атомарная замена, абстракция этапа 1). Прерванная
 * сессия (смерть процесса, перезагрузка, остановка сервиса) продолжается
 * с сохранённого поколения, а не с нуля.
 *
 * ПРИВАТНОСТЬ (§9, критерий 8): в чекпоинте НЕТ rawLog, IMEI, MAC,
 * SSID/BSSID, гео, IP, имён сетей — только CLI стратегий (те же строки,
 * что в OwnList), fitness, счётчики и sha256-отпечаток сети. Проверяется
 * юнит-тестом (нет «rawLog»/«SSID»/«MAC» в файле).
 *
 * Совместимость: чекпоинт возобновляется только при совпадении
 * [networkFingerprint], [profileHash] (этап 9; до него — пустая строка)
 * и [schemaVersion]; иначе он игнорируется (не смешивать оценки разных
 * условий) — [SessionCheckpointStore.isCompatible].
 */
data class SessionCheckpoint(
    /** Версия схемы (несовпадение → чекпоинт игнорируется, без падения). */
    @SerializedName("schema_version") val schemaVersion: Int = SCHEMA_VERSION,
    @SerializedName("created_at") val createdAt: Long,
    @SerializedName("updated_at") val updatedAt: Long,
    /** Параметры сессии (границы §5). */
    @SerializedName("params") val params: GenerationParams,
    /** sha256-отпечаток сети сессии (только хэш — компоненты не пишутся). */
    @SerializedName("network_fingerprint") val networkFingerprint: String,
    /** Хэш профиля тестирования (этап 9; до него — пустая строка). */
    @SerializedName("profile_hash") val profileHash: String = "",
    /** Seed случайности сессии (продолжение: Random(seed + generation)). */
    @SerializedName("random_seed") val randomSeed: Long,
    /** Последнее ЗАВЕРШЁННОЕ поколение (0 — оценена посевная популяция). */
    @SerializedName("generation") val generation: Int,
    /** Популяция завершённого поколения (CLI + fitness + fromCache). */
    @SerializedName("population") val population: List<CheckpointIndividual>,
    /** Важности последней оценки (могут быть пусты). */
    @SerializedName("importance") val importance: Map<String, Double>,
    @SerializedName("importance_low_confidence") val importanceLowConfidence: Boolean,
    /** Параметры, замороженные на момент прерывания (§6). */
    @SerializedName("frozen") val frozen: Set<String>,
    /** Счётчики сессии: X2-прогоны / попадания кэша. */
    @SerializedName("x2_runs") val x2Runs: Int,
    @SerializedName("cache_hits") val cacheHits: Int,
) {
    companion object {
        /** Версия схемы чекпоинта. */
        const val SCHEMA_VERSION = 1
    }
}

/**
 * Особь популяции чекпоинта: канонический CLI + fitness + признак кэша.
 * Без [io.github.romanvht.byedpi.generator.space.Strategy] — она
 * восстанавливается через fromCli при возобновлении (битая строка → особь
 * пропускается с логом, сессия не падает).
 */
data class CheckpointIndividual(
    @SerializedName("cli") val cli: String,
    @SerializedName("fitness") val fitness: Float,
    @SerializedName("from_cache") val fromCache: Boolean = false,
)

/**
 * Хранилище/сборщик чекпоинтов сессии (K5b, этап 8): внедряется в ядро
 * сессии ([io.github.romanvht.byedpi.generator.orchestrator
 * .runGenerationSession]) — ядро остаётся чистым JVM (файловый I/O — в
 * реализации [SessionCheckpointStore]).
 *
 * Семантика сохранения/удаления (зафиксировано в KDoc этапа 8):
 * - после каждого завершённого поколения — [save] (через чекпоинт-листенер
 *   поиска);
 * - при штатном завершении (TARGET_REACHED / GENERATIONS_DONE) — [delete]
 *   (сессия закончена — продолжать нечего);
 * - при Cancelled / Error с partialResult (скан-бюджет и т.п.) — чекпоинт
 *   СОХРАНЯЕТСЯ (последнее завершённое поколение) для продолжения.
 */
interface SessionCheckpoints {
    /** Сохранить (перезаписать) чекпоинт сессии. false — ошибка записи. */
    fun save(checkpoint: SessionCheckpoint): Boolean

    /** Удалить чекпоинт (штатное завершение / «начать заново»). */
    fun delete(): Boolean
}
