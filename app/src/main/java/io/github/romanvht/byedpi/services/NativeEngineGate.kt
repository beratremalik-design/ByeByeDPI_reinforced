package io.github.romanvht.byedpi.services

import kotlinx.coroutines.sync.Mutex

/**
 * Общий на процесс шлюз доступа к ВРЕМЕННОМУ движку диагностики (этап 3,
 * K1b): временный Proxy-движок живёт в ТОМ ЖЕ процессе `:native` и слушает
 * ТОТ ЖЕ порт, что и основной/другой временный, — два движка рядом
 * недопустимы ([NativeSession] рассчитан на одного владельца процесса).
 *
 * Политика — FAIL-FAST ([EngineBusyException]): шлюз занят другим X2 —
 * исключение немедленно, а не молчаливое ожидание (сессия генератора
 * переведёт это в понятную ошибку прогона — этап 12; ручная диагностика —
 * в сообщение экрана). Шлюз держится только на время жизни ОДНОГО
 * временного движка (создание → проверки → остановка в finally) — НЕ на
 * всю сессию генерации.
 *
 * Пользовательский движок (VPN/Proxy) шлюз НЕ занимает: preflight
 * генератора запрещает сессию при активном движке (GeneratorOrchestrator,
 * ServiceManager.isEngineActive), а проверки «через работающий движок»
 * (useRunningEngine = true) идут мимо шлюза.
 */
object NativeEngineGate {

    private val mutex = Mutex()

    /**
     * Выполнить [block] с эксклюзивным доступом к временному движку:
     * создание движка, проверки, остановка в finally — ВНУТРИ [block]
     * (остановка обязательна до освобождения шлюза, иначе следующий
     * клиент упрётся в закрывающийся движок). Разблокировка — в finally
     * при любом исходе (ошибка/отмена/успех).
     *
     * @throws EngineBusyException шлюз занят другим X2-прогоном.
     */
    suspend fun <T> withTemporaryEngine(block: suspend () -> T): T {
        if (!mutex.tryLock()) {
            throw EngineBusyException(
                "Diagnostics engine busy: another X2 run is in progress",
            )
        }
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }
}
