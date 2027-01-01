package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.data.AppSettings
import io.github.romanvht.byedpi.data.OwnListEntryExport
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * C (план 2027-01-01 §3.3): перенос «Своего списка» — экспорт/импорт
 * файла по образцу [ProfilesTransfer] (D-5/4fix1).
 *
 * Файл — общий контейнер [AppSettings] (маркер
 * [SettingsUtils.APP_MARKER], version = versionName); единственная
 * секция — own_list: ВСЕ записи в порядке списка, text — точный текст
 * записи ({sni} как есть), enabled — фактическое состояние тумблера
 * (включая false). Остальные секции null — Gson не сериализует null-поля,
 * старые приложения читают файл как прежде. БЕЗ маскирования: это
 * пользовательские строки (ОВ-5 маскирует только стратегии
 * Стандартного списка; свои строки открыты и в экспорте настроек).
 *
 * Импорт — слияние [OwnList.merge]: добавляются только отсутствующие
 * строки с их enabled (пропуск enabled в файле → true); существующие
 * записи (текст, enabled, порядок) не меняются. Файл без секции
 * own_list/пустой → «в файле нет стратегий» (own_import_empty); чужой
 * маркер/битый файл — существующий import_failed ([SettingsUtils]
 * проверяет маркер при чтении).
 */
object OwnListTransfer {
    private const val TAG = "OwnListTransfer"

    /**
     * Готовый JSON файла «Своего списка». null — список пуст (нечего
     * экспортировать; вызывающий код показывает own_export_none и не
     * открывает пикер/шеринг).
     */
    fun exportJson(context: Context): String? {
        val entries = OwnList.entries(context.getPreferences())
        if (entries.isEmpty()) return null
        val export = AppSettings(
            app = SettingsUtils.APP_MARKER,
            version = BuildConfig.VERSION_NAME,
            history = null,
            apps = null,
            domainLists = null,
            settings = null,
            own_list = entries.map { OwnListEntryExport(text = it.text, enabled = it.enabled) },
        )
        return Gson().toJson(export)
    }

    /**
     * Единое имя файла для сохранения и шеринга:
     * bbd_own_list_<штамп yyyyMMdd_HHmm>.json.
     */
    fun exportFileName(@Suppress("UNUSED_PARAMETER") context: Context): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        return "bbd_own_list_$stamp.json"
    }

    /**
     * Папка кеша для файлов, уходящих в шеринг (ACTION_SEND) —
     * cache/export/, объявлена в res/xml/file_paths.xml
     * (cache-path np_profile_exports, общий для экспортов).
     */
    fun exportCacheDir(context: Context): File {
        val dir = File(context.cacheDir, "export")
        dir.mkdirs()
        return dir
    }

    /**
     * Чтение файла «Своего списка» (через общий контейнер): возвращает
     * секцию own_list или null (секции нет; чужой маркер/битый файл —
     * [SettingsUtils.readSettings] показывает import_failed и возвращает
     * null — сюда тоже приходит null).
     */
    fun readOwnList(context: Context, uri: Uri): List<OwnListEntryExport>? =
        SettingsUtils.readSettings(context, uri)?.own_list

    /**
     * DTO файла → записи списка для [OwnList.merge]: text null → пустая
     * строка (отсеется валидацией слияния), enabled null (нет в файле) —
     * запись включена (решение пользователя по импорту).
     */
    fun toEntries(payload: List<OwnListEntryExport>?): List<OwnList.Entry> =
        payload.orEmpty().map { OwnList.Entry(it.text.orEmpty(), it.enabled ?: true) }
}
