package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.services.NativeSessionOccupancy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты чистой логики занятости нативной сессии (этап 3, K1b — idea.md):
 * сценарии на [NativeSessionOccupancy] (без Handler/Service/Android):
 * - первый клиент занял сессию → второй получает явный отказ (busy),
 *   а не молчаливое перевешивание;
 * - «паразит»-клиент (binding в гонке до HELLO владельца) отвалился →
 *   владелец жив (stop только по выходу ПОСЛЕДНЕГО binding'а);
 * - владелец отвалился → остановка сессии;
 * - повторный HELLO того же владельца (reconnect) — идемпотентный перевход.
 */
class NativeSessionOccupancyTest {

    // -------------------------------- первый занял → второй busy (K1b)

    @Test
    fun `второй HELLO при активном владельце - отказ busy`() {
        val occupancy = NativeSessionOccupancy()
        assertTrue("первый клиент становится владельцем", occupancy.onHello(false))
        assertTrue(occupancy.hasOwner())
        assertFalse("второй клиент — явный отказ (engine busy)", occupancy.onHello(false))
        assertTrue("владелец не потерян после отказа второму", occupancy.hasOwner())
    }

    @Test
    fun `второй START при активной конфигурации - отказ busy`() {
        // Сценарий START обрабатывается NativeSession по configuration != null;
        // со стороны occupancy это тот же отказ второго HELLO-клиента.
        val occupancy = NativeSessionOccupancy()
        occupancy.onHello(false) // владелец занял
        occupancy.onHello(true)  // повтор владельца (reconnect) — не отказ
        assertFalse("третий (чужой) клиент — отказ", occupancy.onHello(false))
    }

    // ---------------- паразит отвалился → владелец жив (K1b, binding-гонка)

    @Test
    fun `паразит отвалился - владелец жив stop только по последнему`() {
        val occupancy = NativeSessionOccupancy()
        occupancy.onBindAccepted() // binding владельца
        occupancy.onBindAccepted() // binding «паразита» (гонка до HELLO владельца)
        assertTrue(occupancy.onHello(false)) // владелец HELLO — ок
        assertFalse(occupancy.onHello(false)) // паразит HELLO — busy

        // Паразит отвязался — НЕ последний binding → сессию НЕ останавливаем.
        assertFalse("unbind паразита не останавливает сессию владельца",
            occupancy.onUnbound())

        // Владелец отвязался — последний binding → stop сессии.
        assertTrue("unbind владельца (последний) — stop", occupancy.onUnbound())
    }

    // ------------------------------------------ владелец отвалился → stop

    @Test
    fun `владелец отвалился - сессия останавливается`() {
        val occupancy = NativeSessionOccupancy()
        occupancy.onBindAccepted()
        occupancy.onHello(false)
        assertTrue("единственный binding отвязался → stop", occupancy.onUnbound())
    }

    @Test
    fun `unbind без binding - идемпотентен и требует stop`() {
        // Страховка от расхождения счётчика (bind отклонён, а unbind пришёл).
        val occupancy = NativeSessionOccupancy()
        assertTrue(occupancy.onUnbound())
    }

    // ------------------------------- reconnect владельца (K1b)

    @Test
    fun `повторный HELLO того же владельца - идемпотентный перевход`() {
        val occupancy = NativeSessionOccupancy()
        occupancy.onBindAccepted()
        assertTrue(occupancy.onHello(false))
        assertTrue("повтор HELLO владельца (reconnect) — не отказ", occupancy.onHello(true))
        assertFalse(occupancy.onHello(false))
    }
}
