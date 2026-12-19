package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.google.gson.Gson
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.data.StrategyResult

/**
 * D4fix/2 (решения пользователя по приёмке D-4): подтверждение обновления
 * профиля сети — В ГЛАВНОМ ОКНЕ приложения, а не в строке уведомлений
 * («Применить Позже» больше не используется).
 *
 * Два случая (протокол гриллинга D-4):
 * - [KIND_RESCAN]: пересканирование сети, у которой ЕСТЬ профиль, нашло
 *   победителя (например №2) — победитель применяется сразу
 *   ([AutopilotManager]), а вопрос «обновить уже существующий профиль?»
 *   задаётся карточкой главного окна; «Да» — записать победителя в
 *   профиль, «Нет» — профиль остаётся прежним;
 * - [KIND_MANUAL]: ручной выбор стратегии (пикер главного окна) в сети с
 *   профилем — «стратегия профиля сети изменена: обновить настройки
 *   профиля?»; «Да» — перезаписать профиль выбранной стратегией.
 *
 * Элемент интерфейса появляется и исчезает, когда этого требует ситуация:
 * хранится в prefs (переживает закрытие приложения), читается главным
 * окном при каждом обновлении состояния; исчезает после ответа,
 * при смене сети (чужой сети карточка не показывается) или замещается
 * свежим запросом следующего скана/выбора.
 *
 * Хранение: prefs JSON ([KEY_PENDING], Gson; у [Pending] все параметры
 * с дефолтами — старый JSON читается без-аргументным конструктором).
 */
object ProfilePrompts {
    private const val TAG = "ProfilePrompts"
    private const val KEY_PENDING = "byedpi_profile_prompt"

    /** Пересканирование сети с профилем нашло победителя. */
    const val KIND_RESCAN = "rescan"

    /** Ручной выбор стратегии в сети с профилем (пикер главного окна). */
    const val KIND_MANUAL = "manual"

    data class Pending(
        /** [KIND_RESCAN] или [KIND_MANUAL]. */
        val kind: String = "",
        /** Ключ сети, к которой относится запрос (карточка — только там). */
        val netKey: String = "",
        /** Отображаемое имя сети (для текста карточки). */
        val netName: String = "",
        /** Код победителя/выбранной стратегии («№N» или своя строка). */
        val strategyLabel: String = "",
        /** Момент создания запроса (epoch ms). */
        val createdAt: Long = 0,
        /** KIND_RESCAN: индекс победителя (для writeFromAutotune). */
        val bestIndex: Int = -1,
        /** KIND_RESCAN: пул ротации (индексы пака, балл >= max−1). */
        val poolIndices: List<Int> = emptyList(),
        /** KIND_RESCAN: баллы всех стратегий прогона. */
        val scores: List<Int> = emptyList(),
        /** KIND_RESCAN: проходы youtubei суммарно по прогону. */
        val ytPasses: Int = 0,
        /** KIND_RESCAN: попытки youtubei суммарно по прогону. */
        val ytAttempts: Int = 0,
        /** KIND_RESCAN: cache-узлы пробы здоровья — прошедшие у победителя. */
        val probeCache: List<String> = emptyList(),
        /**
         * D-5/1: totalRequests прогона-победителя (знаменатель оценок
         * «X/Y» Стандартного списка; пишется в профиль при подтверждении).
         */
        val bestTotal: Int = 0,
        /**
         * KIND_RESCAN (свой список): строка-победитель (запись через
         * [NetworkProfiles.writeFromUserRun]; у прогона пака пусто —
         * запись по [bestIndex]); KIND_MANUAL: строка, выбранная
         * пользователем (пикер главного окна).
         */
        val command: String = "",
    )

    private val gson = Gson()

    /** Сохранение запроса (свежий запрос замещает предыдущий). */
    fun offer(context: Context, pending: Pending) {
        try {
            context.getPreferences().edit {
                putString(KEY_PENDING, gson.toJson(pending))
            }
            Log.i(TAG, "Profile update prompt offered: kind=${pending.kind}, " +
                "net='${pending.netName}', strategy=${pending.strategyLabel}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to store profile prompt", e)
        }
    }

    /**
     * Запрос для СЕТИ [netKey] (карточка главного окна). Запрос другой сети
     * не показывается и не стирается — он останется в своей сети
     * (элемент исчезает, «когда этого требует ситуация»).
     */
    fun pendingFor(context: Context, netKey: String): Pending? {
        val raw = try {
            context.getPreferences().getString(KEY_PENDING, null)
        } catch (_: Exception) {
            null
        } ?: return null
        val pending = try {
            gson.fromJson(raw, Pending::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read profile prompt", e)
            return null
        }
        if (pending == null || pending.kind.isBlank()) return null
        if (pending.netKey != netKey) return null
        return pending
    }

    /** Запрос ждёт решения для этой сети (гейт профиля/ротации на старте). */
    fun hasPending(context: Context, netKey: String): Boolean =
        pendingFor(context, netKey) != null

    /** Запрос решён («Да»/«Нет») — карточка исчезает. */
    fun clear(context: Context) {
        try {
            context.getPreferences().edit { remove(KEY_PENDING) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear profile prompt", e)
        }
    }

    /**
     * «Да» — перезаписать профиль сети. KIND_RESCAN — победителем
     * последнего скана ([NetworkProfiles.writeFromAutotune] / с данными
     * прогона своего списка — [NetworkProfiles.writeFromUserRun]);
     * KIND_MANUAL — выбранной строкой ([NetworkProfiles.writeFromManualPick]).
     * Быстрая запись + очистка запроса (карточка исчезает). RTT-база
     * победителя снимается ОТДЕЛЬНО вызывающим кодом (проба на живом
     * движке с уже применённым победителем — D-4 §4.2); при её сбое
     * базу восстановит уточнение D4fix/3 при следующих пробах.
     */
    fun confirm(context: Context, pending: Pending) {
        try {
            when {
                pending.kind == KIND_RESCAN && pending.bestIndex >= 0 ->
                    // прогон пака — запись по индексу победителя
                    NetworkProfiles.writeFromAutotune(
                        context,
                        pending.bestIndex,
                        pending.poolIndices,
                        pending.scores,
                        pending.ytPasses,
                        pending.ytAttempts,
                        probeCache = pending.probeCache,
                        totalRequests = pending.bestTotal,
                    )
                pending.kind == KIND_RESCAN && pending.command.isNotBlank() ->
                    // прогон своего списка — запись по строке-победителю
                    NetworkProfiles.writeFromUserRun(
                        context,
                        listOf(StrategyResult(command = pending.command)),
                        pending.scores,
                        0,
                        pending.ytPasses,
                        pending.ytAttempts,
                        probeCache = pending.probeCache,
                        totalRequests = pending.bestTotal,
                    )
                pending.kind == KIND_MANUAL ->
                    NetworkProfiles.writeFromManualPick(context, pending.command)
            }
            Log.i(TAG, "Profile updated after confirmation: kind=${pending.kind}, " +
                "net='${pending.netName}', strategy=${pending.strategyLabel}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update profile after confirmation", e)
        } finally {
            clear(context)
        }
    }

    /** Код победителя скана для карточки («№N» пака S / своя строка). */
    fun packCodeFor(index: Int): String = StrategyCodes.codeFor(index)
}
