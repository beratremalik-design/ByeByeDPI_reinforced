package io.github.romanvht.byedpi.utility

import android.content.Context
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.StrategyCodes

/**
 * D-3: единое отображение АКТИВНОЙ стратегии — «источник правды» для всех
 * экранов (главное окно, настройки, редактор команд, профили сетей).
 *
 * Проблема, которую решает: строки `byedpi_cmd_args` показывались в разных
 * местах по-разному (код пака A2, сырая строка, имя из истории) — складывалось
 * впечатление, что «в разных окнах применяются разные стратегии».
 *
 * Единое правило ([labelFor]):
 *  - строка совпадает со стратегией СТАНДАРТНОГО пака S → «Стандартный
 *    список: №N»;
 *  - строка совпадает со стратегией ПРЕЖНЕГО пака 30 → код A1..C10
 *    (старые подборы/профили — «как есть», D-3 решение пользователя);
 *  - остальное → «Свой список: <строка>» (осознанный ввод пользователя).
 *
 * Сами строки args во всех экранах ОДНИ И ТЕ ЖЕ (byedpi_cmd_args) —
 * функция меняет только их отображение.
 */
object StrategyDisplay {

    /** Активная стратегия сейчас (byedpi_cmd_args) — для главного окна. */
    fun label(context: Context): String {
        val prefs = context.getPreferences()
        return labelFor(
            context,
            prefs.getCmdArgs(),
            prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru"),
        )
    }

    /**
     * Единая метка для строки аргументов.
     * @param args строка аргументов (byedpi_cmd_args или кандидаты)
     */
    fun labelFor(context: Context, args: String, sni: String? = null): String {
        if (args.isBlank()) return ""
        val stdIndex = StrategyCodes.indexForCommand(args, sni)
        if (stdIndex != null) {
            return context.getString(R.string.strategy_label_standard, stdIndex + 1)
        }
        val legacyIndex = StrategyCodes.legacyIndexForCommand(args, sni)
        if (legacyIndex != null) {
            // Строка прежнего пака 30: короткий код A1..C10 без префикса —
            // старые подборы/профили показываются «как есть» (D-3).
            return StrategyCodes.legacyCodeFor(legacyIndex)
        }
        return context.getString(R.string.strategy_label_own, args)
    }
}
