package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * D-2 (план развития v7.2 §3.4): самопроверка записи в filesDir.
 *
 * Ожидание: filesDir всегда доступен приложению — но пользователь
 * просил ЯВНЫЙ ответ «Android не мешает записи» вместо догадок, когда
 * профили сетей/результаты тестов «не сохраняются». Проверка: mkdir
 * (если нужно) + запись + чтение + удаление временного файла.
 *
 * Запуск: при старте приложения (MainActivity.onCreate, один раз за
 * сессию достаточно). При неудаче — тост с причиной; результат
 * фиксируется в prefs и печатается строкой окружения в X2-отчёте
 * («Диагностика»), так что история проверок видна в отчётах.
 */
object StorageSelfCheck {
    private const val TAG = "StorageSelfCheck"
    private const val FILE_NAME = "storage_selfcheck.tmp"

    private const val KEY_LAST_AT = "byedpi_filesdir_check_at"
    private const val KEY_LAST_OK = "byedpi_filesdir_check_ok"
    private const val KEY_LAST_ERROR = "byedpi_filesdir_check_error"

    /**
     * Проверка записи. Возвращает true при успехе; причина неудачи
     * сохраняется и доступна через [lastError]/[describe]. Падений не бросает.
     */
    fun run(context: Context): Boolean {
        val app = context.applicationContext
        val error = runCatching {
            val dir = app.filesDir
            if (!dir.isDirectory && !dir.mkdirs()) {
                error("mkdirs failed: ${dir.absolutePath}")
            }
            val file = File(dir, FILE_NAME)
            file.writeText("ok")
            if (file.readText() != "ok") error("readback mismatch")
            if (!file.delete() || file.exists()) error("delete failed")
            null
        }.getOrElse { it.message ?: "unknown error" }

        try {
            app.getPreferences().edit {
                putLong(KEY_LAST_AT, System.currentTimeMillis())
                putBoolean(KEY_LAST_OK, error == null)
                putString(KEY_LAST_ERROR, error ?: "")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist self-check result", e)
        }
        if (error != null) Log.e(TAG, "filesDir write check FAILED: $error")
        else Log.i(TAG, "filesDir write check OK")
        return error == null
    }

    /** Причина последней неудачи (пустая строка — успех или не проверялось). */
    fun lastError(context: Context): String =
        context.getPreferences().getStringNotNull(KEY_LAST_ERROR, "")

    /** Строка для «Диагностики»: OK с датой либо ОШИБКА с причиной. */
    fun describe(context: Context): String {
        val prefs = context.getPreferences()
        val at = prefs.getLong(KEY_LAST_AT, 0L)
        val time = if (at > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date(at))
        } else "-"
        return if (prefs.getBoolean(KEY_LAST_OK, true) && lastError(context).isEmpty()) {
            "OK ($time)"
        } else {
            "ОШИБКА: ${lastError(context).ifBlank { "неизвестно" }} ($time)"
        }
    }
}
