package io.github.romanvht.byedpi.utility

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * D-5/2 (план v7.3 §4): «Свой список» — полноценное хранилище собственных
 * стратегий пользователя (закрывает P17/U-редактор).
 *
 * Хранение: ключ [KEY] в default-prefs, JSON-массив [{"text": …, "enabled": …}]
 * (Gson). Записи создаются ВКЛЮЧЕННЫМИ; порядок — добавления (стабильный).
 *
 * Миграция при первом чтении: если [KEY] ещё не существует, а старый ключ
 * [LEGACY_KEY] («Тест прокси» в настройках, D-3) непуст — все непустые строки
 * переносятся записями с enabled=true. Факт записи [KEY] (даже пустого
 * массива) — маркер «мигрировано»: повторная миграция не выполняется,
 * старый ключ НЕ удаляется и остаётся fallback-чтением.
 *
 * Тумблер записи (enabled=false) исключает её из прогона «Своих стратегий»;
 * полный выкл → источник пуст (диалог источника не показывается,
 * автоподбор идёт по Стандартным — приёмка D-5/2 п.4).
 *
 * Плейсхолдер {sni} хранится КАК ЕСТЬ — подстановку byedpi_proxytest_sni
 * на прогоне делает TestService (loadSettings), как и раньше.
 *
 * Экспорт/импорт настроек: ключ живёт в default-prefs → попадает в секцию
 * SETTINGS автоматически; на D-5/4 проверить, что он не исключён.
 */
object OwnList {
    private const val TAG = "OwnList"

    /** Ключ хранилища «Свой список» в default-prefs (JSON-массив). */
    const val KEY = "byedpi_own_list"

    /** Старый ключ «Тест прокси» (D-3): источник миграции и fallback-чтение. */
    const val LEGACY_KEY = "byedpi_proxytest_commands"

    /** Запись списка: строка стратегии + тумблер вкл/выкл. */
    data class Entry(val text: String, val enabled: Boolean = true)

    private val gson = Gson()
    private val listType = object : TypeToken<List<Entry>>() {}.type

    // ---------- чтение ----------

    /**
     * Все записи списка (в порядке добавления). Первый вызов выполняет
     * миграцию со [LEGACY_KEY] (см. документацию класса).
     */
    fun entries(prefs: SharedPreferences): List<Entry> {
        ensureMigrated(prefs)
        val json = prefs.getStringNotNull(KEY, "[]")
        return try {
            gson.fromJson<List<Entry>>(json, listType) ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Own list JSON is broken — treated as empty", e)
            emptyList()
        }
    }

    /** Включённые строки стратегий (текст как есть, {sni} не трогается). */
    fun enabledCommands(prefs: SharedPreferences): List<String> =
        entries(prefs).filter { it.enabled }.map { it.text }

    /**
     * Содержимое источника SOURCE_USER для прогона: включённые записи.
     * Fallback: хранилище ещё НЕ создано (ключа нет) — читаем старый ключ
     * как есть (защита кривых апгрейдов); после первого чтения fallback
     * больше не действует — выключенные/удалённые записи не воскресают.
     */
    fun effectiveCommands(prefs: SharedPreferences): String {
        val enabled = enabledCommands(prefs)
        if (enabled.isNotEmpty()) return enabled.joinToString("\n")
        if (prefs.getString(KEY, null) == null) {
            return prefs.getStringNotNull(LEGACY_KEY, "")
        }
        return ""
    }

    /** Есть ли хотя бы одна ВКЛЮЧЕННАЯ стратегия (условие диалога источника). */
    fun hasEnabledEntries(prefs: SharedPreferences): Boolean =
        enabledCommands(prefs).isNotEmpty()

    // ---------- изменение ----------

    /**
     * Добавление стратегии: валидация аргументов ([isValidArgs]) и дедуп
     * по точному тексту. @return true — добавлено; false — битая строка.
     * Дубликат — тихий no-op (false не вернётся, записи не изменится).
     */
    fun add(prefs: SharedPreferences, text: String): Boolean {
        val clean = text.trim()
        if (!isValidArgs(clean)) return false
        val current = entries(prefs).toMutableList()
        if (current.any { it.text == clean }) {
            Log.i(TAG, "Own list: duplicate skipped")
            return true
        }
        current.add(Entry(clean, true))
        save(prefs, current)
        return true
    }

    /**
     * Пакетное удаление записей по индексам (в порядке [entries]).
     * Один вызов обслуживает и точечное удаление (одна строка в режиме
     * удаления), и полную очистку («Выбрать все» → все индексы).
     * Индексы вне диапазона и дубликаты игнорируются; оставшиеся записи
     * сохраняют свой относительный порядок.
     */
    fun removeAll(prefs: SharedPreferences, indices: Collection<Int>) {
        if (indices.isEmpty()) return
        val current = entries(prefs)
        val doomed = indices.filter { it in current.indices }.toSet()
        if (doomed.isEmpty()) return
        save(prefs, current.filterIndexed { i, _ -> i !in doomed })
        Log.i(TAG, "Own list: removed ${doomed.size} of ${current.size} entries")
    }

    /** Тумблер записи: выкл → прогон «Своих стратегий» её пропускает. */
    fun setEnabled(prefs: SharedPreferences, index: Int, enabled: Boolean) {
        val current = entries(prefs).toMutableList()
        if (index !in current.indices) return
        current[index] = current[index].copy(enabled = enabled)
        save(prefs, current)
    }

    // ---------- слияние импорта (C, план 2027-01-01 §3.2) ----------

    /** C: итог слияния файла «Своего списка» с текущим списком. */
    data class MergeResult(val added: Int, val skipped: Int)

    /**
     * C (план 2027-01-01 §3.2): слияние импортируемого файла со списком.
     * Семантика (решение пользователя):
     * - для каждой входящей записи: text.trim(); пустые и невалидные
     *   ([isValidArgs]) — skipped++;
     * - текст уже есть в текущем списке — запись НЕ меняется (ни enabled,
     *   ни порядок), skipped++;
     * - дубликаты внутри файла — тоже skipped++;
     * - отсутствующие — добавляются В КОНЕЦ в порядке файла с enabled из
     *   файла (enabled == null в DTO конвертируется в true вызывающим
     *   кодом, [OwnListTransfer.toEntries]);
     * - список сохраняется один раз (только если что-то добавлено).
     */
    fun merge(prefs: SharedPreferences, incoming: List<Entry>): MergeResult {
        val current = entries(prefs).toMutableList()
        val existing = current.mapTo(HashSet()) { it.text }
        var added = 0
        var skipped = 0
        for (raw in incoming) {
            val text = raw.text.trim()
            if (!isValidArgs(text)) {
                skipped++
                continue
            }
            if (text in existing) {
                skipped++
                continue
            }
            current.add(Entry(text, raw.enabled))
            existing.add(text)
            added++
        }
        if (added > 0) save(prefs, current)
        Log.i(TAG, "Own list: merge done — added $added, skipped $skipped")
        return MergeResult(added, skipped)
    }

    /**
     * C/D (план 2027-01-01 §3.2/§4.2): подстановка SNI в плейсхолдер
     * {sni} — «"<sni>» в кавычках (как DiagnosticsActivity.runSingle и
     * прогон пака). Строки без плейсхолдера не меняются.
     */
    fun expandSni(text: String, sni: String): String = text.replace("{sni}", "\"$sni\"")

    private fun save(prefs: SharedPreferences, list: List<Entry>) {
        prefs.edit { putString(KEY, gson.toJson(list)) }
    }

    /**
     * Миграция при первом чтении: ключа ещё нет + старый ключ непуст →
     * все непустые строки старого ключа становятся включёнными записями.
     * После записи (даже пустого массива) миграция не повторяется.
     */
    private fun ensureMigrated(prefs: SharedPreferences) {
        if (prefs.getString(KEY, null) != null) return
        val legacy = prefs.getStringNotNull(LEGACY_KEY, "")
        val migrated = legacy.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { Entry(it, true) }
        prefs.edit { putString(KEY, gson.toJson(migrated)) }
        Log.i(TAG, "Own list: migration from legacy key done (${migrated.size} entries)")
    }

    // ---------- валидация ----------

    /**
     * Валидация строки стратегии (существующий разбор аргументов
     * [shellSplit] + базовые правила ciadpi):
     *  - одна строка = одна стратегия (без переносов внутри);
     *  - непустая и начинается с флага «-» (все стратегии ciadpi — список
     *    аргументов; URL/текст/мусор отсекаются);
     *  - разбор shellSplit даёт хотя бы один токен (незакрытая кавычка в
     *    конце строки «съедает» аргументы — отсекается проверкой токенов).
     */
    fun isValidArgs(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || clean.contains('\n')) return false
        if (!clean.startsWith("-")) return false
        val tokens = shellSplit(clean)
        if (tokens.isEmpty() || tokens.any { it.isBlank() }) return false
        // Незакрытая кавычка: shellSplit не отличает её от экранированной —
        // проверяем парность «наивно» (достаточно для защиты от опечаток).
        if (clean.count { it == '"' } % 2 != 0) return false
        if (clean.count { it == '\'' } % 2 != 0) return false
        return true
    }
}
