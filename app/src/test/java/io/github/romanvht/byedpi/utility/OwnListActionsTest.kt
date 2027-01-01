package io.github.romanvht.byedpi.utility

import androidx.core.content.edit
import io.github.romanvht.byedpi.shadows.ShadowAtomicFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * D2 (план 2027-01-01 §4.4): применение записи «Своего списка» —
 * [OwnListActions.applyToSettings] пишет byedpi_cmd_args (раскрытая
 * строка, {sni} → «"<sni>"» в кавычках) и владельца сети; при наличии
 * профиля создаёт карточку ProfilePrompts (KIND_MANUAL, command =
 * раскрытая строка), без профиля — не создаёт; KEY_APPLIED не пишется
 * (семантика ручного выбора); выключенная запись применяется так же;
 * подтверждение карточки обновляет профиль через writeFromManualPick
 * (strategy_custom, strategy, сохранение scores_by_text).
 *
 * ShadowAtomicFile: тест «подтверждение карточки…» пишет профиль дважды
 * (putProfile + writeFromManualPick), а настоящий AtomicFile на
 * Windows-JVM молча не заменяет существующий файл (см. KDoc тени) —
 * тень даёт семантику rename(2) Linux, как на устройстве.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowAtomicFile::class])
class OwnListActionsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getPreferences()
    private val netKey get() = NetworkProfiles.currentNetworkKey(context)

    @Before
    fun setUp() {
        prefs.edit { clear() }
        File(context.filesDir, "network_profiles.json").delete()
    }

    private fun putProfile(key: String, profile: NetworkProfiles.Profile) =
        NetworkProfiles.putProfile(context, key, profile)

    @Test
    fun `применение пишет byedpi_cmd_args с раскрытым SNI и владельца сети`() {
        val command = OwnListActions.applyToSettings(
            context, OwnList.Entry("-q -n {sni} -s1"),
        )
        // {sni} подставляется текущим SNI автотеста (ya.ru по умолчанию)
        assertEquals("-q -n \"ya.ru\" -s1", command)
        assertEquals(command, prefs.getString("byedpi_cmd_args", null))
        assertEquals(netKey, prefs.getString(NetworkProfiles.KEY_ARGS_OWNER_NET, null))
        // KEY_APPLIED не пишется — семантика ручного выбора
        assertEquals("", prefs.getString(NetworkProfiles.KEY_APPLIED, ""))
    }

    @Test
    fun `без профиля сети карточка не создаётся`() {
        OwnListActions.applyToSettings(context, OwnList.Entry("-q -s1"))
        assertNull(ProfilePrompts.pendingFor(context, netKey))
    }

    @Test
    fun `при наличии профиля — карточка KIND_MANUAL с раскрытой строкой`() {
        putProfile(
            netKey,
            NetworkProfiles.Profile(strategy = "-q -s0", strategy_custom = true),
        )
        val command = OwnListActions.applyToSettings(
            context, OwnList.Entry("-q -n {sni} -s1"),
        )
        val pending = ProfilePrompts.pendingFor(context, netKey)
        assertNotNull(pending)
        assertEquals(ProfilePrompts.KIND_MANUAL, pending!!.kind)
        assertEquals(netKey, pending.netKey)
        assertEquals(command, pending.command)
        // стратегия не из пака — метка = самой строке (displayFor)
        assertEquals(command, pending.strategyLabel)
    }

    @Test
    fun `выключенная запись применяется так же, как включённая`() {
        val command = OwnListActions.applyToSettings(
            context, OwnList.Entry("-q -s1", enabled = false),
        )
        assertEquals("-q -s1", command)
        assertEquals(command, prefs.getString("byedpi_cmd_args", null))
    }

    @Test
    fun `подтверждение карточки обновляет профиль и сохраняет scores_by_text`() {
        putProfile(
            netKey,
            NetworkProfiles.Profile(
                strategy = "-q -s0", strategy_custom = true,
                scores_by_text = mapOf("-q -s0" to 5),
                scores_by_strategy = mapOf("c1" to 5),
                total_requests = 27,
            ),
        )
        val command = OwnListActions.applyToSettings(
            context, OwnList.Entry("-q -n {sni} -s1"),
        )
        val pending = ProfilePrompts.pendingFor(context, netKey)!!
        ProfilePrompts.confirm(context, pending)

        val updated = NetworkProfiles.loadAll(context)[netKey]
        assertNotNull(updated)
        assertEquals(command, updated!!.strategy)
        assertEquals(true, updated.strategy_custom)
        // карта баллов по точному тексту пережила ручное обновление (copy)
        assertEquals(mapOf("-q -s0" to 5), updated.scores_by_text)
        assertEquals(mapOf("c1" to 5), updated.scores_by_strategy)
        // карточка решена — исчезла
        assertNull(ProfilePrompts.pendingFor(context, netKey))
    }

    @Test
    fun `строка без плейсхолдера применяется как есть`() {
        val command = OwnListActions.applyToSettings(context, OwnList.Entry("-q -s2"))
        assertEquals("-q -s2", command)
        assertTrue(prefs.getString("byedpi_cmd_args", "").equals(command))
    }
}
