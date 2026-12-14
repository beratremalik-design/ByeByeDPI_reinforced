package io.github.romanvht.byedpi.utility

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.LegacyStrategyPack
import io.github.romanvht.byedpi.data.Mode

/**
 * Стратегия по умолчанию. U8: дефолт оригинального приложения
 * (-o1 -a1 -r-5+se) заменён первой стратегией пака (A1) — на главном
 * окне свежей установки больше не показывается «старая» строка.
 * Публична для AutopilotManager (D2).
 *
 * D-3: дефолт — первая стратегия СТАНДАРТНОГО пака S; прежний дефолт
 * (первая строка пака 30, A1) — [LEGACY_DEFAULT_CMD_ARGS] — признаётся
 * «машинной» строкой в проверках владения (тихая миграция установок,
 * обновившихся с пака 30: победитель нового прогона заменяет её молча).
 */
val DEFAULT_CMD_ARGS: String = DefaultStrategyPack.PACK.first()

/** D-3: прежняя стратегия по умолчанию (первая строка пака 30, A1). */
val LEGACY_DEFAULT_CMD_ARGS: String = LegacyStrategyPack.PACK.first()

val PreferenceFragmentCompat.sharedPreferences
    get() = preferenceScreen.sharedPreferences

fun Context.getPreferences(): SharedPreferences =
    PreferenceManager.getDefaultSharedPreferences(this)

fun SharedPreferences.getIntStringNotNull(key: String, defValue: Int): Int =
    getString(key, defValue.toString())?.toIntOrNull() ?: defValue

fun SharedPreferences.getLongStringNotNull(key: String, defValue: Long): Long =
    getString(key, defValue.toString())?.toLongOrNull() ?: defValue

fun SharedPreferences.getStringNotNull(key: String, defValue: String): String =
    getString(key, defValue) ?: defValue

fun SharedPreferences.mode(): Mode =
    Mode.fromString(getStringNotNull("byedpi_mode", "vpn"))

fun <T : Preference> PreferenceFragmentCompat.findPreferenceNotNull(key: CharSequence): T =
    findPreference(key) ?: throw IllegalStateException("Preference $key not found")

fun SharedPreferences.getSelectedApps(): List<String> {
    return getStringSet("selected_apps", emptySet())?.toList() ?: emptyList()
}

fun SharedPreferences.getCmdEnable(): Boolean {
    return getBoolean("byedpi_enable_cmd_settings", true)
}

fun SharedPreferences.getCmdArgs(): String {
    return getStringNotNull("byedpi_cmd_args", DEFAULT_CMD_ARGS)
}

fun SharedPreferences.checkIpAndPortInCmd(): Pair<String?, String?> {
    if (!getCmdEnable()) return Pair(null, null)
    return shellSplit(getCmdArgs()).checkIpAndPortInArgs()
}

fun List<String>.checkIpAndPortInArgs(): Pair<String?, String?> {
    val flags = setOf(
        "--daemon", "--no-domain", "--no-ipv6", "--no-udp", "--help", "--version",
        "--transparent", "--tfo", "--md5sig", "--wait-send", "--drop-sack",
        "--drop-quic",
    )
    var host: String? = null
    var port: String? = null
    var index = 0
    while (index < size) {
        val arg = this[index++]
        if (arg == "--") break
        if (arg.startsWith("--")) {
            val key = arg.substringBefore('=')
            if (flags.any { it.startsWith(key) }) continue
            val value = if ('=' in arg) arg.substringAfter('=') else getOrNull(index++)
            when (key) {
                "--ip" -> host = value
                "--po", "--por", "--port" -> port = value
            }
        } else if (arg.startsWith("-")) {
            for (position in 1 until arg.length) {
                val key = arg[position]
                if (key in "DNXUhvEFSZY") continue
                val value = arg.substring(position + 1).ifEmpty { getOrNull(index++) }
                when (key) {
                    'i' -> host = value
                    'p' -> port = value
                }
                break
            }
        }
    }
    return host to port
}


fun SharedPreferences.getProxyIpAndPort(): Pair<String, String> {
    val (cmdIp, cmdPort) = checkIpAndPortInCmd()

    val ip = cmdIp ?: getStringNotNull("byedpi_proxy_ip", "127.0.0.1")
    val port = cmdPort ?: getStringNotNull("byedpi_proxy_port", "1080")

    return Pair(ip, port)
}
