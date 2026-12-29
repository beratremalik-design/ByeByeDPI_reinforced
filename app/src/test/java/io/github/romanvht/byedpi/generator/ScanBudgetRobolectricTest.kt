package io.github.romanvht.byedpi.generator

import android.app.NotificationManager
import android.os.Build
import io.github.romanvht.byedpi.utility.ScanBudget
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Интеграционные тесты ScanBudget на Robolectric (P7, этап 15): врата
 * [ScanBudget.gate] end-to-end на Android-рантайме JVM — prefs, поток
 * [ScanBudget.ask] и уведомления. Single-flight-логика ожидания покрыта
 * чистыми JVM-тестами ([ScanBudgetAskFlowTest], этап 6); здесь — склейка
 * с Android-окружением: порог/окно/подтверждение через SharedPreferences,
 * появление/очистка уведомления через NotificationManager, отмена
 * лидера не оставляет «залипший» ask.
 *
 * ВАЖНО (найдено прогоном): sandbox Robolectric ОБЩИЙ НА КЛАСС — статика
 * приложения (singleton [ScanBudget], askId, prefs-файл) живёт между
 * методами; поэтому [Before] сбрасывает префы окна, а [After] дожидается
 * очистки ask/уведомления — методы не зависят от порядка и чужих отмен.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScanBudgetRobolectricTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        // API 33: notify() без runtime-разрешения POST_NOTIFICATIONS бросает
        // SecurityException (в showAskNotification глотается) — грантим явно.
        if (Build.VERSION.SDK_INT >= 33) {
            Shadows.shadowOf(context).grantPermissions("android.permission.POST_NOTIFICATIONS")
        }
        // Общий sandbox: сброс окна/счётчика/подтверждения прошлых методов.
        context.getPreferences().edit().clear().commit()
    }

    @After
    fun tearDown() {
        runBlocking {
            // Хвостовые лидеры прошлых методов: дождаться очистки ask (в gate()
            // это finally лидера) — не тащить состояние в следующий метод.
            try {
                withTimeout(5_000) { ScanBudget.ask.first { it == null } }
            } catch (_: Exception) {
                // застрявший лидер погашен scope.cancel() в finally теста:
                // pending в ScanBudgetAskFlow чистится leaderCleanup'ом.
            }
        }
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(ScanBudget.NOTIFICATION_ID)
    }

    /** Довести счётчик окна до порога (1500). */
    private fun reachThreshold() = ScanBudget.add(context, ScanBudget.THRESHOLD)

    /** Дождаться публикации уведомления-запроса: askFlow лидер выставляет
     *  ДО showAskNotification (другой поток) — сразу после collect ask
     *  уведомления может ещё не быть (гонка теста, не прод-кода). */
    private suspend fun waitForAskNotification() {
        kotlinx.coroutines.withTimeout(5_000) {
            while (!budgetNotificationPosted()) kotlinx.coroutines.delay(50)
        }
    }

    /** Опубликовано ли сейчас уведомление скан-бюджета. id у Notification
     *  через public API недоступен — берём activeNotifications из тени
     *  NotificationManager (StatusBarNotification.getId()). */
    private fun budgetNotificationPosted(): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java)!!
        return Shadows.shadowOf(nm).activeNotifications
            .any { it.id == ScanBudget.NOTIFICATION_ID }
    }

    // ----------------------------------------------- врата ниже порога

    @Test
    fun gatePassesInstantlyBelowThreshold() = runBlocking {
        ScanBudget.add(context, 100)
        assertTrue(ScanBudget.gate(context))
        assertNull(ScanBudget.ask.value)
        assertFalse(budgetNotificationPosted())
    }

    // ----------------------------- порог достигнут: ask → ответ → окно

    @Test
    fun gateAsksAboveThreshold_respondTrueConfirmsWindow() = runBlocking {
        reachThreshold()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            var result: Boolean? = null
            val job = scope.launch { result = ScanBudget.gate(context) }
            withTimeout(5_000) { ScanBudget.ask.first { it != null } }
            // лидер показал уведомление-запрос (дождаться публикации)
            waitForAskNotification()
            assertTrue(budgetNotificationPosted())
            ScanBudget.respond(true)
            job.join()
            assertEquals(true, result)
            // ask/уведомление очищены лидером
            assertNull(ScanBudget.ask.value)
            assertFalse(budgetNotificationPosted())
            // окно подтверждено: повторные врата проходят мгновенно,
            // новый вопрос НЕ задаётся
            assertTrue(ScanBudget.gate(context))
            assertNull(ScanBudget.ask.value)
            assertFalse(budgetNotificationPosted())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun gateRespondFalseStopsRun_andClearsAsk() = runBlocking {
        reachThreshold()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            var result: Boolean? = null
            val job = scope.launch { result = ScanBudget.gate(context) }
            withTimeout(5_000) { ScanBudget.ask.first { it != null } }
            ScanBudget.respond(false)
            job.join()
            assertEquals(false, result)
            assertNull(ScanBudget.ask.value)
            assertFalse(budgetNotificationPosted())
        } finally {
            scope.cancel()
        }
    }

    // ---------------------------------------- отмена лидера (K4/этап 6)

    @Test
    fun gateLeaderCancellationClearsAsk_nextGateIsFreshLeader() = runBlocking {
        reachThreshold()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val leader = scope.launch { ScanBudget.gate(context) }
            withTimeout(5_000) { ScanBudget.ask.first { it != null } }
            leader.cancel()
            leader.join()
            // очистка в finally лидера: ask и уведомление убраны
            assertNull(ScanBudget.ask.value)
            assertFalse(budgetNotificationPosted())
            // следующий gate() создаёт НОВЫЙ запрос (не наследует мёртвый)
            var second: Boolean? = null
            val job = scope.launch { second = ScanBudget.gate(context) }
            withTimeout(5_000) { ScanBudget.ask.first { it != null } }
            ScanBudget.respond(false)
            job.join()
            assertEquals(false, second)
        } finally {
            scope.cancel()
        }
    }

    // ---------------------- политика генератора: оценка и подтверждение

    @Test
    fun wouldAskInCurrentWindow_andConfirmCurrentWindow() = runBlocking {
        // дефолты сессии генератора (12 × 11 × 2 × 33) заведомо > 1500
        val planned = ScanBudget.estimateConnections(
            populationSize = 12, generations = 10,
            runsPerCandidate = 2, domainsPerRun = 27, probeSites = 6,
        )
        assertTrue(planned > ScanBudget.THRESHOLD)
        ScanBudget.add(context, ScanBudget.THRESHOLD)
        assertTrue(ScanBudget.wouldAskInCurrentWindow(context, planned))
        // предстартовое подтверждение (кнопка «Продолжить») — врата
        // пропускают весь объём без вопросов
        ScanBudget.confirmCurrentWindow(context)
        assertFalse(ScanBudget.wouldAskInCurrentWindow(context, planned))
        assertTrue(ScanBudget.gate(context))
        assertNull(ScanBudget.ask.value)
    }

    // ВРЕМЕННО УДАЛЁН: диагностика подтвердила, что шаги уведомления в
    // Robolectric работают; гонка была в тесте (см. waitForAskNotification).
}
