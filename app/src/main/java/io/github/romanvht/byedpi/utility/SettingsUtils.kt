package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat
import com.google.gson.Gson
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppSettings
import io.github.romanvht.byedpi.data.StrategyCodes
import java.io.File

object SettingsUtils {
    private const val TAG = "SettingsUtils"
    private val separatePreferenceKeys = setOf("byedpi_command_history", "selected_apps")

    /**
     * Нейтральный маркер бренда вместо applicationId (п.5: не светим id
     * пакета). D-5/4fix1: доступен ProfilesTransfer — файл экспорта
     * профилей собирается в том же контейнере AppSettings.
     */
    const val APP_MARKER = "ByeByeDPI-REINFORCED"

    /**
     * W3 (п.5): strategy-строки маскируются при экспорте (XOR+Base64 со
     * своими константами, см. StrategyMask); при импорте принимаются оба
     * формата — и кодированные, и сырые (экспорты v1.9.9).
     */
    private val strategySettingKeys = setOf(
        "byedpi_cmd_args",
        AutopilotManager.KEY_APPLIED, // byedpi_autopilot_applied_args
    )

    enum class Section {
        SETTINGS,
        HISTORY,
        APPS,
        DOMAIN_LISTS,
        PROFILES
    }

    fun getCurrentLanguage(context: Context): String {
        val lang = context.getPreferences().getStringNotNull("language", "system")
        if (lang != "system") return lang

        val locales = AppCompatDelegate.getApplicationLocales()
        return locales[0]?.language ?: java.util.Locale.getDefault().language
    }

    fun setLang(lang: String) {
        val appLocale = localeByName(lang) ?: LocaleListCompat.getEmptyLocaleList()

        if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != appLocale.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(appLocale)
        }
    }

    private fun localeByName(lang: String): LocaleListCompat? = when (lang) {
        "system" -> LocaleListCompat.getEmptyLocaleList()
        "ru" -> LocaleListCompat.forLanguageTags("ru")
        "en" -> LocaleListCompat.forLanguageTags("en")
        "tr" -> LocaleListCompat.forLanguageTags("tr")
        "kk" -> LocaleListCompat.forLanguageTags("kk")
        "vi" -> LocaleListCompat.forLanguageTags("vi")
        else -> {
            Log.w(TAG, "Invalid value for language: $lang")
            null
        }
    }

    fun setTheme(name: String) {
        val appTheme = themeByName(name) ?: AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM

        if (AppCompatDelegate.getDefaultNightMode() != appTheme) {
            AppCompatDelegate.setDefaultNightMode(appTheme)
        }
    }

    private fun themeByName(name: String): Int? = when (name) {
        "system" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        "light" -> AppCompatDelegate.MODE_NIGHT_NO
        "dark" -> AppCompatDelegate.MODE_NIGHT_YES
        else -> {
            Log.w(TAG, "Invalid value for app_theme: $name")
            null
        }
    }

    fun exportSettings(context: Context, uri: Uri, sections: Set<Section>) {
        try {
            context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                outputStream.write(settingsJson(context, sections).toByteArray())
            }
        } catch (e: Exception) {
            exportFailed(context, e)
        }
    }

    fun exportSettings(context: Context, file: File, sections: Set<Section>) {
        try {
            file.writeText(settingsJson(context, sections))
        } catch (e: Exception) {
            exportFailed(context, e)
        }
    }

    fun readSettings(context: Context, uri: Uri): AppSettings? {
        return try {
            val json = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                inputStream.bufferedReader().readText()
            } ?: return null

            parseSettings(context, json)
        } catch (e: Exception) {
            importFailed(context, e)
            null
        }
    }

    fun readSettings(context: Context, file: File): AppSettings? {
        return try {
            parseSettings(context, file.readText())
        } catch (e: Exception) {
            importFailed(context, e)
            null
        }
    }

    private fun settingsJson(context: Context, sections: Set<Section>): String {
        val prefs = context.getPreferences()
        // D-4/3 (план §5): DNS-метка и фейк-SNI активной стратегии —
        // в каждом экспорте (сравнения тестов сопровождаются метками без
        // «вспоминания»). Импорт принимает файлы обоих форматов: поля
        // nullable, старые файлы без них читаются как прежде.
        val dnsLabel = NetworkProfiles.describeSystemDns(context)
        val fakeSni = prefs.getStringNotNull("byedpi_cmd_args", "")
            .takeIf { it.isNotBlank() }
            ?.let { NetworkProfiles.fakeSniFor(it, prefs) }
            ?.takeIf { it.isNotBlank() }
        val export = AppSettings(
            // W3 (п.5): нейтральный маркер бренда вместо applicationId
            app = APP_MARKER,
            version = BuildConfig.VERSION_NAME,
            history = if (Section.HISTORY in sections) {
                HistoryUtils(context).getHistory().map { command ->
                    // W3: strategy-строки истории — в кодированном виде
                    command.copy(text = StrategyMask.mask(command.text) ?: command.text)
                }
            } else {
                null
            },
            apps = if (Section.APPS in sections) prefs.getSelectedApps() else null,
            domainLists = if (Section.DOMAIN_LISTS in sections) {
                DomainListUtils.getAllLists(context)
            } else {
                null
            },
            settings = if (Section.SETTINGS in sections) {
                prefs.all
                    .filterKeys { it !in separatePreferenceKeys }
                    .mapValues { (key, value) ->
                        when {
                            // D-5/4 (ОВ-5, решение пользователя): в State
                            // автоподбора маскируются ТОЛЬКО строки
                            // Стандартного списка в pool; прочие поля — как есть
                            key == AutopilotManager.KEY_STATE && value is String && value.isNotBlank() ->
                                maskStatePool(context)
                            // W3: текущая стратегия и применённая автоподбором —
                            // в кодированном виде
                            key in strategySettingKeys && value is String && value.isNotBlank() ->
                                StrategyMask.mask(value) ?: value
                            else -> value
                        }
                    }
            } else {
                null
            },
            dns_system = dnsLabel,
            fake_sni = fakeSni,
            profiles = if (Section.PROFILES in sections) {
                ProfilesTransfer.exportProfiles(context)
            } else {
                null
            },
        )
        return Gson().toJson(export)
    }

    private fun parseSettings(context: Context, json: String): AppSettings? {
        val settings = Gson().fromJson(json, AppSettings::class.java)
        // W3: принимаем и новый маркер бренда, и applicationId прежних
        // экспортов (v1.9.x) — обратная совместимость; прочее — чужой файл.
        if (settings?.app == APP_MARKER || settings?.app == BuildConfig.APPLICATION_ID) {
            return settings
        }

        Toast.makeText(context, R.string.import_failed, Toast.LENGTH_LONG).show()
        return null
    }

    private fun exportFailed(context: Context, exception: Exception) {
        Log.e(TAG, "Failed to export settings", exception)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, R.string.export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun importFailed(context: Context, exception: Exception) {
        Log.e(TAG, "Failed to read settings", exception)
        Toast.makeText(context, R.string.import_failed, Toast.LENGTH_SHORT).show()
    }

    fun getAvailableSections(settings: AppSettings): Set<Section> = buildSet {
        if (settings.settings != null) add(Section.SETTINGS)
        if (settings.history != null) add(Section.HISTORY)
        if (settings.apps != null) add(Section.APPS)
        if (settings.domainLists != null) add(Section.DOMAIN_LISTS)
        if (settings.profiles != null) add(Section.PROFILES)
    }

    /**
     * D-5/4 (ОВ-5, решение пользователя): в экспортируемом State автоподбора
     * (byedpi_autopilot_state) маскируются ТОЛЬКО строки СТАНДАРТНОГО списка
     * (State.pool содержит СЫРЫЕ строки стратегий — прогон пака даёт строки
     * пака S); свои строки пользователя и прочие поля State — как есть.
     * Строки прежнего пака 30 (A1..C10) не маскируются — открытый эталон.
     */
    private fun maskStatePool(context: Context): String {
        val prefs = context.getPreferences()
        val raw = prefs.getStringNotNull(AutopilotManager.KEY_STATE, "")
        if (raw.isBlank()) return raw
        return try {
            val state = AutopilotManager.getState(prefs) ?: return raw
            val pool = state.pool ?: return raw
            val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
            val masked = pool.map { value ->
                if (StrategyCodes.indexForCommand(value, sni) != null) {
                    StrategyMask.mask(value) ?: value
                } else {
                    value
                }
            }
            Gson().toJson(state.copy(pool = masked))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to mask autopilot state pool", e)
            raw
        }
    }

    /** Обратное преобразование State при импорте (понимает оба формата). */
    private fun unmaskStatePool(raw: String): String {
        if (raw.isBlank()) return raw
        return try {
            val state = Gson().fromJson(raw, AutopilotManager.State::class.java) ?: return raw
            val pool = state.pool ?: return raw
            Gson().toJson(state.copy(pool = pool.map { StrategyMask.unmaskOrRaw(it) }))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unmask autopilot state pool", e)
            raw
        }
    }

    fun importSettings(
        context: Context,
        import: AppSettings,
        sections: Set<Section>,
        onRestart: () -> Unit
    ) {
        // D-5/4 (план §6 п.2): секция «Профили сетей» решается ПЕРВОЙ —
        // конфликты ключей через диалог Q9 (Перезаписать / Пропустить),
        // записи идут в filesDir/network_profiles.json и prefs не касаются.
        // Остальные секции применяются после последнего решения.
        val profilesPayloads = if (Section.PROFILES in sections) {
            import.profiles.orEmpty()
        } else {
            emptyList()
        }

        fun applySections() {
            try {
                val prefs = context.getPreferences()

                if (Section.SETTINGS in sections && import.settings != null) {
                    prefs.edit(commit = true) {
                        prefs.all.keys
                            .filter { it !in separatePreferenceKeys }
                            .forEach { remove(it) }

                        import.settings
                            .filterKeys { it !in separatePreferenceKeys }
                            .forEach { (key, value) ->
                                when (value) {
                                    is Int -> putInt(key, value)
                                    is Boolean -> putBoolean(key, value)
                                    is String -> putString(
                                        key,
                                        when {
                                            // D-5/4 (ОВ-5): State автоподбора —
                                            // расшифровка строк пака в pool,
                                            // прочие поля как есть
                                            key == AutopilotManager.KEY_STATE ->
                                                unmaskStatePool(value)
                                            // W3: strategy-строки — расшифровка «enc1:»,
                                            // сырые значения (экспорты v1.9.9) — как есть
                                            key in strategySettingKeys ->
                                                StrategyMask.unmaskOrRaw(value)
                                            else -> value
                                        }
                                    )
                                    is Float -> putFloat(key, value)
                                    is Long -> putLong(key, value)
                                    is Double -> {
                                        when (value) {
                                            value.toInt().toDouble() -> {
                                                putInt(key, value.toInt())
                                            }
                                            value.toLong().toDouble() -> {
                                                putLong(key, value.toLong())
                                            }
                                            else -> {
                                                putFloat(key, value.toFloat())
                                            }
                                        }
                                    }
                                    is Collection<*> -> {
                                        if (value.all { it is String }) {
                                            @Suppress("UNCHECKED_CAST")
                                            putStringSet(key, (value as Collection<String>).toSet())
                                        }
                                    }
                                }
                            }
                    }
                }

                if (Section.APPS in sections && import.apps != null) {
                    prefs.edit(commit = true) { putStringSet("selected_apps", import.apps.toSet()) }
                }

                if (Section.HISTORY in sections && import.history != null) {
                    // W3: strategy-строки истории — расшифровка «enc1:»,
                    // сырые значения (экспорты v1.9.9) — как есть
                    HistoryUtils(context).saveHistory(
                        import.history.map { command ->
                            command.copy(text = StrategyMask.unmaskOrRaw(command.text))
                        }
                    )
                }

                if (Section.DOMAIN_LISTS in sections && import.domainLists != null) {
                    val normalized = import.domainLists.map {
                        if (it.isBuiltIn) {
                            it.copy(
                                isModified = it.isModified,
                                isDeleted = it.isDeleted
                            )
                        } else {
                            it.copy(
                                isModified = false,
                                isDeleted = false
                            )
                        }
                    }

                    DomainListUtils.saveLists(context, normalized)
                }

                if (Section.SETTINGS in sections) {
                    val newLang = prefs.getString("language", "system") ?: "system"
                    val newTheme = prefs.getString("app_theme", "system") ?: "system"
                    setLang(newLang)
                    setTheme(newTheme)
                }

                Handler(Looper.getMainLooper()).post {
                    onRestart()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to import settings", e)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, R.string.import_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (profilesPayloads.isNotEmpty() && context is AppCompatActivity) {
            ProfilesTransfer.importWithConflicts(context, profilesPayloads) { counts ->
                ProfilesTransfer.summaryToast(context, counts)
                applySections()
            }
        } else {
            if (profilesPayloads.isNotEmpty()) {
                // Не-Activity контекст: без диалогов Q9 — только новые ключи
                // (штатные пути идут через SettingsActivity — диалоговый контур)
                ProfilesTransfer.importFreshOnly(context, profilesPayloads)
            }
            applySections()
        }
    }

    fun resetSettings(context: Context, onRestart: () -> Unit) {
        try {
            val prefs = context.getPreferences()

            prefs.edit(commit = true) {
                clear()
            }

            HistoryUtils(context).saveHistory(emptyList())
            DomainListUtils.resetLists(context)

            setLang("system")
            setTheme("system")

            Handler(Looper.getMainLooper()).post {
                onRestart()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reset settings", e)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "Failed to reset settings", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
