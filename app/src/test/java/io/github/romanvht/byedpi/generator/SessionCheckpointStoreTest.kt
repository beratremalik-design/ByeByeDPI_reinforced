package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.session.CheckpointIndividual
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Тесты хранилища чекпоинтов сессии (K5b, этап 8 — idea.md):
 * - roundtrip сериализации/десериализации; битый JSON/чужая версия схемы
 *   → null (без исключения);
 * - удаление: завершение сессии → чекпоинт удалён; повторный delete
 *   безвреден;
 * - совместимость ([SessionCheckpointStore.isCompatible]): fingerprint/
 *   profileHash/params/schema;
 * - приватность: в JSON нет rawLog/SSID/MAC/IMEI/IP (§9).
 */
class SessionCheckpointStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): SessionCheckpointStore =
        SessionCheckpointStore(File(tmp.root, "generator/session_checkpoint.json"))

    private fun checkpoint(
        fingerprint: String = "fp-A",
        profileHash: String = "",
        generation: Int = 3,
        params: GenerationParams = GenerationParams(),
    ) = SessionCheckpoint(
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_100_000L,
        params = params,
        networkFingerprint = fingerprint,
        profileHash = profileHash,
        randomSeed = 42L,
        generation = generation,
        population = listOf(
            CheckpointIndividual("cli-1", 0.7f, fromCache = false),
            CheckpointIndividual("cli-2", 0.4f, fromCache = true),
        ),
        importance = mapOf("proto" to 0.8, "quiet" to 0.01),
        importanceLowConfidence = false,
        frozen = setOf("quiet"),
        x2Runs = 21,
        cacheHits = 3,
    )

    // ------------------------------------------------------------ roundtrip

    @Test
    fun `roundtrip - save load все поля`() {
        val store = store()
        val cp = checkpoint()
        assertTrue(store.save(cp))
        val loaded = store.load()
        assertNotNull(loaded)
        assertEquals(cp, loaded)
        assertTrue(store.exists())
    }

    @Test
    fun `save перезаписывает - последний чекпоинт побеждает`() {
        val store = store()
        assertTrue(store.save(checkpoint(generation = 3)))
        assertTrue(store.save(checkpoint(generation = 7)))
        assertEquals(7, store.load()!!.generation)
        assertEquals("файл один, без .tmp-мусора", 1, tmp.root.walkTopDown().count { it.isFile })
    }

    @Test
    fun `битый JSON - null без исключения`() {
        val store = store()
        File(tmp.root, "generator").mkdirs()
        File(tmp.root, "generator/session_checkpoint.json").writeText("{{{ не JSON", Charsets.UTF_8)
        assertNull(store.load())
        assertFalse(store.exists())
        // put поверх битого файла самовосстанавливает хранилище.
        assertTrue(store.save(checkpoint()))
        assertNotNull(store.load())
    }

    @Test
    fun `чужая версия схемы - null`() {
        val store = store()
        val cp = checkpoint().copy(schemaVersion = 999)
        assertTrue(store.save(cp))
        assertNull("несовместимая версия игнорируется, без падения", store.load())
    }

    @Test
    fun `отсутствующий файл - null и exists false`() {
        val store = store()
        assertNull(store.load())
        assertFalse(store.exists())
    }

    // ------------------------------------------------------------- удаление

    @Test
    fun `delete удаляет чекпоинт и безвреден при отсутствии`() {
        val store = store()
        assertTrue("delete отсутствующего файла безвреден", store.delete())
        assertTrue(store.save(checkpoint()))
        assertTrue(store.delete())
        assertNull(store.load())
        assertTrue(store.delete())
    }

    // -------------------------------------------------------- совместимость

    @Test
    fun `isCompatible - сеть профиль параметры схема`() {
        val params = GenerationParams()
        val cp = checkpoint(fingerprint = "fp-A", profileHash = "p1", params = params)
        assertTrue(SessionCheckpointStore.isCompatible(cp, "fp-A", "p1", params))
        assertFalse("другая сеть → несовместим (не смешивать оценки)",
            SessionCheckpointStore.isCompatible(cp, "fp-B", "p1", params))
        assertFalse("другой профиль → несовместим",
            SessionCheckpointStore.isCompatible(cp, "fp-A", "p2", params))
        assertFalse("другие параметры → несовместим",
            SessionCheckpointStore.isCompatible(cp, "fp-A", "p1", params.copy(generations = 7)))
        assertFalse("чужая схема → несовместим",
            SessionCheckpointStore.isCompatible(cp.copy(schemaVersion = 99), "fp-A", "p1", params))
    }

    // ------------------------------------------------------------ приватность

    @Test
    fun `приватность - в файле нет rawLog SSID MAC IMEI IP`() {
        val store = store()
        assertTrue(store.save(checkpoint()))
        val text = File(tmp.root, "generator/session_checkpoint.json").readText(Charsets.UTF_8)
        for (secret in listOf("rawLog", "SSID", "BSSID", "MAC", "IMEI", "356938", "192.168.")) {
            assertFalse("в чекпоинте не должно быть «$secret»", text.contains(secret))
        }
        // Структурные поля на месте.
        assertTrue(text.contains("\"network_fingerprint\""))
        assertTrue(text.contains("\"cli\""))
    }
}
