package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.SharedPreferences
import io.github.romanvht.byedpi.data.Command
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.StrategyCodes
import com.google.gson.Gson
import androidx.core.content.edit

class HistoryUtils(context: Context) {

    private val context = context.applicationContext
    private val sharedPreferences: SharedPreferences = context.getPreferences()
    private val historyKey = "byedpi_command_history"
    private val maxHistorySize = 40

    fun addCommand(command: String) {
        if (command.isBlank()) return

        val history = getHistory().toMutableList()
        val unpinned = history.filter { !it.pinned }
        val search = history.find { it.text == command }

        if (search == null) {
            history.add(0, Command(command))
            if (history.size > maxHistorySize) {
                if (unpinned.isNotEmpty()) {
                    history.remove(unpinned.last())
                }
            }
        }

        saveHistory(history)
    }

    fun pinCommand(command: String) {
        val history = getHistory().toMutableList()
        history.find { it.text == command }?.pinned = true
        saveHistory(history)
    }

    fun unpinCommand(command: String) {
        val history = getHistory().toMutableList()
        history.find { it.text == command }?.pinned = false
        saveHistory(history)
    }

    fun deleteCommand(command: String) {
        val history = getHistory().toMutableList()
        history.removeAll { it.text == command }
        saveHistory(history)
    }

    fun renameCommand(command: String, newName: String) {
        val history = getHistory().toMutableList()
        history.find { it.text == command }?.name = newName
        saveHistory(history)
    }

    fun editCommand(command: String, newText: String) {
        val history = getHistory().toMutableList()
        history.find { it.text == command }?.text = newText
        saveHistory(history)
    }

    fun getHistory(): List<Command> {
        val historyJson = sharedPreferences.getString(historyKey, null)
        return if (historyJson != null) {
            Gson().fromJson(historyJson, Array<Command>::class.java).toList()
        } else {
            emptyList()
        }
    }

    fun getPinnedHistory(): List<Command> {
        return getHistory().filter { it.pinned }
    }

    fun saveHistory(history: List<Command>) {
        val historyJson = Gson().toJson(history)
        sharedPreferences.edit { putString(historyKey, historyJson) }
        ShortcutUtils.update(context)
    }

    fun clearAllHistory() {
        saveHistory(emptyList())
    }

    fun clearUnpinnedHistory() {
        val history = getHistory().filter { it.pinned }
        saveHistory(history)
    }

    /**
     * W2/п.11: разовая миграция legacy-истории (записи-«хвосты» тянутся
     * из prefs прежних установок). Старые записи пересопоставляются
     * улучшенным матчером [StrategyCodes.indexForCommand] (обратная
     * замена {sni} только в аргументе -n); совпавшие с паком записи
     * нормализуются к канонической строке пака с подставленным SNI —
     * дальше они всюду показываются кодом и распознаются как пак.
     * Несопоставимые (введённые вручную) остаются сырыми строками —
     * это осознанный ввод пользователя.
     *
     * Форма строки при применении не меняется (подстановка {sni} в
     * момент применения не выполняется), поэтому храним каноническую
     * строку пака С ПОДСТАВЛЕННЫМ текущим SNI — применение даёт тот же
     * результат, что и прежде.
     *
     * @return число переписанных записей.
     */
    fun migratePackCodes(sni: String): Int {
        val history = getHistory()
        if (history.isEmpty()) return 0
        var rewritten = 0
        val updated = history.map { entry ->
            val index = StrategyCodes.indexForCommand(entry.text, sni) ?: return@map entry
            val canonical = DefaultStrategyPack.PACK[index].replace("{sni}", "\"$sni\"")
            if (canonical != entry.text) {
                rewritten++
                entry.copy(text = canonical)
            } else {
                entry
            }
        }
        if (rewritten > 0) saveHistory(updated)
        return rewritten
    }
}
