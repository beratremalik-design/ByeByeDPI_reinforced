package io.github.romanvht.byedpi.generator.orchestrator

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Процессный шлюз сессий генерации (этап 2, K1a): гарантирует, что
 * одновременно выполняется не более ОДНОЙ сессии генерации на процесс.
 *
 * Политика — FAIL-FAST (решение этапа 2): второй запуск при активной
 * первой сессии получает отказ немедленно, а не ждёт её окончания —
 * сессия занимает движок и скан-бюджет на десятки минут, молчаливое
 * ожидание в очереди выглядело бы зависанием UI. Выбранную политику
 * зафиксировано в KDoc [GeneratorOrchestrator].
 *
 * Потокобезопасен ([AtomicBoolean]); экземпляр [forProcess] — singleton
 * на процесс: шлюз общий для всех экземпляров [GeneratorOrchestrator]
 * (переживает пересоздание Activity/ViewModel).
 */
internal class SessionGuard internal constructor() {

    private val active = AtomicBoolean(false)

    /** true — шлюз захвачен (стартуем); false — сессия уже выполняется. */
    fun tryAcquire(): Boolean = active.compareAndSet(false, true)

    /** Освобождение шлюза после терминала/отмены/ошибки (finally). */
    fun release() {
        active.set(false)
    }

    companion object {
        private val processInstance = SessionGuard()

        /** Общий на процесс экземпляр шлюза (см. KDoc класса). */
        fun forProcess(): SessionGuard = processInstance
    }
}
