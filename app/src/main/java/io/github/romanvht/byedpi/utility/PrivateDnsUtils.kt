package io.github.romanvht.byedpi.utility

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.PrivateDnsState

object PrivateDnsUtils {
    private const val TAG = "PrivateDnsUtils"

    // D-4/3 (план §5): скрытые константы Settings.Global (API P+)
    private const val SETTING_MODE = "private_dns_mode"
    private const val SETTING_SPECIFIER = "private_dns_specifier"

    fun getState(context: Context): PrivateDnsState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return PrivateDnsState.Unsupported

        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork ?: return PrivateDnsState.Unknown
            val properties = manager.getLinkProperties(network) ?: return PrivateDnsState.Unknown
            val hostname = properties.privateDnsServerName
            if (hostname.isNullOrBlank()) PrivateDnsState.Inactive
            else PrivateDnsState.Configured(hostname)
        } catch (e: SecurityException) {
            Log.w(TAG, "Failed to read private DNS state", e)
            PrivateDnsState.Unknown
        }
    }

    /**
     * D-4/3 (план §5): ПОЛНЫЙ режим системного Частного DNS —
     * off / opportunistic / secure:<specifier>. Режим читается из
     * Settings.Global (private_dns_mode); отсутствующее значение —
     * системное поведение Android P+ — opportunistic; specifier
     * (hostname строгого режима) — из private_dns_specifier с fallback
     * на LinkProperties. До Android P — unsupported. Падений не бросает.
     */
    fun describeFull(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return "unsupported"
        return try {
            val resolver = context.contentResolver
            val mode = Settings.Global.getString(resolver, SETTING_MODE)
            val specifier = Settings.Global.getString(resolver, SETTING_SPECIFIER)
            when (mode) {
                "hostname" -> {
                    val host = specifier?.takeIf { it.isNotBlank() }
                        ?: (getState(context) as? PrivateDnsState.Configured)?.hostname
                    if (host.isNullOrBlank()) "secure" else "secure:$host"
                }
                "auto" -> "opportunistic"
                "off" -> "off"
                // режим не задан — системное поведение (opportunistic);
                // строгий хост из LinkProperties имеет приоритет
                else -> when (val state = getState(context)) {
                    is PrivateDnsState.Configured -> "secure:${state.hostname}"
                    else -> "opportunistic"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read private DNS mode", e)
            "unknown"
        }
    }

    fun openSettings(context: Context) {
        Toast.makeText(context, R.string.private_dns_settings_message, Toast.LENGTH_LONG).show()

        for (action in listOf(Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                context.startActivity(Intent(action))
                return
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "Settings activity not found: $action", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Settings activity not accessible: $action", e)
            }
        }

        Toast.makeText(context, R.string.private_dns_settings_unavailable, Toast.LENGTH_LONG).show()
    }
}
