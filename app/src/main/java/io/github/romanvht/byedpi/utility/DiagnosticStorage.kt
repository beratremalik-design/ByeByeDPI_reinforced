package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * U6: хранилище диагностических отчётов.
 *
 * Структура (запрошено пользователем 2026-11-27):
 *   <базовая папка>/X2_diagnostic_tests/
 *       one_test/            — одиночные выбранные стратегии
 *       all_tests_of_the_pack/ — полный пак ×2
 *       custom_test/         — свои стратегии пользователя
 * Внутри каждой — подпапка сканирования «2026.11.27_21.30_one»
 * (дата.месяц.день_часы.минуты_суффикс), в ней — отчёт в txt.
 *
 * Ротация: считаются ВСЕ подпапки сканирования трёх видов суммарно.
 * Как только их число достигает 50, перед новым сканированием удаляются
 * все старые (вместе с содержимым); сами служебные папки
 * X2_diagnostic_tests / one_test / all_tests_of_the_pack / custom_test
 * остаются пустыми. 51-е сканирование становится первым.
 *
 * Базовая папка:
 *  - по умолчанию — папка приложения (Android/data/<pkg>/files);
 *  - если пользователь выбрал постоянную папку через системный выбор
 *    (SAF, ACTION_OPEN_DOCUMENT_TREE) — структура создаётся в ней.
 *    Право на дерево сохраняется (takePersistableUriPermission).
 *
 * Приватность: всё пишется только локально; сетевых операций нет.
 */
object DiagnosticStorage {
    private const val TAG = "DiagnosticStorage"

    const val BASE_DIR_NAME = "X2_diagnostic_tests"
    const val DIR_ONE = "one_test"
    const val DIR_ALL = "all_tests_of_the_pack"
    const val DIR_CUSTOM = "custom_test"

    /** Максимум подпапок сканирования (суммарно по трём видам). */
    const val MAX_SCAN_FOLDERS = 50

    private const val PREF_TREE_URI = "diagnostic_storage_tree_uri"

    /** Вид сканирования: подпапка + суффикс имени подпапки с датой. */
    enum class Kind(val dirName: String, val suffix: String) {
        ONE(DIR_ONE, "one"),
        ALL(DIR_ALL, "all"),
        CUSTOM(DIR_CUSTOM, "custom"),
    }

    /** Результат сохранения отчёта: читаемый путь + intent «Открыть папку с тестом». */
    data class SavedScan(
        val location: String,
        val openIntent: Intent?,
    )

    // ---------- базовая папка ----------

    fun pickedTreeUri(context: Context): Uri? {
        val value = context.getPreferences().getStringNotNull(PREF_TREE_URI, "")
        if (value.isBlank()) return null
        return try {
            val uri = Uri.parse(value)
            // право могло устареть после перезагрузки/чистки — проверять нечем,
            // падение чтения поймаем при записи и предложим выбрать заново
            uri
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Запомнить выбранную пользователем постоянную папку (SAF-дерево).
     * @return true, если право сохранено успешно.
     */
    fun setPickedTreeUri(context: Context, treeUri: Uri): Boolean {
        return try {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            context.getPreferences().edit().putString(PREF_TREE_URI, treeUri.toString()).apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist tree uri", e)
            false
        }
    }

    fun clearPickedTreeUri(context: Context) {
        context.getPreferences().edit().remove(PREF_TREE_URI).apply()
    }

    /** true = используется папка приложения (SAF-папка не выбрана). */
    fun usesAppFolder(context: Context): Boolean = pickedTreeUri(context) == null

    /** Папка приложения: Android/data/<pkg>/files (или внутренняя, если внешней нет). */
    fun appBaseDir(context: Context): File {
        val external = context.getExternalFilesDir(null) ?: context.filesDir
        return File(external, BASE_DIR_NAME)
    }

    /** Человекочитаемый путь базовой папки (для интерфейса). */
    fun baseLocation(context: Context): String {
        val uri = pickedTreeUri(context)
        return if (uri == null) {
            appBaseDir(context).absolutePath
        } else {
            DocumentFile.fromTreeUri(context, uri)?.uri?.path ?: uri.toString()
        }
    }

    // ---------- структура папок ----------

    private fun stampNow(): String =
        SimpleDateFormat("yyyy.MM.dd_HH.mm", Locale.ENGLISH).format(Date())

    private fun findOrCreateDir(parent: DocumentFile, name: String): DocumentFile? =
        parent.findFile(name) ?: parent.createDirectory(name)

    private fun findOrCreateDir(parent: File, name: String): File {
        val dir = File(parent, name)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("cannot create ${dir.absolutePath}")
        }
        return dir
    }

    /**
     * Создаёт (при необходимости) структуру X2_diagnostic_tests.
     * @return true при успехе.
     */
    fun ensureStructure(context: Context): Boolean = try {
        val uri = pickedTreeUri(context)
        if (uri == null) {
            ensureStructureApp(context)
        } else {
            val base = DocumentFile.fromTreeUri(context, uri)
                ?: return false
            val root = findOrCreateDir(base, BASE_DIR_NAME) ?: return false
            Kind.entries.forEach { kind -> findOrCreateDir(root, kind.dirName) ?: return false }
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "ensureStructure failed", e)
        false
    }

    private fun ensureStructureApp(context: Context) {
        val base = appBaseDir(context)
        Kind.entries.forEach { kind -> findOrCreateDir(base, kind.dirName) }
    }

    /**
     * Ротация: считаем все подпапки сканирования суммарно; если их >=
     * [MAX_SCAN_FOLDERS] — удаляем ВСЕ старые подпапки с содержимым.
     * Служебные папки видов остаются на месте (пустыми).
     */
    fun pruneScanFolders(context: Context): Int {
        var deleted = 0
        try {
            val uri = pickedTreeUri(context)
            if (uri == null) {
                val base = appBaseDir(context)
                if (!base.isDirectory) return 0
                val total = Kind.entries.sumOf { kind ->
                    File(base, kind.dirName).listFiles()?.count { it.isDirectory } ?: 0
                }
                if (total >= MAX_SCAN_FOLDERS) {
                    Kind.entries.forEach { kind ->
                        File(base, kind.dirName).listFiles()?.filter { it.isDirectory }?.forEach {
                            if (it.deleteRecursively()) deleted++
                        }
                    }
                }
            } else {
                val base = DocumentFile.fromTreeUri(context, uri) ?: return 0
                val root = base.findFile(BASE_DIR_NAME) ?: return 0
                val kindDirs = Kind.entries.mapNotNull { root.findFile(it.dirName) }
                val total = kindDirs.sumOf { dir -> dir.listFiles().count { it.isDirectory } }
                if (total >= MAX_SCAN_FOLDERS) {
                    kindDirs.forEach { dir ->
                        dir.listFiles().filter { it.isDirectory }.forEach {
                            if (it.delete()) deleted++
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "pruneScanFolders failed", e)
        }
        if (deleted > 0) Log.i(TAG, "pruned $deleted old scan folders")
        return deleted
    }

    /**
     * Сохраняет отчёт сканирования в подпапку с датой.
     *
     * @param fileName имя txt-файла, например «report_A1.txt»
     * @return [SavedScan] или null, если записать не удалось.
     */
    fun saveReport(context: Context, kind: Kind, fileName: String, content: String): SavedScan? {
        pruneScanFolders(context)
        val stamp = stampNow()
        val folderName = "${stamp}_${kind.suffix}"
        return try {
            val uri = pickedTreeUri(context)
            if (uri == null) {
                val kindDir = findOrCreateDir(appBaseDir(context), kind.dirName)
                val scanDir = findOrCreateDir(kindDir, folderName)
                val report = resolveUnique(scanDir, fileName)
                report.writeText(content)
                SavedScan(report.absolutePath, openAppFolderIntent(context, scanDir, report))
            } else {
                val base = DocumentFile.fromTreeUri(context, uri)
                    ?: throw IOException("tree unavailable")
                val root = findOrCreateDir(base, BASE_DIR_NAME)
                    ?: throw IOException("cannot create $BASE_DIR_NAME")
                val kindDir = findOrCreateDir(root, kind.dirName)
                    ?: throw IOException("cannot create ${kind.dirName}")
                val scanDir = findOrCreateDir(kindDir, folderName)
                    ?: throw IOException("cannot create $folderName")
                val report = scanDir.createFile("text/plain", uniqueName(scanDir, fileName))
                    ?: throw IOException("cannot create report file")
                context.contentResolver.openOutputStream(report.uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                } ?: throw IOException("cannot open output stream")
                SavedScan(report.uri.toString(), openTreeFolderIntent(scanDir.uri))
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveReport failed", e)
            null
        }
    }

    private fun uniqueName(dir: DocumentFile, desired: String): String {
        if (dir.findFile(desired) == null) return desired
        val dot = desired.lastIndexOf('.')
        val stem = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var n = 2
        while (dir.findFile("$stem($n)$ext") != null) n++
        return "$stem($n)$ext"
    }

    private fun resolveUnique(dir: File, desired: String): File {
        if (!File(dir, desired).exists()) return File(dir, desired)
        val dot = desired.lastIndexOf('.')
        val stem = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var n = 2
        while (File(dir, "$stem($n)$ext").exists()) n++
        return File(dir, "$stem($n)$ext")
    }

    // ---------- «Открыть папку с тестом» ----------

    /**
     * Папка приложения: пытаемся открыть саму папку системным
     * проводником; если он не умеет — открываем txt-файл отчёта через
     * FileProvider; если и это не удалось — intent вернётся null и
     * вызывающий код покажет путь во всплывающем сообщении.
     */
    private fun openAppFolderIntent(context: Context, scanDir: File, report: File): Intent? {
        val viewDir = Intent(Intent.ACTION_VIEW)
            .setDataAndType(
                Uri.parse("file://" + scanDir.absolutePath),
                DocumentsContract.Document.MIME_TYPE_DIR,
            )
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (viewDir.resolveActivity(context.packageManager) != null) return viewDir

        return try {
            val authority = "${context.packageName}.fileprovider"
            val shareUri = FileProvider.getUriForFile(context, authority, report)
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(shareUri, "text/plain")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            Log.w(TAG, "FileProvider failed", e)
            null
        }
    }

    /**
     * SAF-папка: системный проводник Android не открывает произвольные
     * tree-URI напрямую, поэтому открываем системный выбор папки,
     * спозиционированный на папке сканирования (EXTRA_INITIAL_URI) —
     * пользователь видит содержимое нужной папки.
     */
    private fun openTreeFolderIntent(scanDirUri: Uri): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .putExtra(DocumentsContract.EXTRA_INITIAL_URI, scanDirUri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** Отладочная подпись для логов сборки (не содержит секретов). */
    fun debugInfo(): String = "DiagnosticStorage ready"
}
