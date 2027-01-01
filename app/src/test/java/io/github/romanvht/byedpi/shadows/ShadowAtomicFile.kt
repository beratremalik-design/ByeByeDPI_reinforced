package io.github.romanvht.byedpi.shadows

import android.util.AtomicFile
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Теневой [AtomicFile] с семантикой rename(2) Linux — подключается
 * тестами профилей сетей через `@Config(shadows = [ShadowAtomicFile::class])`.
 *
 * Зачем: настоящий `AtomicFile.finishWrite` перемещает результат записи
 * `rename(mNewName → mBaseName)`, а `rename` на неудаче молча пишет
 * `Log.e` и НЕ бросает исключение. На устройстве (Linux) rename(2)
 * атомарно ЗАМЕНЯЕТ существующий файл, прод-код корректен. Но в
 * юнит-тестах на Windows-JVM (Robolectric, CI windows-latest)
 * `java.io.File.renameTo` НЕ заменяет существующую цель — каждый
 * AtomicFile-апдейт поверх уже существующего файла молча теряется
 * (saveAll оставляет прежнее содержимое, а последующий `openRead`
 * удаляет «протухший» .new как устаревший). Тесты, делающие НЕСКОЛЬКО
 * записей профиля подряд (putProfile + writeFromAutotune / 3×putProfile /
 * putProfile + writeFromManualPick), на такой платформе читали СТАРЫЙ
 * файл (CI 2027-01-01: NetworkProfilesScoresTest:134/202).
 *
 * Тень повторяет публичный контракт (startWrite/finishWrite/failWrite/
 * openRead/delete), заменяя перенос файла на платформонезависимый
 * `Files.move(REPLACE_EXISTING)` — ровно те семантики, что у
 * продакшена на устройстве; остальное поведение (в т.ч. незатронутые
 * методы настоящего класса через реальные поля) не меняется.
 */
@Implements(AtomicFile::class)
class ShadowAtomicFile {

    @RealObject
    private lateinit var realFile: AtomicFile

    /** mBaseName настоящего AtomicFile (имена полей инструментарий сохраняет). */
    private val base: File
        get() = AtomicFile::class.java.getDeclaredField("mBaseName")
            .apply { isAccessible = true }
            .get(realFile) as File

    /** mNewName настоящего AtomicFile: base + «.new» (см. конструктор AOSP). */
    private val newFile: File
        get() = File(base.path + ".new")

    @Implementation
    fun startWrite(): FileOutputStream {
        val parent = newFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Failed to create directory for $newFile")
        }
        return FileOutputStream(newFile)
    }

    @Implementation
    fun finishWrite(stream: FileOutputStream?) {
        if (stream == null) return
        try {
            stream.fd.sync()
        } catch (_: IOException) {
            // как настоящий AtomicFile: лог без исключения
        }
        stream.close()
        // REPLACE_EXISTING — замена существующей цели на любой ФС;
        // File.renameTo молча не заменяет существующий файл на NTFS
        Files.move(newFile.toPath(), base.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    @Implementation
    fun failWrite(stream: FileOutputStream?) {
        if (stream == null) return
        try {
            stream.fd.sync()
        } catch (_: IOException) {
            // как настоящий AtomicFile: лог без исключения
        }
        stream.close()
        if (!newFile.delete()) {
            // как настоящий AtomicFile: только лог
        }
    }

    @Implementation
    fun openRead(): FileInputStream {
        if (newFile.exists() && base.exists()) {
            // устаревший .new от незавершённой записи — как настоящий openRead
            newFile.delete()
        }
        return FileInputStream(base)
    }

    @Implementation
    fun delete() {
        newFile.delete()
        base.delete()
    }
}
