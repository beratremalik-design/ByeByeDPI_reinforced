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
 *
 * D-5/3fix2 (отчёт пользователя 2026-12-22: «та же стратегия, которая
 * показывает 25/27 баллов по результатам нажатия кнопки "Автоподбор", в
 * "Экспериментальные тесты" показывает 0. И другие стратегии так же
 * показывают 0»): в D-5/3 опции лаборатории читали/писали ГЛОБАЛЬНЫЕ
 * pref-ключи «Настроек» (byedpi_chaos_enabled / byedpi_doh_enabled /
 * byedpi_chaos_kernel_flags) — активный профиль сети пользователя
 * (NetworkProfiles.applyToPrefs пишет profile.chaos/doh/kernel_jitter в
 * эти ключи) молча наследовался лабораторией, и прогон переставал быть
 * эталонным: рандомизация (P9) на каждом старте стратегии лаборатории
 * джиттерила/прореживала tuned-стратегии со свежим seed (эталонный
 * «Автоподбор» идёт мимо опций — user 25/27, лаборатория 0); DoH (P11)
 * добавлял --doh ко ВСЕМ проверкам; kernel-джиттер (P10) добавлялся БЕЗ
 * fallback-повтора, который есть у рабочего старта
 * (ServiceManager.startSession) — движок проверки мог не стартовать
 * вовсе. Обратное тоже верно: отщёлкивание несовместимой опции писало
 * ГЛОБАЛЬНЫЙ ключ — прогон лаборатории молча менял настройки рабочего
 * движка пользователя.
 *
 * Фикс: опции лаборатории — СОБСТВЕННЫЕ ключи (byedpi_exp_opt_*) с
 * эталонными дефолтами (рандомизация/DoH/джиттер — выкл, паузы — вкл).
 * Прогон лаборатории по умолчанию ЭТАЛОННЫЙ (тот же эталон, что у
 * «Автоподбора»/полного X2) и тестирует стратегии пользователя КАК ЕСТЬ
 * — методика ручного подбора; опция применяется, только если включена
 * ЯВНО тумблером экрана. Глобальные ключи не читаются и не пишутся:
 * состояние рабочего движка не наследуется и не мутируется прогоном;
 * тумблеры «Настроек» и профили сетей работают как прежде.
 *
 * Совместимость (ОВ-1, план §5 п.6): перед запуском каждой стратегии
 * прогон вызывает [enforceCompatibility] — включённая несовместимая
 * опция программно «отщёлкивается» (OFF в СВОЙ lab-ключ) + toast, прогон
 * продолжается. Таблица правил (сверена с кодом StrategyChaos /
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
 * (кавычки/структура) — нет. Dependency джиттера — та же связь, что у
 * тумблеров «Настроек»: lab-версия StrategyChaos.isKernelEnabled.
 *
 * Отображаемое состояние опции — ЭФФЕКТИВНОЕ ([isEnabled] учитывает
 * зависимость): джиттер с выключенной рандомизацией показывается «выкл»,
 * при этом lab-ключ сохраняется. В ЭТОМ прогоне такая опция не
 * применяется (конфигурация строится по эффективным значениям —
 * [effective]).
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

    /**
     * D-5/3fix2: собственные ключи лаборатории (namespace byedpi_exp_opt_*)
     * — изолированы от глобальных ключей «Настроек»; наследования и
     * мутаций нет (см. KDoc класса).
     */
    private const val LAB_KEY_PREFIX = "byedpi_exp_opt_"

    private val DOH = Option(
        id = "doh",
        titleRes = R.string.doh_toggle_title,
        prefKey = LAB_KEY_PREFIX + "doh",
        defaultValue = false,
        isCompatible = { true },
    )

    private val SCAN_PAUSES = Option(
        id = "scan_pauses",
        titleRes = R.string.scan_pauses_title,
        prefKey = LAB_KEY_PREFIX + "scan_pauses",
        defaultValue = true,
        isCompatible = { true },
    )

    private val CHAOS = Option(
        id = "chaos",
        titleRes = R.string.chaos_toggle_title,
        prefKey = LAB_KEY_PREFIX + "chaos",
        defaultValue = false,
        // ОВ-1: рандомизация несовместима со стратегиями, шаблон которых
        // не проходит проверку рандомизатора (детерминированный probe).
        isCompatible = { command -> StrategyRandomizer.apply(command, 0L).ok },
    )

    private val CHAOS_KERNEL = Option(
        id = "chaos_kernel",
        titleRes = R.string.chaos_kernel_toggle_title,
        prefKey = LAB_KEY_PREFIX + "chaos_kernel",
        defaultValue = false,
        dependsOn = CHAOS.id,
        // ОВ-1 (минимум, план §5 п.6): джиттер без рандомизации запрещён
        // dependency-логикой — та же связь, что у тумблеров «Настроек».
        isCompatible = { true },
    )

    /** Состав опций (порядок = порядок тумблеров и индикатора). */
    val ALL: List<Option> = listOf(DOH, SCAN_PAUSES, CHAOS, CHAOS_KERNEL)

    fun find(id: String): Option? = ALL.firstOrNull { it.id == id }

    /** Снимок ЭФФЕКТИВНЫХ опций лаборатории (для сборки конфигурации прогона). */
    data class Effective(
        val doh: Boolean,
        val scanPauses: Boolean,
        val chaos: Boolean,
        val kernel: Boolean,
    )

    /** D-5/3fix2: читает lab-ключи; эталонный прогон — все генерирующие опции выкл. */
    fun effective(prefs: SharedPreferences): Effective = Effective(
        doh = isEnabled(prefs, DOH),
        scanPauses = isEnabled(prefs, SCAN_PAUSES),
        chaos = isEnabled(prefs, CHAOS),
        kernel = isEnabled(prefs, CHAOS_KERNEL),
    )

    // ---------- чтение/запись (lab-ключи лаборатории, D-5/3fix2) ----------

    /** ЭФФЕКТИВНОЕ состояние: тумблер + выполненная зависимость. */
    fun isEnabled(prefs: SharedPreferences, option: Option): Boolean {
        if (!prefs.getBoolean(option.prefKey, option.defaultValue)) return false
        val dep = option.dependsOn?.let { find(it) } ?: return true
        return isEnabled(prefs, dep)
    }

    /** Запись тумблера в lab-ключ лаборатории (глобальные ключи не затрагиваются). */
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
     * ЭФФЕКТИВНО включённой несовместимой опции — OFF в СВОЙ lab-ключ + toast
     * «Опция „X“ несовместима со стратегией Y — отключена»; прогон
     * продолжается. D-5/3fix2: глобальные ключи НЕ пишутся — прогон
     * лаборатории больше не меняет настройки рабочего движка.
     * @return число отщёлкнутых опций.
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

    /**
     * D-5/3fix3: P10-fallback ЛАБОРАТОРИИ — тот же контур, что у рабочего
     * старта (ServiceManager.startSession): если старт движка с
     * kernel-флагами джиттера не прошёл («ядро не поддерживает»), одна
     * повторная попытка идёт БЕЗ флагов, а lab-ключ джиттера выключается
     * сам (следующие стратегии прогона собираются уже без флагов —
     * [effective] перечитывается на каждой) + toast. Глобальные ключи
     * «Настроек» не затрагиваются (принцип D-5/3fix2).
     */
    fun disableKernelJitter(context: Context) {
        setEnabled(context.getPreferences(), CHAOS_KERNEL, false)
        Toast.makeText(context, R.string.exp_kernel_unsupported, Toast.LENGTH_LONG).show()
    }
}
