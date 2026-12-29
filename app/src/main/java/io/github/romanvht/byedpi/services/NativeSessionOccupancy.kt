package io.github.romanvht.byedpi.services

/**
 * Чистая логика занятости нативной сессии (K1b, этап 3) — без Handler/
 * Service/Android-зависимостей: покрывается JVM-тестами
 * (NativeSessionOccupancyTest). Используется [NativeSession].
 *
 * Сценарии (idea.md K1b):
 * - первый клиент занял сессию → второй получает ЯВНЫЙ отказ «engine
 *   busy» (HELLO/START), а не молчаливое перевешивание `client`;
 * - «паразит»-клиент, получивший binding в гонке до HELLO владельца,
 *   отвалился → владелец жив (счётчик binding'ов — stop сессии только
 *   при выходе ПОСЛЕДНЕГО клиента, а не любого);
 * - владелец отвалился → остановка сессии (stopOnClientDeath).
 */
internal class NativeSessionOccupancy {

    /** Число установленных binding'ов (принятых onBind; отклонённые — не считаются). */
    private var boundClients = 0

    /** HELLO-владелец (клиент, получивший HELLO_ACK) уже есть. */
    private var ownerAttached = false

    /** Binding принят — счётчик (вызывается только при возврате true из onBound). */
    fun onBindAccepted() {
        boundClients++
    }

    /**
     * Клиент отвязался. @return true — отвязался ПОСЛЕДНИЙ binding →
     * сессию нужно остановить (stopOnClientDeath).
     */
    fun onUnbound(): Boolean {
        if (boundClients > 0) boundClients--
        return boundClients == 0
    }

    /**
     * HELLO от клиента. @return true — клиент становится владельцем сессии;
     * false — сессия уже занята другим клиентом (явный отказ FAILED busy,
     * K1b). Повторный HELLO того же владельца (reconnect) — идемпотентный
     * перевход: владелец не теряет сессию.
     */
    fun onHello(sameClientAlreadyAttached: Boolean): Boolean {
        if (sameClientAlreadyAttached) return true
        if (ownerAttached) return false
        ownerAttached = true
        return true
    }

    /** Есть ли владелец-клиент (HELLO_ACK отдан кому-то). */
    fun hasOwner(): Boolean = ownerAttached
}
