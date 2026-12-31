package io.github.romanvht.byedpi.fragments

import android.os.Bundle
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.ui.GeneratorPresets
import io.github.romanvht.byedpi.generator.ui.GeneratorSettingsValidation
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.launch

/**
 * Экран «Настройки генератора» (P5, этап 14) — PreferenceFragmentCompat
 * по паттерну [ProxyTestSettingsFragment]: ключи — те же префы, что читает
 * Android-слой при старте сессии ([GenerationParams.PREF_*] — поиск,
 * `FitnessCalculator.PREF_*` — веса fitness, `StrategyCache.PREF_CACHE_*`
 * — кэш), границы — [GeneratorSettingsValidation.normalized].
 *
 * - пресеты «Быстро/Стандарт/Тщательно» (ключи `gen_preset_*`) —
 *   [GeneratorPresets.searchParams] (только параметры поиска; runs
 *   бенчмарка пресеты не меняют);
 * - «Сбросить к дефолтам» — удаляет [GeneratorSettingsValidation
 *   .EDITABLE_KEYS] (отсутствующее значение → дефолт при старте);
 * - «Очистить кэш» — диалог подтверждения → [StrategyCache.clear];
 * - параллельные X2-прогоны — информационная строка (concurrency = 1
 *   зафиксирован на Android-пути, K1a/этап 2).
 */
class GeneratorSettingsFragment : PreferenceFragmentCompat() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.byedpi_gen_settings, rootKey)

        // Валидация ввода: нечисловое/вне границ — отклонение с сообщением
        // (границы показаны в заголовках полей).
        for (key in GeneratorSettingsValidation.EDITABLE_KEYS) {
            findPreference<EditTextPreference>(key)?.bindValidation(key)
        }

        for (preset in GeneratorPresets.ALL) {
            findPreference<Preference>(KEY_PRESET_PREFIX + preset)?.setOnPreferenceClickListener {
                applyPreset(preset)
                true
            }
        }

        findPreference<Preference>(KEY_RESET_DEFAULTS)?.setOnPreferenceClickListener {
            resetDefaults()
            true
        }

        findPreference<Preference>(KEY_CLEAR_CACHE)?.setOnPreferenceClickListener {
            confirmClearCache()
            true
        }
    }

    /** Валидация одного числового поля: зажатое значение — принимается,
     *  вне границ/нечисловое — тост + отказ (framework не пишет в префы). */
    private fun EditTextPreference.bindValidation(key: String) {
        setOnPreferenceChangeListener { pref, newValue ->
            val raw = newValue as? String
            val normalized = raw?.let { GeneratorSettingsValidation.normalized(key, it) }
            val valid = raw != null && normalized != null &&
                normalized.toDoubleOrNull() == raw.toDoubleOrNull()
            if (!valid) {
                Toast.makeText(requireContext(), R.string.gen_settings_invalid, Toast.LENGTH_SHORT).show()
            }
            valid
        }
    }

    /** Пресет → префы параметров поиска (значения уже в границах — зажим
     *  [GeneratorSettingsValidation] их не изменит) + обновление видимых
     *  полей EditTextPreference (иначе экран показывает старые значения). */
    private fun applyPreset(preset: String) {
        val values = GeneratorPresets.searchParams(preset)
        requireContext().getPreferences().edit {
            for ((key, value) in values) {
                putString(key, value)
            }
        }
        refreshEditableFields(values)
        toast(R.string.gen_preset_applied, presetLabel(preset))
    }

    /** Локализованная метка пресета (строки gen_preset_*). */
    private fun presetLabel(preset: String): String = getString(
        when (preset) {
            GeneratorPresets.FAST -> R.string.gen_preset_fast
            GeneratorPresets.THOROUGH -> R.string.gen_preset_thorough
            else -> R.string.gen_preset_standard
        },
    )

    /** «Сбросить к дефолтам»: удаление всех редактируемых префов —
     *  отсутствующее значение читается как дефолт (fromPrefs/floatPref;
     *  удаление после обновления полей оставляет UI и префы согласованными). */
    private fun resetDefaults() {
        refreshEditableFields(GeneratorSettingsValidation.DEFAULTS)
        requireContext().getPreferences().edit {
            for (key in GeneratorSettingsValidation.EDITABLE_KEYS) {
                remove(key)
            }
        }
        toast(R.string.gen_settings_reset_done)
    }

    /** Обновить тексты/саммари полей после изменения префов в обход
     *  PreferenceManager (пресет, сброс): setText синхронизирует summary
     *  SimpleSummaryProvider и внутреннее значение для диалога. */
    private fun refreshEditableFields(values: Map<String, String>) {
        for ((key, value) in values) {
            val pref = findPreference<EditTextPreference>(key) ?: continue
            if (pref.text != value) pref.text = value
        }
    }

    /** «Очистить кэш»: диалог подтверждения → [StrategyCache.clear]. */
    private fun confirmClearCache() {
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.gen_settings_cache_clear)
            .setMessage(R.string.gen_settings_cache_clear_message)
            .setPositiveButton(R.string.gen_settings_cache_clear_positive) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val removed = StrategyCache.forContext(requireContext()).clear()
                    if (removed < 0) {
                        // -1 — sentinel ошибки StrategyCache.clear(); не
                        // показываем пользователю «успех (записей: -1)».
                        toast(R.string.gen_cache_clear_failed)
                    } else {
                        toast(R.string.gen_cache_cleared, removed)
                    }
                }
            }
            .setNegativeButton(R.string.gen_exit_cancel) { dialog, _ -> dialog.dismiss() }
            .setCancelable(true)
            .show()
    }

    private fun toast(resId: Int, arg: Any? = null) {
        val text = arg?.let { getString(resId, it) } ?: getString(resId)
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val KEY_PRESET_PREFIX = "gen_preset_"
        const val KEY_RESET_DEFAULTS = "gen_reset_defaults"
        const val KEY_CLEAR_CACHE = "gen_clear_cache"
    }
}
