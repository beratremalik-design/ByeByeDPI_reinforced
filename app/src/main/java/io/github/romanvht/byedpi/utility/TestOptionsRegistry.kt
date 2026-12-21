package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.edit
import io.github.romanvht.byedpi.R

/**
 * D-5/3 (план v7.3 §5): реестр опций «Экспериментальных тестов».
 *
 * Одна запись = один тумблер экрана: (id, заголовок, prefKey, isCompatible).
 * Значения читаются/пишутся в ТЕ ЖЕ pref-ключи, что и в «Настройках», —
 * индикатор, тумблеры экрана и движок всегда согласованы (риск §10 п.7:
 * сброс опции пишет в ключ, не только в UI). Новая опция добавляется ОДНОЙ
 * записью в [ALL] — тумблеры экрана и индикатор подхватят автоматически
 * (требование ТЗ «список пополнится»).
 *
 * Совместимость (ОВ-1, план §5 п.6): перед запуском каждой стратегии
 * прогон вызывает [enforceCompatibility] — включённая несовместимая опция
 * программно «отщёлкивается» (OFF, запись в pref-ключ) + toast, прогон
 * продолжается. Начальная таблица правил (сверена с кодом StrategyChaos /
 * StrategyRandomizer / валидатором):
 *
 * | Опция          | Правило                                                   |
 * |----------------|-----------------------------------------------------------|
 * | DoH            | совместима всегда (глобальный флаг ядра, fallback ядра)   |
 * | Паузы скана    | совместима всегда (гигиена тайминга, не меняет стратегию) |
 * | Рандомизация   | совместима, если шаблон проходит проверку рандомизатора   |
 * | Джиттер ядра   | зависимость: только при включённой рандомизации (P9/P10)  |
 *
 * Рандомизация: probe — StrategyRandomizer.apply(шаблон, seed=0).ok (чистая
 * функция, детерминированная проверка структуры). Пакеты S (№1..№22) и
 * валидированные строки «Своего списка» её проходят; битые строки
 * (кавычки/структура) — нет. Dependency джиттера — тот же код, что на
 * рабочем старте: StrategyChaos.isKernelEnabled = chaos && pref.
 *
 * Отображаемое состояние опции — ЭФФЕКТИВНОЕ ([isEnabled] учитывает
 * зависимость): джиттер с выключенной рандомизацией показывается «выкл»,
 * при этом pref-ключ сохраняется (семантика dependency «Настроек»).
 * В ЭТОМ прогоне такая опция не применяется (конфигурация строится по
 * эффективным значениям).
 */
object TestOptionsRegistry {

    /** Одна опция лаборатории: тумблер экрана + правило совместимости. */
    data class Option(
        val id: String,
        @StringRes val titleRes: Int,
        val prefKey: String,
        val defaultValue: Boolean,
        /** id опции-зависимости (эта опция эффективна, только если она вкл); null — независимая. */
        val dependsOn: String? = null,
        /** Совместима ли опция со СТРАТЕГИЕЙ (шаблон уже с подставленным {sni}). */
        val isCompatible: (command: String) -> Boolean,
    )

    private val DOH = Option(
        id = "doh",
        titleRes = R.string.doh_toggle_title,
        prefKey = DnsOverHttps.KEY_ENABLED,
        defaultValue = false,
        isCompatible = { true },
    )

    private val SCAN_PAUSES = Option(
        id = "scan_pauses",
        titleRes = R.string.scan_pauses_title,
        prefKey = ScanBudget.KEY_SCAN_PAUSES,
        defaultValue = true,
        isCompatible = { true },
    )

    private val CHAOS = Option(
        id = "chaos",
        titleRes = R.string.chaos_toggle_title,
        prefKey = StrategyChaos.KEY_ENABLED,
        defaultValue = false,
        // ОВ-1: рандомизация несовместима со стратегиями, шаблон которых
        // не проходит проверку рандомизатора (детерминированный probe).
        isCompatible = { command -> StrategyRandomizer.apply(command, 0L).ok },
    )

    private val CHAOS_KERNEL = Option(
        id = "chaos_kernel",
        titleRes = R.string.chaos_kernel_toggle_title,
        prefKey = StrategyChaos.KEY_KERNEL_FLAGS,
        defaultValue = false,
        dependsOn = CHAOS.id,
        // ОВ-1 (минимум, план §5 п.6): джиттер без рандомизации запрещён
        // dependency-логикой — та же связь, что у тумблеров «Настроек».
        isCompatible = { true },
    )

    /** Состав опций (порядок = порядок тумблеров и индикатора). */
    val ALL: List<Option> = listOf(DOH, SCAN_PAUSES, CHAOS, CHAOS_KERNEL)

    fun find(id: String): Option? = ALL.firstOrNull { it.id == id }

    // ---------- чтение/запись (реальные pref-ключи) ----------

    /** ЭФФЕКТИВНОЕ состояние: тумблер + выполненная зависимость. */
    fun isEnabled(prefs: SharedPreferences, option: Option): Boolean {
        if (!prefs.getBoolean(option.prefKey, option.defaultValue)) return false
        val dep = option.dependsOn?.let { find(it) } ?: return true
        return isEnabled(prefs, dep)
    }

    /** Запись тумблера в pref-ключ (риск §10 п.7: сброс — в ключ). */
    fun setEnabled(prefs: SharedPreferences, option: Option, enabled: Boolean) {
        prefs.edit { putBoolean(option.prefKey, enabled) }
    }

    // ---------- индикатор ----------

    /**
     * Строка индикатора активных опций («DoH… вкл; Паузы… вкл; …») —
     * по ЭФФЕКТИВНЫМ значениям; обновляется на каждом рендере экрана
     * (до и во время прогона, включая программные «отщёлкивания»).
     */
    fun activeSummary(context: Context, prefs: SharedPreferences): String =
        ALL.joinToString("; ") { option ->
            val title = context.getString(option.titleRes)
            context.getString(
                if (isEnabled(prefs, option)) R.string.exp_option_on
                else R.string.exp_option_off,
                title,
            )
        }

    // ---------- совместимость на прогоне ----------

    /**
     * Отщёлкивание несовместимых опций перед запуском СТРАТЕГИИ: для каждой
     * ЭФФЕКТИВНО включённой несовместимой опции — pref OFF + toast
     * «Опция „X“ несовместима со стратегией Y — отключена»; прогон
     * продолжается. @return число отщёлкнутых опций.
     */
    fun enforceCompatibility(context: Context, label: String, command: String): Int {
        val prefs = context.getPreferences()
        var flipped = 0
        // Порядок [ALL]: зависимые ПОСЛЕ зависимости — отщёлкивание
        // рандомизации сразу делает джиттер неэффективным (без лишнего toast).
        for (option in ALL) {
            if (!isEnabled(prefs, option)) continue
            if (option.isCompatible(command)) continue
            setEnabled(prefs, option, false)
            flipped++
            Toast.makeText(
                context,
                context.getString(R.string.exp_incompatible, context.getString(option.titleRes), label),
                Toast.LENGTH_LONG,
            ).show()
        }
        return flipped
    }
}
