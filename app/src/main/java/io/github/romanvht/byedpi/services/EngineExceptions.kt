package io.github.romanvht.byedpi.services

/**
 * Движок занят другим X2-прогоном (K1b, этап 3): отказ [NativeEngineGate]
 * (общий шлюз временных движков) или ответ NativeSession FAILED «engine
 * busy» на второй одновременный клиент ([NativeSession], KDoc). НЕ является
 * подклассом CancellationException: занятость/отказ движка — ошибка прогона
 * (fitness 0.0 / понятное сообщение), а НЕ отмена пользователя (этап 4
 * разделяет отмену, таймауты и отказы).
 */
class EngineBusyException(message: String) : IllegalStateException(message)

/**
 * Таймаут старта нативного движка (K3, этап 4): [NativeEngine] не получил
 * HELLO/STARTED за отведённое время. Раньше был `TimeoutCancellationException`
 * (подкласс CancellationException) — сессия генератора принимала его за
 * отмену пользователя и обрывалась. Теперь — обычное исключение: ошибка
 * прогона (fitness 0.0, поиск продолжается). Внешняя отмена корутины по-
 * прежнему пробрасывается как CancellationException (withTimeoutOrNull её
 * не глотает).
 */
class EngineStartTimeoutException(message: String) : IllegalStateException(message)
