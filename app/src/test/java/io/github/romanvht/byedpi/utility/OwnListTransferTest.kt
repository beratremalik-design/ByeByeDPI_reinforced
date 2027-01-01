package io.github.romanvht.byedpi.utility

import android.net.Uri
import androidx.core.content.edit
import io.github.romanvht.byedpi.data.OwnListEntryExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

/**
 * C (план 2027-01-01 §3.6): экспорт/импорт «Своего списка» — контейнер
 * [io.github.romanvht.byedpi.data.AppSettings], экспорт всех записей с
 * enabled, слияние [OwnList.merge] (существующие не меняются, отсутствующие
 * добавляются, enabled=null → true, невалидные/дубликаты пропускаются),
 * чтение файлов чужих форматов не падает.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OwnListTransferTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getPreferences().edit { clear() }
    }

    private fun tempFile(json: String): File =
        File.createTempFile("own_list", ".json").apply {
            writeText(json)
            deleteOnExit()
        }

    // ---------- экспорт ----------

    @Test
    fun `экспорт — все записи в порядке, enabled=false сохраняется, прочие секции null`() {
        OwnList.add(context.getPreferences(), "-q -s1")
        OwnList.add(context.getPreferences(), "-q -s2")
        OwnList.setEnabled(context.getPreferences(), 1, false)

        val json = OwnListTransfer.exportJson(context)
        assertNotNull(json)

        val payload = SettingsUtils.readSettings(context, tempFile(json!!))
        assertNotNull(payload)
        assertEquals("ByeByeDPI-REINFORCED", payload!!.app)
        assertNull(payload.profiles)
        assertNull(payload.settings)
        assertNull(payload.history)

        val entries = payload.own_list
        assertNotNull(entries)
        assertEquals(listOf("-q -s1", "-q -s2"), entries!!.map { it.text })
        assertEquals(listOf(true, false), entries.map { it.enabled })
    }

    @Test
    fun `экспорт пустого списка — null`() {
        assertNull(OwnListTransfer.exportJson(context))
    }

    @Test
    fun `экспортированный json не содержит null-секций (старое приложение читает файл)`() {
        OwnList.add(context.getPreferences(), "-q -s1")
        val json = OwnListTransfer.exportJson(context)!!
        // Gson не сериализует null-поля: в файле только app, version, own_list
        assertEquals(false, "\"profiles\"" in json)
        assertEquals(false, "\"settings\"" in json)
        assertEquals(true, "\"own_list\"" in json)
    }

    @Test
    fun `имя файла — единый префикс bbd_own_list с json-расширением`() {
        val name = OwnListTransfer.exportFileName(context)
        assertEquals(true, name.startsWith("bbd_own_list_"))
        assertEquals(true, name.endsWith(".json"))
    }

    // ---------- чтение ----------

    @Test
    fun `readOwnList через uri — возвращает секцию own_list`() {
        val json = """
            {"app":"ByeByeDPI-REINFORCED","version":"2.1.0",
             "own_list":[{"text":"-q -s1","enabled":true},{"text":"-q -s2","enabled":false}]}
        """.trimIndent()
        val uri = Uri.parse("content://test/own_list")
        Shadows.shadowOf(context.contentResolver)
            .registerInputStream(uri, ByteArrayInputStream(json.toByteArray()))
        val entries = OwnListTransfer.readOwnList(context, uri)
        assertNotNull(entries)
        assertEquals(listOf("-q -s1", "-q -s2"), entries!!.map { it.text })
    }

    @Test
    fun `файл без own_list — секции нет, toEntries даёт пустой список`() {
        val json = """{"app":"ByeByeDPI-REINFORCED","version":"2.1.0"}"""
        val payload = SettingsUtils.readSettings(context, tempFile(json))
        assertNotNull(payload)
        assertNull(payload!!.own_list)
        assertEquals(emptyList<OwnList.Entry>(), OwnListTransfer.toEntries(payload.own_list))
    }

    @Test
    fun `чужой маркер — readSettings возвращает null (не падает)`() {
        val json = """{"app":"com.other.app","version":"1.0","own_list":[{"text":"-q"}]}"""
        assertNull(SettingsUtils.readSettings(context, tempFile(json)))
    }

    @Test
    fun `битый json — readSettings возвращает null (не падает)`() {
        assertNull(SettingsUtils.readSettings(context, tempFile("not json at all")))
    }

    // ---------- toEntries: enabled=null → включена ----------

    @Test
    fun `toEntries — enabled null в файле означает включённую запись`() {
        val entries = OwnListTransfer.toEntries(
            listOf(
                OwnListEntryExport(text = "-q -s1", enabled = null),
                OwnListEntryExport(text = "-q -s2", enabled = false),
                OwnListEntryExport(text = null, enabled = null),
            ),
        )
        assertEquals(
            listOf(
                OwnList.Entry("-q -s1", true),
                OwnList.Entry("-q -s2", false),
                OwnList.Entry("", true),
            ),
            entries,
        )
    }

    // ---------- слияние ----------

    @Test
    fun `merge — существующие не меняются, новые добавляются в конец в порядке файла`() {
        OwnList.add(context.getPreferences(), "-q -s1")
        OwnList.setEnabled(context.getPreferences(), 0, false)

        val result = OwnList.merge(
            context.getPreferences(),
            listOf(
                // существующая запись: enabled в файле true — НЕ перезаписывает false
                OwnList.Entry("-q -s1", true),
                // новая с enabled из файла
                OwnList.Entry("-q -s2", false),
                // новая без явного enabled (null уже сконвертирован в true)
                OwnList.Entry("-q -s3", true),
            ),
        )

        assertEquals(OwnList.MergeResult(added = 2, skipped = 1), result)
        val after = OwnList.entries(context.getPreferences())
        assertEquals(listOf("-q -s1", "-q -s2", "-q -s3"), after.map { it.text })
        // существующая запись сохранила своё enabled и позицию
        assertEquals(false, after[0].enabled)
        assertEquals(false, after[1].enabled)
        assertEquals(true, after[2].enabled)
    }

    @Test
    fun `merge — невалидные и пустые строки пропускаются`() {
        val result = OwnList.merge(
            context.getPreferences(),
            listOf(
                OwnList.Entry("   ", true),
                OwnList.Entry("http://not-a-strategy", true),
                OwnList.Entry("без флага в начале", true),
                OwnList.Entry("-q -s1", true),
            ),
        )
        assertEquals(OwnList.MergeResult(added = 1, skipped = 3), result)
        assertEquals(listOf("-q -s1"), OwnList.entries(context.getPreferences()).map { it.text })
    }

    @Test
    fun `merge — дубликаты внутри файла пропускаются`() {
        val result = OwnList.merge(
            context.getPreferences(),
            listOf(
                OwnList.Entry("-q -s1", true),
                OwnList.Entry("  -q -s1  ", false), // тот же текст после trim
                OwnList.Entry("-q -s2", true),
            ),
        )
        assertEquals(OwnList.MergeResult(added = 2, skipped = 1), result)
        val after = OwnList.entries(context.getPreferences())
        assertEquals(listOf("-q -s1", "-q -s2"), after.map { it.text })
        assertEquals(true, after[0].enabled) // enabled первого вхождения файла
    }

    @Test
    fun `merge — нечего добавлять, список не пересохраняется`() {
        OwnList.add(context.getPreferences(), "-q -s1")
        val before = context.getPreferences().getString(OwnList.KEY, null)
        val result = OwnList.merge(
            context.getPreferences(),
            listOf(OwnList.Entry("-q -s1", true)),
        )
        assertEquals(OwnList.MergeResult(added = 0, skipped = 1), result)
        assertEquals(before, context.getPreferences().getString(OwnList.KEY, null))
    }

    // ---------- expandSni ----------

    @Test
    fun `expandSni — подставляет SNI в кавычках, строки без плейсхолдера не трогает`() {
        assertEquals("-n \"ya.ru\" -s5", OwnList.expandSni("-n {sni} -s5", "ya.ru"))
        assertEquals("-q -s5", OwnList.expandSni("-q -s5", "ya.ru"))
    }
}
