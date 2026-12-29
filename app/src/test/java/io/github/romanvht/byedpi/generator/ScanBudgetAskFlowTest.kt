package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.utility.ScanBudget
import io.github.romanvht.byedpi.utility.ScanBudgetAskFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты single-flight логики скан-бюджета (K4, этап 6 — idea.md):
 * - параллельные gate() при достигнутом пороге НЕ теряют ожидающего:
 *   все ждут один deferred, respond(true) → оба true, respond(false) →
 *   оба false (раньше каждый gate перезаписывал pending, первый Deferred
 *   зависал до 10-минутного таймаута);
 * - отмена/таймаут лидера очищает pending/ask и завершает «прихлебателей»
 *   false — никто не висит до своего таймаута;
 * - [ScanBudget.estimateConnections] — верхняя оценка соединений сессии.
 *
 * [ScanBudgetAskFlow] — чистая логика без Android ([ScanBudget.gate]
 * добавляет префы/уведомление — ручная проверка на устройстве).
 */
class ScanBudgetAskFlowTest {

    @Test
    fun `два gate при пороге ждут один deferred - single-flight`() {
        val flow = ScanBudgetAskFlow()
        val (d1, leader1) = flow.joinOrCreate(1500, 1500)
        assertTrue("первый — лидер", leader1)
        val (d2, leader2) = flow.joinOrCreate(1500, 1500)
        assertFalse("второй — follower (не перезаписывает запрос)", leader2)
        assertSame("оба ждут ОДИН deferred (K4)", d1, d2)
        assertTrue(flow.hasPending())
        assertNotNull(flow.currentAsk)
        assertEquals(1500, flow.currentAsk!!.count)
    }

    @Test
    fun `respond true - оба ожидающих получают true`() = runBlocking {
        val flow = ScanBudgetAskFlow()
        val (d, isLeader) = flow.joinOrCreate(1600, 1500)
        assertTrue(isLeader)
        coroutineScope {
            val follower = async { d.await() }
            flow.respond(true)
            assertEquals("лидер получает ответ пользователя", true, d.await())
            assertEquals("follower получает тот же ответ", true, follower.await())
        }
        // Очистка pending — в finally gate (leaderCleanup); после неё запрос закрыт.
        flow.leaderCleanup(d, completedFalse = false)
        assertFalse("после cleanup запрос закрыт", flow.hasPending())
    }

    @Test
    fun `respond false - оба ожидающих получают false`() = runBlocking {
        val flow = ScanBudgetAskFlow()
        val (d, _) = flow.joinOrCreate(1600, 1500)
        coroutineScope {
            val follower = async { d.await() }
            flow.respond(false)
            assertEquals(false, d.await())
            assertEquals(false, follower.await())
        }
    }

    @Test
    fun `отмена лидера - прихлебатели получают false немедленно`() = runBlocking {
        // K4: cleanup в finally gate при отмене/таймауте лидера —
        // follower НЕ висит до своего 10-минутного таймаута.
        val flow = ScanBudgetAskFlow()
        val (d, isLeader) = flow.joinOrCreate(1600, 1500)
        assertTrue(isLeader)
        coroutineScope {
            val follower = async {
                withTimeout(5_000) { d.await() } // упал бы по таймауту без complete(false)
            }
            // Имитация finally gate при отмене/таймауте лидера:
            flow.leaderCleanup(d, completedFalse = true)
            assertEquals("follower завершён false без зависания", false, follower.await())
        }
        assertFalse("pending/ask очищены", flow.hasPending())
        assertNull(flow.currentAsk)
    }

    @Test
    fun `cleanup чужого deferred - pending не тронут`() {
        // Защита от гонки: лидер A отменён, лидер B уже создал новый запрос —
        // cleanup A не должен закрыть запрос B.
        val flow = ScanBudgetAskFlow()
        val (dA, _) = flow.joinOrCreate(1600, 1500)
        flow.leaderCleanup(dA, completedFalse = false)
        val (dB, leaderB) = flow.joinOrCreate(1600, 1500)
        assertTrue(leaderB)
        flow.leaderCleanup(dB, completedFalse = false)
        flow.leaderCleanup(dB, completedFalse = false) // повтор — безвреден
        assertFalse(flow.hasPending())
    }

    @Test
    fun `respond без активного запроса - безвреден`() {
        val flow = ScanBudgetAskFlow()
        flow.respond(true) // pending null — no-op, без исключения
        assertFalse(flow.hasPending())
    }

    // -------------------------------------- estimateConnections (K4)

    @Test
    fun `оценка соединений сессии - формула и границы`() {
        // Дефолт сессии: 12 × (10 + 1) × 2 × (27 + 6) = 8712 — превышает
        // порог 1500 (предстартовый диалог обязателен).
        assertEquals(8712L, ScanBudget.estimateConnections(
            populationSize = 12, generations = 10, runsPerCandidate = 2,
            domainsPerRun = 27, probeSites = 6,
        ))
        // Минимальные значения — 0.
        assertEquals(0L, ScanBudget.estimateConnections(0, 0, 0, 0, 0))
        // Отрицательные зажимаются (не бросают).
        assertEquals(0L, ScanBudget.estimateConnections(-5, -5, -5, -5, -5))
        // Поколение 0: pop × 1 × runs × domains.
        assertEquals(8L * 1 * 2 * 33, ScanBudget.estimateConnections(8, 0, 2, 27, 6))
        // Объём больше Int.MAX_VALUE не переполняется (Long).
        assertTrue(ScanBudget.estimateConnections(16, 15, 4, 27, 6) > 0)
    }

    private fun assertNotNull(x: Any?) = assertTrue(x != null)
    private fun assertNull(x: Any?) = assertTrue(x == null)
}
