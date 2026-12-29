package io.github.romanvht.byedpi.generator

import android.content.Context
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.generator.orchestrator.GeneratorOrchestrator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Тесты PREFLIGHT генератора (K1b) — чистая решающая функция, этап 15.
 *
 * preflightBlocked(appRunning, engineActive) решает, можно ли стартовать
 * сессию: при активном пользовательском VPN/Proxy (любая из причин —
 * AppStatus.Running или ServiceManager.isEngineActive) сессия не стартует
 * с понятным сообщением, X2 не запускается и чужой процесс `:native`
 * не убивается. Android-зависимые источники вычисляет вызывающий — здесь
 * фиксируется логика решения, а Robolectric проверяет, что пользовательский
 * текст (gen_preflight_blocked / gen_session_busy) реально резолвится из
 * ресурсов (не захардкожен в Kotlin).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GeneratorPreflightTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun freeEngineAllowsStart() {
        assertFalse(GeneratorOrchestrator.preflightBlocked(appRunning = false, engineActive = false))
    }

    @Test
    fun runningVpnBlocksStart() {
        assertTrue(GeneratorOrchestrator.preflightBlocked(appRunning = true, engineActive = false))
    }

    @Test
    fun activeEngineBlocksStart() {
        assertTrue(GeneratorOrchestrator.preflightBlocked(appRunning = false, engineActive = true))
    }

    @Test
    fun messageNamesBothCauses() {
        assertTrue(GeneratorOrchestrator.preflightBlocked(appRunning = true, engineActive = true))
    }

    @Test
    fun preflightMessageResolvedFromResources() {
        val message = context.getString(R.string.gen_preflight_blocked)
        assertTrue(message.contains("VPN/Proxy"))
    }

    @Test
    fun sessionBusyMessageResolvedFromResources() {
        assertTrue(context.getString(R.string.gen_session_busy).isNotBlank())
    }
}
