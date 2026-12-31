package io.github.romanvht.byedpi.generator.cache

import android.content.Context
import android.os.Build
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.provider.Settings
import android.telephony.TelephonyManager
import io.github.romanvht.byedpi.utility.NetworkProfiles
import java.security.MessageDigest
import java.util.Locale

/**
 * networkFingerprint генератора — отпечаток СЕТИ для кэша стратегий
 * (master-promt_v2 «АРХИТЕКТУРА» §4, нюансы_v2.md п. 11).
 *
 * НАЗНАЧЕНИЕ: кэш Шага 4 различает «та же сеть / другая сеть»: повторный
 * запуск генератора на той же сети переиспользует оценки X2 (§9 — «повтор
 * с тем же fingerprint не переоценивает fitness > 0.3»), смена сети
 * инвалидирует слабые записи (fitness < 0.3 → stale).
 *
 * СОСТАВ (полный список — фиксация по п. 11; хэшируется каноническая
 * строка из пяти частей, см. [canonical]):
 * 1. маркер версии схемы — "v1" (смена состава компонентов = смена
 *    отпечатков у всех пользователей; осознанно, см. KDoc [canonical]);
 * 2. тип сети по ConnectivityManager: "wifi" / "cellular" / "ethernet" /
 *    "unknown" (прочие транспорты); VPN-транспорт прозрачно разрешается
 *    в подлежащую сеть (генератор работает ПОВЕРХ туннеля — без этого
 *    отпечаток всегда был бы «vpn» и кэш не различал бы сети);
 * 3. SSID — ТОЛЬКО при разрешении «Рядом с устройствами»
 *    (NEARBY_WIFI_DEVICES, переиспользован [NetworkProfiles.currentSsid] —
 *    согласование с существующей идентификацией сетей, п. 11); без
 *    разрешения / не Wi-Fi / недоступен — "unknown" (НЕ геолокация:
 *    neverForLocation, как в P15);
 * 4. имя частного DNS (Settings.Global private_dns_specifier при
 *    private_dns_mode == "hostname"), иначе пустая строка — приватный DNS
 *    влияет на исход X2 (резолв доменов), его смена — законный повод
 *    переоценить стратегии;
 * 5. ASN/гео-диапазон по IP (БЕЗ GPS): практические on-device прокси —
 *    для cellular код оператора MCC+MNC ([TelephonyManager.getNetworkOperator],
 *    разрешений не требует) — ближайший стабильный аналог ASN/гео; для
 *    wifi/ethernet — диапазон подсети «gateway/prefix» из DhcpInfo.
 *    Внешних ASN-баз НЕ подключаем: сетевой запрос из отпечатка —
 *    лишний трафик и утечка IP третьей стороне.
 *
 * ПРИВАТНОСТЬ (п. 11, §9): НЕ включаются IMEI, MAC, точные координаты,
 * модель устройства; в записи кэша хранится ТОЛЬКО хэш (sha256 канонической
 * строки), компоненты наружу не пишутся и в логи не попадают.
 *
 * ОГРАНИЧЕНИЯ (документируются осознанно): без NEARBY-разрешения две
 * разные Wi-Fi-сети с одинаковой подсетью (типовая 192.168.1.0/24) дают
 * один отпечаток — тот же известный риск, что у отпечатков P15
 * (NetworkProfiles.fingerprint, §3.1); на cellular подсеть НЕ хэшируется
 * (меняется от вышки к вышке) — оператор стабилен.
 *
 * Хэш — ОТДЕЛЬНЫЙ от ключа профилей сетей (NetworkId «net:шлюз/префикс:dns»):
 * строже по составу (тип сети + SSID/DNS/ASN) и другой формат; НЕ смешивать.
 */
object NetworkFingerprint {

    /** Маркер версии схемы состава компонентов (часть канонической строки). */
    private const val SCHEMA = "v1"

    /**
     * Отпечаток ТЕКУЩЕЙ сети устройства, 64 hex-символа sha256.
     * Никогда не бросает: любой недоступный компонент деградирует к
     * "unknown"/пустой строке (см. KDoc класса) — отпечаток всё равно
     * стабилен для «сеть не определить».
     */
    fun current(context: Context): String {
        val app = context.applicationContext
        return hash(
            type = networkType(app),
            ssid = ssid(app),
            privateDns = privateDnsName(app),
            ipRange = asnOrIpRange(app),
        )
    }

    // ------------------------------------------------------ канонизация

    /**
     * Каноническая строка компонентов. Разделитель «|», порядок фиксирован:
     * schema|type|ssid|privateDns|ipRange. Компоненты не экранируются —
     * их алфавиты не содержат «|» (SSID с «|» вычищается, см. [ssid]).
     */
    internal fun canonical(type: String, ssid: String, privateDns: String, ipRange: String): String =
        "$SCHEMA|$type|$ssid|$privateDns|$ipRange"

    /**
     * sha256 канонической строки, 64 hex-символа нижним регистром.
     * Чистая JVM-функция (MessageDigest) — покрыта юнит-тестами.
     */
    internal fun hash(type: String, ssid: String, privateDns: String, ipRange: String): String =
        sha256Hex(canonical(type, ssid, privateDns, ipRange))

    internal fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.US, "%02x", it) }

    // ---------------------------------------------- компоненты (Android)

    /**
     * Тип сети по активному Network; VPN-транспорт разрешается в
     * подлежащую сеть (первая не-VPN с INTERNET). Недоступно → "unknown".
     */
    @Suppress("DEPRECATION") // allNetworks (проще: API 24+, совместимо с minSdk)
    private fun networkType(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "unknown"
            // P6 (этап 13): activeNetwork — API 23; на API 21–22 (minSdk 21)
            // идём сразу в резервный путь по allNetworks (API 21+) — без
            // NoSuchMethodError на Android 5.x.
            val caps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            } else {
                null
            }
            val resolved = if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                // Мы — VPN-приложение: свой туннель процесс НЕ видит (self-exclude),
                // но чужой/другой VPN прозрачен. Ищем подлежащую сеть с INTERNET.
                cm.allNetworks.asSequence()
                    .mapNotNull { cm.getNetworkCapabilities(it) }
                    .firstOrNull { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            } else caps
            when {
                resolved == null -> "unknown"
                resolved.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                resolved.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                resolved.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "unknown"
            }
        } catch (e: Throwable) {
            // Throwable (а не Exception): OEM-прошивки могут отдать
            // NoSuchMethodError/LinkageError — отпечаток не должен ронять
            // генератор (P6); корутин тут нет — CancellationException не
            // прилетает.
            "unknown"
        }
    }

    /**
     * SSID только при NEARBY-разрешении (Android 13+, «Рядом с устройствами»)
     * — через существующий API профилей сетей (п. 11: согласование);
     * иначе "unknown" (в т.ч. cellular — у неё SSID нет по определению).
     * Символ «|» вычищается (алфавит канонической строки).
     */
    private fun ssid(context: Context): String = try {
        NetworkProfiles.currentSsid(context)
            ?.replace("|", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"
    } catch (_: Throwable) {
        "unknown"
    }

    /**
     * Имя частного DNS (private_dns_specifier) при режиме "hostname";
     * иначе пустая строка. Настройка читается без разрешений.
     */
    private fun privateDnsName(context: Context): String = try {
        val cr = context.contentResolver
        val mode = Settings.Global.getString(cr, "private_dns_mode")
        if (mode == "hostname") {
            Settings.Global.getString(cr, "private_dns_specifier")
                ?.trim()?.takeIf { it.isNotEmpty() } ?: ""
        } else ""
    } catch (_: Throwable) {
        ""
    }

    /**
     * ASN/гео-диапазон по IP без GPS (см. KDoc класса): cellular —
     * MCC+MNC оператора; wifi/ethernet — «gateway/prefix» подсети.
     * Не определить → пустая строка.
     */
    private fun asnOrIpRange(context: Context): String = try {
        when (networkType(context)) {
            "cellular" -> {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                tm?.networkOperator?.takeIf { it.isNotEmpty() } ?: ""
            }
            "wifi", "ethernet" -> subnetRange(context)
            else -> ""
        }
    } catch (_: Exception) {
        ""
    }

    /**
     * Диапазон подсети из DhcpInfo: «192.168.1.0/24»; недоступно — "".
     * WifiManager берётся с applicationContext (без утечки на API < N).
     */
    @Suppress("DEPRECATION") // dhcpInfo — та же конвенция, что в NetworkProfiles (P15)
    private fun subnetRange(context: Context): String {
        return try {
            @Suppress("DEPRECATION")
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return ""
            @Suppress("DEPRECATION")
            val dhcp = wifi.dhcpInfo ?: return ""
            if (dhcp.gateway == 0 && dhcp.ipAddress == 0) return ""
            val prefix = if (dhcp.netmask != 0) Integer.bitCount(dhcp.netmask) else return ""
            // адрес сети: anchor & маска из длины префикса (канонизирует хост-часть)
            val mask = if (prefix == 0) 0 else -(1 shl (32 - prefix))
            val anchor = if (dhcp.gateway != 0) dhcp.gateway else dhcp.ipAddress
            "${intToIp(anchor and mask)}/$prefix"
        } catch (_: Throwable) {
            ""
        }
    }

    /** DhcpInfo хранит адреса LSB-first (та же конверсия, что в P15). */
    private fun intToIp(value: Int): String = String.format(
        Locale.US, "%d.%d.%d.%d",
        value and 0xFF, value shr 8 and 0xFF, value shr 16 and 0xFF, value shr 24 and 0xFF,
    )
}
