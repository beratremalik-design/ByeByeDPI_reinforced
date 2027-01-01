package io.github.romanvht.byedpi.utility

import androidx.core.content.edit
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.ProfileExport
import io.github.romanvht.byedpi.data.StrategyResult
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

/**
 * D1 (план 2027-01-01 §4.4): баллы «Своего списка» по точному тексту
 * записи — запись прогонов ([NetworkProfiles.writeFromUserRun] /
 * [writeFromAutotune]), перенос в экспорте/импорте, чтение
 * [NetworkProfiles.ownListScores] (включая legacy-профили с «cN»).
 *
 * Robolectric: сеть не определяется (нет Wi-Fi/DhcpInfo) — профили пишутся
 * и читаются под ключом DEFAULT_SSID, как в реальном устройстве без Wi-Fi.
 *
 * ShadowAtomicFile: файл профилей пишется через AtomicFile, а его rename
 * на Windows-JVM молча не заменяет существующий файл (см. KDoc тени) —
 * тесты с несколькими записями подряд подключают тень с семантикой
 * rename(2) Linux, как на устройстве.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowAtomicFile::class])
class NetworkProfilesScoresTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getPreferences()

    @Before
    fun setUp() {
        prefs.edit { clear() }
        // файл профилей — чистый на каждый тест
        java.io.File(context.filesDir, "network_profiles.json").delete()
    }

    private fun profileOf(key: String): NetworkProfiles.Profile? =
        NetworkProfiles.loadAll(context)[key]

    // ---------- writeFromUserRun ----------

    @Test
    fun `writeFromUserRun — scores_by_text по точному тексту записи, включая {sni}, cN остаётся`() {
        OwnList.add(prefs, "-q -n {sni} -s1")
        OwnList.add(prefs, "-q -s2")
        OwnList.add(prefs, "-q -s3")
        OwnList.setEnabled(prefs, 2, false) // выключенная — в прогоне не участвует

        // прогон идёт по ВКЛЮЧЁННЫМ записям с подставленным SNI (ya.ru)
        val results = listOf(
            StrategyResult(command = OwnList.expandSni("-q -n {sni} -s1", "ya.ru")),
            StrategyResult(command = "-q -s2"),
        )
        NetworkProfiles.writeFromUserRun(
            context, results, scores = listOf(20, 25), bestRow = 1,
            youtubeiPasses = 1, youtubeiAttempts = 2, totalRequests = 27,
        )

        val profile = profileOf(NetworkProfiles.DEFAULT_SSID)
        assertNotNull(profile)
        // ключи — ТОЧНЫЕ тексты записей (включая {sni}); выключенная не входит
        assertEquals(
            mapOf("-q -n {sni} -s1" to 20, "-q -s2" to 25),
            profile!!.scores_by_text,
        )
        // cN — по-прежнему (обратная совместимость)
        assertEquals(mapOf("c1" to 20, "c2" to 25), profile.scores_by_strategy)
        assertEquals(27, profile.total_requests)
        assertEquals("-q -s2", profile.strategy)
        assertEquals(true, profile.strategy_custom)
    }

    @Test
    fun `writeFromUserRun — fallback по позиции при изменённом списке`() {
        // записи «уехали» (список изменился после прогона): раскрытия не
        // совпадают, но размеры прогон/включённые совпадают — позиционное
        OwnList.add(prefs, "-q -s1")
        OwnList.add(prefs, "-q -s2")
        val results = listOf(
            StrategyResult(command = "-q -n \"other.ru\" -s9"),
            StrategyResult(command = "-q -sX"),
        )
        NetworkProfiles.writeFromUserRun(
            context, results, scores = listOf(10, 11), bestRow = 0,
            youtubeiPasses = 0, youtubeiAttempts = 2, totalRequests = 27,
        )
        val profile = profileOf(NetworkProfiles.DEFAULT_SSID)!!
        assertEquals(mapOf("-q -s1" to 10, "-q -s2" to 11), profile.scores_by_text)
    }

    // ---------- writeFromAutotune ----------

    @Test
    fun `writeFromAutotune — только совпавшие со строки пака записи своего списка`() {
        val rawPack = DefaultStrategyPack.PACK[2]
        OwnList.add(prefs, rawPack) // запись = стратегия пака (с {sni} как есть)
        OwnList.add(prefs, "-q -s9") // не из пака
        OwnList.setEnabled(prefs, 1, false)

        val scores = IntArray(DefaultStrategyPack.PACK.size) { -1 }.also { it[2] = 25 }
        NetworkProfiles.writeFromAutotune(
            context, bestIndex = 2, poolIndices = listOf(2), scores = scores.toList(),
            youtubeiPasses = 1, youtubeiAttempts = 2, totalRequests = 27,
        )

        val profile = profileOf(NetworkProfiles.DEFAULT_SSID)
        assertNotNull(profile)
        assertEquals(mapOf(rawPack to 25), profile!!.scores_by_text)
        // выключенная/несовпавшая запись в карту не попадает
        assertNull(profile.scores_by_text["-q -s9"])
    }

    @Test
    fun `writeFromAutotune — не смешивает старые оценки своего списка`() {
        // в профиле уже была оценка своей записи, не совпадающей с паком
        NetworkProfiles.putProfile(
            context, NetworkProfiles.DEFAULT_SSID,
            NetworkProfiles.Profile(
                strategy = "-q -s0", strategy_custom = true,
                scores_by_text = mapOf("-q -s0" to 11), total_requests = 27,
            ),
        )
        val scores = IntArray(DefaultStrategyPack.PACK.size) { -1 }.also { it[0] = 26 }
        NetworkProfiles.writeFromAutotune(
            context, bestIndex = 0, poolIndices = emptyList(), scores = scores.toList(),
            youtubeiPasses = 2, youtubeiAttempts = 2, totalRequests = 27,
        )
        val profile = profileOf(NetworkProfiles.DEFAULT_SSID)!!
        // старая оценка своего списка не смешивается с новым прогоном пака
        assertNull(profile.scores_by_text["-q -s0"])
    }

    // ---------- overwriteFromCurrent ----------

    @Test
    fun `overwriteFromCurrent сохраняет scores_by_text`() {
        NetworkProfiles.putProfile(
            context, NetworkProfiles.DEFAULT_SSID,
            NetworkProfiles.Profile(
                strategy = "-q -s0", strategy_custom = true,
                scores_by_text = mapOf("-q -s0" to 12), total_requests = 27,
            ),
        )
        prefs.edit { putString("byedpi_cmd_args", "-q -s7") }
        NetworkProfiles.overwriteFromCurrent(context, NetworkProfiles.DEFAULT_SSID)
        assertEquals(mapOf("-q -s0" to 12), profileOf(NetworkProfiles.DEFAULT_SSID)!!.scores_by_text)
    }

    // ---------- экспорт/импорт профиля ----------

    @Test
    fun `payloadFor и profileFromPayload переносят scores_by_text, старый файл — пустая карта`() {
        val profile = NetworkProfiles.Profile(
            strategy = "-q -s1", strategy_custom = true,
            scores_by_text = mapOf("-q -s1" to 12), total_requests = 27,
        )
        val payload = NetworkProfiles.payloadFor(context, "Home", profile)
        assertEquals(mapOf("-q -s1" to 12), payload.scores_by_text)

        val back = NetworkProfiles.profileFromPayload(payload)
        assertNotNull(back)
        assertEquals(mapOf("-q -s1" to 12), back!!.scores_by_text)

        // старый payload без поля → пустая карта (файлы прежних версий)
        val legacy = NetworkProfiles.profileFromPayload(ProfileExport(strategy = "-q -s1"))
        assertNotNull(legacy)
        assertEquals(emptyMap<String, Int>(), legacy!!.scores_by_text)
    }

    // ---------- ownListScores ----------

    @Test
    fun `ownListScores — все сети записи, порядок default первым, затем по ключу, знаменатель total_requests`() {
        NetworkProfiles.putProfile(
            context, "Home",
            NetworkProfiles.Profile(
                strategy = "-q -s1", strategy_custom = true,
                scores_by_text = mapOf("-q -s1" to 20), total_requests = 27,
            ),
        )
        NetworkProfiles.putProfile(
            context, "Zeta",
            NetworkProfiles.Profile(
                strategy = "-q -s1", strategy_custom = true,
                scores_by_text = mapOf("-q -s1" to 24), total_requests = 30,
            ),
        )
        NetworkProfiles.putProfile(
            context, NetworkProfiles.DEFAULT_SSID,
            NetworkProfiles.Profile(
                strategy = "-q -s1", strategy_custom = true,
                scores_by_text = mapOf("-q -s1" to 22), total_requests = 0, // знаменатель из чек-листа
            ),
        )

        val rows = NetworkProfiles.ownListScores(context)["-q -s1"]
        assertNotNull(rows)
        assertEquals(3, rows!!.size)
        // порядок фиксирован: DEFAULT_SSID первым, далее ключи по алфавиту
        assertEquals(NetworkProfiles.DEFAULT_SSID, rows[0].netKey)
        assertEquals("Home", rows[1].netKey)
        assertEquals("Zeta", rows[2].netKey)
        assertEquals(22, rows[0].score)
        assertEquals(20, rows[1].score)
        assertEquals(24, rows[2].score)
        // знаменатель: total_requests профиля; при 0 — размер чек-листа
        assertEquals(DomainListUtils.getActiveDomains(context).size, rows[0].total)
        assertEquals(27, rows[1].total)
        assertEquals(30, rows[2].total)
        // имя сети профиля
        assertEquals(NetworkProfiles.displayName(context, "Home"), rows[1].netName)
    }

    @Test
    fun `ownListScores — legacy профиль с cN сопоставляется по включённым записям, не перезаписывается`() {
        OwnList.add(prefs, "-q -s1")
        OwnList.add(prefs, "-q -s2")
        OwnList.setEnabled(prefs, 1, false) // выключенная — в enabled не входит
        OwnList.add(prefs, "-q -s3")

        NetworkProfiles.putProfile(
            context, "Home",
            NetworkProfiles.Profile(
                strategy = "-q -s1",
                scores_by_strategy = mapOf("c1" to 10, "c2" to 20, "№3" to 30),
                total_requests = 27,
            ),
        )

        val scores = NetworkProfiles.ownListScores(context)
        // c1 → первая ВКЛЮЧЁННАЯ запись, c2 → вторая ВКЛЮЧЁННАЯ (выключенная
        // -q -s2 не участвует); код пака «№3» игнорируется
        assertEquals(10, scores["-q -s1"]!![0].score)
        assertEquals(20, scores["-q -s3"]!![0].score)
        assertNull(scores["-q -s2"])

        // старый профиль при чтении НЕ перезаписывается (миграция на лету)
        val stored = profileOf("Home")!!
        assertEquals(emptyMap<String, Int>(), stored.scores_by_text)
        assertEquals(mapOf("c1" to 10, "c2" to 20, "№3" to 30), stored.scores_by_strategy)
    }

    @Test
    fun `ownListScores — пусто без профилей`() {
        assertTrue(NetworkProfiles.ownListScores(context).isEmpty())
    }

    @Test
    fun `ownListScores — scores_by_text приоритетнее legacy cN`() {
        NetworkProfiles.putProfile(
            context, "Home",
            NetworkProfiles.Profile(
                strategy = "-q -s1",
                scores_by_strategy = mapOf("c1" to 10),
                scores_by_text = mapOf("-q -sX" to 15),
                total_requests = 27,
            ),
        )
        val scores = NetworkProfiles.ownListScores(context)
        assertNull(scores["-q -s1"]) // legacy cN не используется
        assertEquals(15, scores["-q -sX"]!![0].score)
    }
}
