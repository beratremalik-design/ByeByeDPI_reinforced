package io.github.romanvht.byedpi.generator.search

/**
 * Состояние для ВОЗОБНОВЛЕНИЯ поиска (K5b, этап 8): прерванная сессия
 * (смерть процесса/остановка сервиса/ошибка) продолжается с сохранённого
 * поколения — не с нуля.
 *
 * @param seedDerived seed случайности продолжения, выведенный вызывающим
 *        кодом из (randomSeed чекпоинта, завершённое поколение) — напр.
 *        `randomSeed + generation`. ТОЧНОЕ совпадение траектории с
 *        непрерывной сессией НЕ гарантируется (состояние Random не
 *        сериализуется), но поведение детерминировано при одинаковом
 *        чекпоинте (зафиксировано в KDoc этапа 8);
 * @param completedGeneration номер ПОСЛЕДНЕГО завершённого поколения
 *        (0 — оценена только посевная популяция); продолжение — с
 *        completedGeneration + 1;
 * @param population популяция завершённого поколения (fitness ≥ 0 —
 *        уже оценены, переоценки/новых X2 для них нет);
 * @param importance важности последней оценки (могут быть пусты);
 * @param importanceLowConfidence флаг доверия оценки;
 * @param frozen параметры, замороженные на момент прерывания (§6);
 * @param x2Runs/cacheHits счётчики сессии на момент прерывания.
 */
data class ResumeState(
    val seedDerived: Long,
    val completedGeneration: Int,
    val population: List<Individual>,
    val importance: Map<String, Double> = emptyMap(),
    val importanceLowConfidence: Boolean = true,
    val frozen: Set<String> = emptySet(),
    val x2Runs: Int = 0,
    val cacheHits: Int = 0,
)

/**
 * Снимок состояния поиска ДЛЯ ЧЕКПОИНТА (K5b, этап 8): чистые данные
 * БЕЗ rawLog/приватных компонент (§9) — caller (ядро сессии) оборачивает
 * в SessionCheckpoint и сохраняет через [SessionCheckpoints].
 */
data class CheckpointSnapshot(
    /** Завершённое поколение (0 — посевное). */
    val generation: Int,
    /** Текущая популяция (fitness ≥ 0; CLI + fitness + fromCache). */
    val population: List<Individual>,
    val importance: Map<String, Double>,
    val importanceLowConfidence: Boolean,
    val frozen: Set<String>,
    val x2Runs: Int,
    val cacheHits: Int,
)

/**
 * Приёмник чекпоинтов поиска (K5b, этап 8): вызывается после каждого
 * завершённого поколения; должен быть быстрым и неблокирующим (запись
 * на диск — обязанность caller'а, асинхронно/в своей корутине).
 */
fun interface CheckpointListener {
    fun onCheckpoint(snapshot: CheckpointSnapshot)
}

/**
 * Снимок прогресса ОЦЕНОК (P4, этап 12) — после каждого кандидата
 * (успех, кэш-попадание или ошибка).
 */
data class ProgressSnapshot(
    /** Текущее поколение (0 — посевное). */
    val generation: Int,
    /** Оценено в текущем поколении. */
    val evaluatedInGeneration: Int,
    /** Всего особей в текущем поколении. */
    val totalInGeneration: Int,
    /** Оценено всего за сессию (кэш-попадания включены). */
    val evaluatedTotal: Int,
    val cacheHits: Int,
    val x2Runs: Int,
    val errorCount: Int,
    /** fitness только что оценённой особи. */
    val bestFitness: Float,
)

/**
 * Слушатель прогресса оценок (P4, этап 12): вызывается в корутине поиска
 * после каждой оценки; должен быть быстрым и неблокирующим.
 */
fun interface ProgressListener {
    fun onEvaluated(snapshot: ProgressSnapshot)
}

/**
 * Внутренний сигнал остановки поиска по порогу ошибок X2 (P4, этап 12):
 * доля ошибок в поколении > 50 % (при ≥ 4 оценках) или 4 ошибки подряд.
 * Ловится [EvolutionarySearch.search] → TerminationReason.ERROR_THRESHOLD.
 */
internal class ErrorThresholdSignal : Exception("X2 error threshold reached")

/**
 * Внутренний сигнал остановки поиска при СМЕНЕ СЕТИ (P2, этап 15):
 * актуальный отпечаток ([EvolutionarySearch.fingerprintProvider]) не
 * совпал с отпечатком сессии — новые оценки под старым отпечатком не
 * пишутся; накопленный топ сохраняется (NETWORK_CHANGED).
 */
internal class NetworkChangedSignal : Exception("network fingerprint changed")
