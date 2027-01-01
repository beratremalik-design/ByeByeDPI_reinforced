package io.github.romanvht.byedpi.utility

import android.content.Intent
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.activities.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A (план 2027-01-01 §1.5): фильтр лончерного интента и решение по клику
 * на иконку — чистые функции [LauncherClick] на Android-рантайме JVM.
 *
 * isLauncherIntent: true только для ACTION_MAIN + LAUNCHER/
 * LEANBACK_LAUNCHER БЕЗ FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY; прочие
 * интенты (уведомление, возврат из TestActivity, QS_TILE_PREFERENCES,
 * null) кликом не считаются.
 *
 * resolveLauncherAction: фоновая задача > состояние движка.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LauncherClickTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `лончер — ACTION_MAIN + CATEGORY_LAUNCHER`() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        assertTrue(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `лончер — LEANBACK_LAUNCHER (Android TV)`() {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        assertTrue(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `Recents (LAUNCHED_FROM_HISTORY) — не клик`() {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertFalse(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `explicit интент без категории (уведомление) — не клик`() {
        val intent = Intent(context, MainActivity::class.java)
        assertFalse(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `возврат из TestActivity (CLEAR_TOP | SINGLE_TOP) — не клик`() {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        assertFalse(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `QS_TILE_PREFERENCES — не клик (не ACTION_MAIN)`() {
        val intent = Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES")
            .addCategory(Intent.CATEGORY_LAUNCHER)
        assertFalse(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `ACTION_MAIN без лончерной категории (TestActivity-стиль) — не клик`() {
        val intent = Intent(Intent.ACTION_MAIN)
            .setClassName(context.packageName, TestActivity::class.java.name)
        assertFalse(LauncherClick.isLauncherIntent(intent))
    }

    @Test
    fun `null интент — не клик`() {
        assertFalse(LauncherClick.isLauncherIntent(null))
    }

    // ---------- resolveLauncherAction ----------

    @Test
    fun `фоновая задача — SHOW_TASK_TOAST даже при работающем движке`() {
        assertEquals(
            LauncherClick.Action.SHOW_TASK_TOAST,
            LauncherClick.resolveLauncherAction(backgroundTaskRunning = true, engineActive = true),
        )
    }

    @Test
    fun `фоновая задача — SHOW_TASK_TOAST при остановленном движке`() {
        assertEquals(
            LauncherClick.Action.SHOW_TASK_TOAST,
            LauncherClick.resolveLauncherAction(backgroundTaskRunning = true, engineActive = false),
        )
    }

    @Test
    fun `движок работает — RESTART`() {
        assertEquals(
            LauncherClick.Action.RESTART,
            LauncherClick.resolveLauncherAction(backgroundTaskRunning = false, engineActive = true),
        )
    }

    @Test
    fun `движок остановлен — START`() {
        assertEquals(
            LauncherClick.Action.START,
            LauncherClick.resolveLauncherAction(backgroundTaskRunning = false, engineActive = false),
        )
    }
}
