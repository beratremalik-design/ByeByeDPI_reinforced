package io.github.romanvht.byedpi.utility

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.data.StrategyResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P15 (план развития v7.1 §2.1): профили сетей.
 *
 * Знание о сети хранится ПРИ СЕТИ: сети несравнимы (Спирмен ≈ 0 между
 * сетями, 02.12), правила ТСПУ меняются per-узел и per-день — база
 * автоподбора обязана жить при сети.
 *
 * Хранение: filesDir/network_profiles.json — ключ профиля = SSID Wi-Fi
 * (Android 13+, «Рядом с устройствами») или отпечаток сети «net:…»
 * (Android 9–12), или [DEFAULT_SSID] — профиль «по умолчанию» для сетей,
 * где идентификатор недоступен. Профиль = стратегия (код A1..C10 или своя
 * строка), пул ротации, тумблеры (Рандомизация, Джиттер ядра, DoH +
 * эндпоинт, DNS приложения), дата/баллы последнего автоподбора,
 * threshold_avg + поля формата v2 (§3.2): id_method, net_name, dns_system,
 * rtt_baseline.
 *
 * Запись: по завершении автоподбора ([AutopilotManager.onTestRunCompleted] —
 * D-2: любого полного прогона, пака или своего списка) результат
 * автоматически сохраняется в профиль текущей сети; повторный подбор
 * перезаписывает. Одиночный X2-эталон — контроль здоровья, НЕ подбор:
 * профиль не пишет (данные §4 плана — протокол эксперимента).
 *
 * Чтение: на старте движка ([AutopilotManager.beforeEngineStart]) — профиль
 * текущего идентификатора (или дефолт) подставляет сохранённую стратегию и
 * тумблеры. Приоритеты (правило W4/спека §2.1; D4fix/1 — решения
 * пользователя по приёмке D-4):
 * 1) «своя» стратегия ЭТОЙ сети (ручной выбор/редактор, применённые здесь)
 *    — не заменяется ни профилем, ни ротацией до смены сети;
 * 2) стратегия, записанная ДРУГОЙ сетью, — заменяется профилем этой сети:
 *    «профиль следует за сетью» (переключение Wi-Fi всегда загружает
 *    профиль сети, в которую пришли);
 * 3) профиль сети — приоритет над ротацией пака (W-R7), НО профиль не
 *    глушит ротацию: если включена ротация и в пуле профиля больше одной
 *    стратегии, на стартах движка применяется очередная стратегия пула
 *    (пул зафиксирован при записи профиля: балл >= max−1 — решение
 *    пользователя: «пусть применяются разные стратегии и ротация работает»);
 * 4) ротация W4 — прежнее поведение для сетей без профиля.
 *
 * D-2 (план v7.2 §3): идентификация БЕЗ геолокации — ACCESS_FINE_LOCATION
 * убран из манифеста и не запрашивается НИКОГДА.
 * - Android 13+: настоящий SSID по разрешению «Рядом с устройствами»
 *   (NEARBY_WIFI_DEVICES с neverForLocation);
 * - Android 9–12 (или без Nearby): SSID недоступен принципиально — сеть
 *   определяется отпечатком (шлюз/подсеть/DNS из DhcpInfo, без разрешений)
 *   с ручным именем ([setNetworkName]); риск одинаковых роутеров
 *   документируется в UI;
 * - сеть не определена — профиль «по умолчанию».
 * Идентификатор записывается при КАЖДОМ старте движка и при смене Wi-Fi
 * ([recordCurrentNetwork]) — правило «никогда не ждать зря» (§3.2).
 *
 * Пак 30 / эталонный X2 / applicationId / версия не трогаются: профили
 * пишут и читают только обычные пользовательские prefs (byedpi_cmd_args
 * и тумблеры), диагностические прогоны идут мимо профилей (эталонные).
 */
object NetworkProfiles {
    private const val TAG = "NetworkProfiles"
    private const val FILE_NAME = "network_profiles.json"

    /** Маркер «стратегия применена профилем сети» (аналог KEY_APPLIED ротации). */
    const val KEY_APPLIED = "byedpi_profile_applied_args"

    /**
     * D4fix/1: владелец активной строки args — ключ сети, в которой она была
     * установлена (профиль/автоподбор/ручной выбор). Пусто — владелец
     * неизвестен (установки до обновления): такая строка считается строкой
     * своей сети и профилем не заменяется до следующей записи владельца.
     */
    const val KEY_ARGS_OWNER_NET = "byedpi_args_owner_net"

    /** Момент последнего применения профиля (epoch ms) — баннер в главном окне. */
    const val KEY_NOTICE_AT = "byedpi_profile_notice_at"
    const val KEY_NOTICE_SSID = "byedpi_profile_notice_ssid"

    /** Сколько секунд показывать баннер «Профиль сети применён». */
    const val NOTICE_TTL_MS = 8_000L

    /** Ключ профиля «по умолчанию» — сеть не определена. */
    const val DEFAULT_SSID = ""

    /** D-2: метод идентификации — настоящий SSID по «Рядом с устройствами» (13+). */
    const val METHOD_NEARBY = "nearby"

    /** D-2: метод идентификации — отпечаток сети (шлюз/подсеть/DNS), без разрешений. */
    const val METHOD_FINGERPRINT = "fingerprint"

    /** D-2: сеть не определена (нет Wi-Fi/отпечатка) — ключ «default». */
    const val METHOD_DEFAULT = "default"

    /** Префикс ключа-отпечатка сети. */
    private const val FINGERPRINT_PREFIX = "net:"

    // D-2 (§3.2): последний записанный идентификатор сети (каждый старт
    // движка и смена Wi-Fi) — для смены Wi-Fi в UI и лога.
    private const val KEY_LAST_NET_KEY = "byedpi_last_net_key"
    private const val KEY_LAST_NET_METHOD = "byedpi_last_net_method"
    private const val KEY_LAST_NET_AT = "byedpi_last_net_at"

    // D-2 (§3.1): ручные имена сетей-отпечатков (JSON map ключ→имя).
    private const val KEY_NET_NAMES = "byedpi_net_names"

    /**
     * Порог «профиль устарел» (P16): проба 4 доменов пересчитывается к
     * шкале 27 и сравнивается с threshold_avg − 1 (план §2.2).
     */
    const val STALE_MARGIN = 1.0

    data class Profile(
        /** Код пака (A1..C10) или своя строка пользователя. */
        val strategy: String = "",
        /** true — в [strategy] своя строка пользователя, не код пака. */
        val strategy_custom: Boolean = false,
        /** Пул ротации W4 на момент записи — коды пака. */
        val pool: List<String> = emptyList(),
        val chaos: Boolean = false,
        val kernel_jitter: Boolean = false,
        val doh: Boolean = false,
        val doh_endpoint: String = DnsOverHttps.ENDPOINT_DEFAULT,
        val dns: String = "1.1.1.1",
        /** ISO-дата последнего автоподбора (yyyy-MM-dd'T'HH:mm). */
        val last_autotune: String = "",
        /** Средний балл последнего автоподбора (шкала чек-листа, напр. 25.63). */
        val last_avg: Double = 0.0,
        /** Проходы youtubei последнего автоподбора, «N/M». */
        val last_youtubei: String = "",
        /** Баллы последнего автоподбора: код → балл. */
        val scores_by_strategy: Map<String, Int> = emptyMap(),
        /**
         * D1 (план 2027-01-01 §4.1): баллы последнего прогона — ТОЧНЫЙ
         * текст записи «Своего списка» (включая {sni}, как хранится в
         * [OwnList]) → балл. Пишется прогоном своего списка
         * ([writeFromUserRun]) и автоподбором пака ([writeFromAutotune] —
         * только для записей, чьи раскрытые тексты совпали со
         * стратегиями пака). Старые профили без поля читаются как пустая
         * карта — отображение тогда идёт по legacy «cN» ([ownListScores]).
         */
        val scores_by_text: Map<String, Int> = emptyMap(),
        /**
         * D-5/1 (план v7.3 §3): totalRequests ТОГО ЖЕ прогона, из которого
         * записан [scores_by_strategy] (знаменатель оценки «X/Y» в
         * Стандартном списке; sites.size × requestsCount). 0 — данных нет
         * (профиль старой версии — знаменатель берётся из текущего
         * чек-листа).
         */
        val total_requests: Int = 0,
        /** Порог P16 «профиль устарел»: last_avg − 0.5. */
        val threshold_avg: Double = 0.0,
        /** ISO-дата последней записи профиля (любой источник). */
        val saved_at: String = "",
        /** D-2 формат v2 (§3.2): как сеть была идентифицирована (nearby/fingerprint/default). */
        val id_method: String = "",
        /** D-2 формат v2 (§3.2): отображаемое имя сети (SSID или ручное имя отпечатка). */
        val net_name: String = "",
        /** D-2 формат v2 (§5 лёгкая часть): системный Частный DNS + DNS приложения. */
        val dns_system: String = "",
        /** D-2 формат v2 (§4): RTT-база здоровья (мс) — пишется после автоподбора (D-4). */
        val rtt_baseline: Double = 0.0,
        /**
         * D-4 (§4.1): cache-узлы googlevideo для пробы «Здоровья v2» —
         * прошедшие у ПОБЕДИТЕЛЯ последнего автоподбора (до 2, порядок
         * чек-листа). Без профиля проба берёт фиксированную пару
         * o8ge + n8v6 (решение пользователя 2026-12-16).
         */
        val probe_cache: List<String> = emptyList(),
        /**
         * D-4/3 (план §5): фейк-SNI стратегии профиля — значение -n «как
         * есть» / «pool» (пусто — флага -n нет).
         */
        val fake_sni: String = "",
    )

    private val gson = Gson()
    private val mapType = object : TypeToken<MutableMap<String, Profile>>() {}.type
    private val namesType = object : TypeToken<Map<String, String>>() {}.type

    // ---------------- применение ----------------

    /**
     * D-2 (§3): идентификатор сети БЕЗ геолокации.
     * [key] — ключ профиля (SSID или отпечаток «net:…»); [method] —
     * nearby/fingerprint; [name] — отображаемое имя (SSID или ручное имя
     * отпечатка, если задано).
     */
    data class NetworkId(val key: String, val method: String, val name: String?)

    // ---------------- идентификация сети (D-2 §3) ----------------

    /**
     * Идентификатор текущей сети БЕЗ геолокации (план v7.2 §3):
     * Android 13+ — настоящий SSID по разрешению «Рядом с устройствами»
     * (NEARBY_WIFI_DEVICES, neverForLocation — геолокация не запрашивается
     * и не читается НИКОГДА); Android 9–12 (или без Nearby) — отпечаток
     * сети по DhcpInfo (шлюз/подсеть/DNS) без каких-либо разрешений.
     * null — Wi-Fi нет (мобильный трафик) или отпечаток не определить:
     * caller использует ключ «по умолчанию». Падений не бросает.
     */
    fun currentNetworkId(context: Context): NetworkId? {
        val app = context.applicationContext
        if (hasNearbyPermission(app)) {
            ssidViaNearby(app)?.let { return NetworkId(it, METHOD_NEARBY, it) }
        }
        return fingerprint(app)?.let { NetworkId(it, METHOD_FINGERPRINT, networkName(app, it)) }
    }

    /** Разрешение «Рядом с устройствами» выдано (Android 13+). */
    fun hasNearbyPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.NEARBY_WIFI_DEVICES
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * SSID, если сеть определена по «Рядом с устройствами» (Android 13+);
     * иначе null. Совместимость с P15-вызовами; новый код —
     * [currentNetworkId]. Падений не бросает.
     */
    fun currentSsid(context: Context): String? =
        currentNetworkId(context)?.takeIf { it.method == METHOD_NEARBY }?.key

    private fun ssidViaNearby(context: Context): String? {
        return try {
            @Suppress("DEPRECATION")
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val raw = wifi?.connectionInfo?.ssid ?: return null
            val cleaned = raw.trim().removeSurrounding("\"")
            if (cleaned.isEmpty() || cleaned == "<unknown ssid>" ||
                cleaned.startsWith("<") || cleaned == "0x"
            ) null else cleaned
        } catch (e: Exception) {
            Log.w(TAG, "SSID unavailable (nearby)", e)
            null
        }
    }

    /**
     * Отпечаток сети БЕЗ разрешений (Android 9–12 / fallback 13+):
     * WifiManager.getDhcpInfo() — шлюз, префикс подсети, DNS-серверы.
     * Ключ вида «net:<шлюз>/<префикс>:<dns1>:<dns2>». Известный риск
     * (документируется в UI): два роутера с одинаковыми настройками дают
     * одинаковый отпечаток — лечится ручным именем ([setNetworkName])
     * и перезаписью профиля.
     */
    private fun fingerprint(context: Context): String? {
        return try {
            @Suppress("DEPRECATION")
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val dhcp = wifi?.dhcpInfo ?: return null
            if (dhcp.gateway == 0 && dhcp.ipAddress == 0) return null
            val anchor = if (dhcp.gateway != 0) dhcp.gateway else dhcp.ipAddress
            val prefix = if (dhcp.netmask != 0) Integer.bitCount(dhcp.netmask).toString() else "-"
            val dns = listOf(dhcp.dns1, dhcp.dns2)
                .filter { it != 0 }
                .joinToString(":") { intToIp(it) }
            if (dns.isEmpty()) null
            else "$FINGERPRINT_PREFIX${intToIp(anchor)}/$prefix:$dns"
        } catch (e: Exception) {
            Log.w(TAG, "Network fingerprint failed", e)
            null
        }
    }

    /** DhcpInfo хранит адреса LSB-first: первый октет — младший байт. */
    private fun intToIp(value: Int): String = String.format(
        Locale.US, "%d.%d.%d.%d",
        value and 0xFF, value shr 8 and 0xFF, value shr 16 and 0xFF, value shr 24 and 0xFF,
    )

    // ---------------- ручные имена сетей (D-2 §3.1) ----------------

    private fun loadNames(prefs: android.content.SharedPreferences): Map<String, String> = try {
        prefs.getString(KEY_NET_NAMES, null)
            ?.let { gson.fromJson<Map<String, String>>(it, namesType) } ?: emptyMap()
    } catch (_: Exception) {
        emptyMap()
    }

    /** Ручное имя сети-отпечатка (null — не задано; SSID имена не требуют). */
    fun networkName(context: Context, key: String): String? =
        loadNames(context.getPreferences())[key]?.takeIf { it.isNotBlank() }

    /**
     * Сохранение/снятие ручного имени (пустая строка снимает). Если профиль
     * ключа существует — синхронизирует поле net_name (формат v2, §3.2).
     */
    fun setNetworkName(context: Context, key: String, name: String) {
        try {
            val prefs = context.getPreferences()
            val names = loadNames(prefs).toMutableMap()
            if (name.isBlank()) names.remove(key) else names[key] = name
            prefs.edit { putString(KEY_NET_NAMES, gson.toJson(names)) }
            val profiles = loadAll(context)
            val profile = profiles[key]
            if (profile != null && profile.net_name != name) {
                profiles[key] = profile.copy(net_name = name)
                saveAll(context, profiles)
            }
            Log.i(TAG, "Network name set: key='${key.take(6)}…' -> ${name.ifBlank { "(снято)" }}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set network name", e)
        }
    }

    // ---------------- хранение ----------------

    fun loadAll(context: Context): MutableMap<String, Profile> {
        return try {
            AtomicFile(File(context.filesDir, FILE_NAME)).openRead().bufferedReader().use {
                gson.fromJson<MutableMap<String, Profile>>(it.readText(), mapType)
            } ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun saveAll(context: Context, profiles: Map<String, Profile>) {
        try {
            val file = AtomicFile(File(context.filesDir, FILE_NAME))
            val out = file.startWrite()
            try {
                out.write(gson.toJson(profiles).toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save network profiles", e)
        }
    }

    /** Имя профиля для UI: ручное имя, имя из профиля, SSID или «по умолчанию». */
    fun displayName(context: Context, ssid: String): String {
        if (ssid == DEFAULT_SSID) return context.getString(R.string.np_default_profile)
        // Отпечаток без имени показывается сырым ключом — рекомендуется
        // назвать сеть (риск одинаковых роутеров, §3.1).
        networkName(context, ssid)?.let { return it }
        loadAll(context)[ssid]?.net_name?.takeIf { it.isNotBlank() }?.let { return it }
        return ssid
    }

    /**
     * Краткое описание текущего состояния для строки настроек
     * («Профили сетей»): сеть + профиль, если есть.
     */
    fun describeCurrent(context: Context): String {
        val net = currentNetworkId(context)
        val profiles = loadAll(context)
        val key = net?.key ?: DEFAULT_SSID
        val profile = profiles[key]
        val network = when (net?.method) {
            METHOD_NEARBY -> context.getString(R.string.np_current_network, net.key)
            METHOD_FINGERPRINT -> context.getString(
                R.string.np_current_network, displayName(context, key))
            else -> context.getString(R.string.np_current_network_unknown)
        }
        return if (profile != null && profile.strategy.isNotBlank()) {
            val whenSaved = profile.last_autotune.ifBlank { profile.saved_at }
            context.getString(
                R.string.np_settings_summary_with, network,
                profile.strategy, whenSaved,
            )
        } else {
            context.getString(R.string.np_settings_summary_without, network)
        }
    }

    /**
     * D-2 (§3.2): идентификатор сети определяется и записывается при
     * КАЖДОМ старте движка ([AutopilotManager.beforeEngineStart], ДО
     * подбора/профиля/ротации) и при смене Wi-Fi — правило «никогда не
     * ждать зря»: пользователь не должен ждать скан, чтобы сеть
     * «определилась». Результат — для главного окна, диагностики и лога.
     */
    fun recordCurrentNetwork(context: Context) {
        try {
            val net = currentNetworkId(context)
            val prefs = context.getPreferences()
            prefs.edit {
                putString(KEY_LAST_NET_KEY, net?.key ?: DEFAULT_SSID)
                putString(KEY_LAST_NET_METHOD, net?.method ?: METHOD_DEFAULT)
                putLong(KEY_LAST_NET_AT, System.currentTimeMillis())
            }
            Log.i(TAG, "Network id recorded: method=${net?.method ?: METHOD_DEFAULT}, " +
                "net='${displayName(context, net?.key ?: DEFAULT_SSID)}'")
        } catch (e: Exception) {
            Log.w(TAG, "Network id recording failed", e)
        }
    }

    /** Ключ последней записи [recordCurrentNetwork] (для смены Wi-Fi в UI). */
    fun lastRecordedKey(context: Context): String =
        context.getPreferences().getString(KEY_LAST_NET_KEY, DEFAULT_SSID) ?: DEFAULT_SSID

    /** Ключ текущей сети или «по умолчанию» (для ручных операций записи). */
    fun currentNetworkKey(context: Context): String =
        currentNetworkId(context)?.key ?: DEFAULT_SSID

    /** Профиль ключа существует и содержит стратегию (для UI-логики). */
    fun hasProfile(context: Context, key: String): Boolean =
        loadAll(context)[key]?.strategy?.isNotBlank() == true

    /**
     * D-2 (§3.3): строка главного окна при запущенном движке —
     * «Подключено - профиль X» (профиль сети есть) или
     * «Подключено - профиль не создан». X — имя сети (SSID по Nearby или
     * ручное имя отпечатка; для сети без идентификатора — «по умолчанию»).
     * Тап по строке открывает «Профили сетей» (см. MainActivity).
     */
    fun mainWindowLine(context: Context): String {
        val net = currentNetworkId(context)
        val key = net?.key ?: DEFAULT_SSID
        val profile = loadAll(context)[key]
        return if (profile != null && profile.strategy.isNotBlank()) {
            val name = if (key == DEFAULT_SSID) context.getString(R.string.np_default_short)
            else displayName(context, key)
            context.getString(R.string.main_status_profile_applied, name)
        } else {
            context.getString(R.string.main_status_profile_none)
        }
    }

    /**
     * Строка окружения X2-отчёта («Диагностика»): метод идентификации сети
     * + наличие профиля. SSID и значение отпечатка НЕ печатаются —
     * приватность отчётов (решение пользователя 2026-11-27, U7).
     */
    fun describeNetworkForDiagnostics(context: Context): String {
        val net = currentNetworkId(context)
        val key = net?.key ?: DEFAULT_SSID
        val profilePresent = loadAll(context)[key]?.strategy?.isNotBlank() == true
        val method = net?.method ?: METHOD_DEFAULT
        return "$method, профиль: ${if (profilePresent) "есть" else "нет"}"
    }

    /**
     * D-2 (§5, лёгкая часть) → D-4/3 (полный объём): DNS-метка —
     * системный Частный DNS (полный режим: off/opportunistic/secure:host,
     * [PrivateDnsUtils.describeFull]) + DNS приложения. Печатается в
     * профилях, шапках X2-отчётов, экспорте и в состоянии автоподбора.
     */
    fun describeSystemDns(context: Context): String = try {
        val prefs = context.getPreferences()
        val app = prefs.getStringNotNull("dns_ip", "1.1.1.1")
        "private=${PrivateDnsUtils.describeFull(context)};app=$app"
    } catch (e: Exception) {
        ""
    }

    /**
     * D-4/3 (план §5): фейк-SNI стратегии — значение флага -n «как есть»
     * (кавычки снимаются; {sni} разрешается в SNI автотеста;
     * -n pool — пометка «pool»). Несколько -n — через запятую;
     * стратегия без -n — пустая строка.
     */
    fun fakeSniFor(command: String, prefs: android.content.SharedPreferences): String {
        if (command.isBlank()) return ""
        return try {
            val sniDefault = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
            val values = Regex("-n\\s+(\"[^\"]*\"|\\S+)").findAll(command)
                .map { it.groupValues[1].trim('"') }
                .map { value ->
                    when {
                        value == "{sni}" -> sniDefault
                        else -> value
                    }
                }
                .toList()
            when {
                values.isEmpty() -> ""
                values.all { it == "pool" } -> "pool"
                else -> values.distinct().joinToString(",")
            }
        } catch (e: Exception) {
            Log.w(TAG, "fake-SNI extraction failed", e)
            ""
        }
    }

    /**
     * D4fix/1: строка пула ротации профиля → команда движка. Коды паков
     * («№N» / A1..C10) — через [StrategyCodes.resolvePackCommand]; «cN» —
     * N-я строка СВОЕГО списка (так пишется пул прогона своего
     * списка — [writeFromUserRun]). null — код не разрешается: строка
     * пула пропускается.
     *
     * D-5/2: свой список читается из OwnList (включённые записи — тот же
     * порядок, что у прогона, записавшего cN; миграция со старого ключа
     * при первом чтении сохраняет порядок, поэтому профили до D-5/2
     * разрешаются как раньше). Выключенные/удалённые записи пула
     * разрешаться не должны — они исключены из прогона.
     */
    fun resolvePoolCommand(context: Context, code: String): String? {
        val trimmed = code.trim()
        if (trimmed.isBlank()) return null
        StrategyCodes.resolvePackCommand(trimmed)?.let { return it }
        if (trimmed.length >= 2 && trimmed[0] == 'c') {
            val number = trimmed.substring(1).toIntOrNull() ?: return null
            if (number >= 1) {
                val lines = OwnList.enabledCommands(context.getPreferences())
                return lines.getOrNull(number - 1)
            }
        }
        return null
    }

    // ---------------- запись ----------------

    /**
     * Снимок ТЕКУЩИХ настроек в профиль (кнопка «Перезаписать из текущих
     * настроек» / «Сохранить текущие настройки как профиль»). Стратегия
     * пака сохраняется кодом, своя строка — дословно (осознанный ввод,
     * U2). Метаданные автоподбора (дата/баллы) сохраняются прежние.
     */
    fun overwriteFromCurrent(context: Context, ssid: String) {
        val prefs = context.getPreferences()
        val profiles = loadAll(context)
        val keep = profiles[ssid]
        val cmd = prefs.getCmdArgs()
        val packIndex = StrategyCodes.indexForCommand(
            cmd, prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru"),
        )
        val now = nowIso()
        // D-2 (§3.2): поля формата v2. id_method описывает сеть ЭТОГО ключа:
        // для текущей сети — текущий метод, для другой — прежний (если был).
        val net = currentNetworkId(context)
        val isCurrentKey = (net?.key ?: DEFAULT_SSID) == ssid
        val pool = keep?.pool ?: emptyList()
        val state = AutopilotManager.getState(prefs)
        val poolFromState = AutopilotManager.rotationPool(state)
            .map { StrategyCodes.codeFor(it) }
        profiles[ssid] = Profile(
            strategy = packIndex?.let { StrategyCodes.codeFor(it) } ?: cmd,
            strategy_custom = packIndex == null,
            pool = if (packIndex != null && poolFromState.isNotEmpty()) poolFromState else pool,
            chaos = StrategyChaos.isEnabled(prefs),
            kernel_jitter = StrategyChaos.isKernelEnabled(prefs),
            doh = DnsOverHttps.isEnabled(prefs),
            doh_endpoint = DnsOverHttps.endpoint(prefs),
            dns = prefs.getStringNotNull("dns_ip", "1.1.1.1"),
            last_autotune = keep?.last_autotune ?: "",
            last_avg = keep?.last_avg ?: 0.0,
            last_youtubei = keep?.last_youtubei ?: "",
            scores_by_strategy = keep?.scores_by_strategy ?: emptyMap(),
            // D1: карта по точному тексту записи переносится как scores_by_strategy
            scores_by_text = keep?.scores_by_text ?: emptyMap(),
            threshold_avg = keep?.threshold_avg ?: 0.0,
            saved_at = now,
            id_method = if (isCurrentKey) net?.method ?: METHOD_DEFAULT
                else keep?.id_method ?: "",
            net_name = networkName(context, ssid) ?: keep?.net_name ?: "",
            dns_system = describeSystemDns(context),
            rtt_baseline = keep?.rtt_baseline ?: 0.0,
            probe_cache = keep?.probe_cache ?: emptyList(),
            fake_sni = fakeSniFor(cmd, prefs),
        )
        saveAll(context, profiles)
        Log.i(TAG, "Profile overwritten from current settings: net='${displayName(context, ssid)}'")
    }

    /**
     * D-4 (§4.2, решение пользователя 2026-12-16): RTT-база профиля —
     * медиана RTT пробы «Здоровья v2», снятой СРАЗУ после автоподбора
     * (движок ещё не включён — проба идёт на временном движке с уже
     * применённой стратегией-победителем). Неудачная проба (<= 0) базу
     * не затирает — до следующего автоподбора действует прежняя.
     */
    fun updateRttBaseline(context: Context, baselineMs: Long) {
        if (baselineMs <= 0) return
        try {
            val key = currentNetworkKey(context)
            val profiles = loadAll(context)
            val profile = profiles[key] ?: return
            profiles[key] = profile.copy(rtt_baseline = baselineMs.toDouble())
            saveAll(context, profiles)
            Log.i(TAG, "RTT baseline saved: net='${displayName(context, key)}' -> $baselineMs ms")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save RTT baseline", e)
        }
    }

    /**
     * D4fix/2 (решение пользователя по приёмке D-4): ручной выбор стратегии
     * (пикер главного окна) в сети с профилем, подтверждённый «Да» в
     * карточке главного окна — стратегия профиля заменяется выбранной,
     * тем самым профиль обновляется. Метаданные автоподбора (дата/баллы),
     * пул ротации и тумблеры профиля сохраняются прежними.
     */
    fun writeFromManualPick(context: Context, command: String) {
        if (command.isBlank()) return
        try {
            val key = currentNetworkKey(context)
            val profiles = loadAll(context)
            val profile = profiles[key] ?: return
            val prefs = context.getPreferences()
            val packIndex = StrategyCodes.indexForCommand(
                command, prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru"),
            )
            val strategy = packIndex?.let { StrategyCodes.codeFor(it) } ?: command
            profiles[key] = profile.copy(
                strategy = strategy,
                strategy_custom = packIndex == null,
                fake_sni = fakeSniFor(command, prefs),
                saved_at = nowIso(),
            )
            saveAll(context, profiles)
            Log.i(TAG, "Profile strategy updated manually: net='${displayName(context, key)}' " +
                "-> $strategy")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update profile from manual pick", e)
        }
    }

    /**
     * Запись профиля по завершении автоподбора пака (результат
     * сохраняется при сети; повторный подбор перезаписывает).
     *
     * @param bestIndex индекс лучшей стратегии пака (выбор сделан;
     *   прогоны без кандидата пишут снимок — [writeSnapshotFromCurrent])
     * @param poolIndices пул ротации W4 (индексы пака)
     * @param scores баллы всех стратегий последнего прогона
     * @param youtubeiPasses/Attempts проходы youtubei суммарно по прогону
     * @param totalRequests D-5/1: totalRequests прогона (знаменатель оценок)
     */
    fun writeFromAutotune(
        context: Context,
        bestIndex: Int,
        poolIndices: List<Int>,
        scores: List<Int>,
        youtubeiPasses: Int,
        youtubeiAttempts: Int,
        /** D-4: cache-узлы пробы здоровья — прошедшие у победителя (§4.1). */
        probeCache: List<String> = emptyList(),
        /** D-5/1: totalRequests прогона-победителя (0 — нет данных). */
        totalRequests: Int = 0,
    ) {
        if (bestIndex < 0 || bestIndex >= DefaultStrategyPack.PACK.size) return
        val prefs = context.getPreferences()
        val net = currentNetworkId(context)
        val ssid = net?.key ?: DEFAULT_SSID
        val profiles = loadAll(context)
        val validScores = scores.filter { it >= 0 }
        val avg = if (validScores.isEmpty()) 0.0
        else Math.round(validScores.average() * 100.0) / 100.0
        val now = nowIso()
        val existing = profiles[ssid]
        profiles[ssid] = Profile(
            strategy = StrategyCodes.codeFor(bestIndex),
            strategy_custom = false,
            pool = poolIndices.map { StrategyCodes.codeFor(it) },
            chaos = StrategyChaos.isEnabled(prefs),
            kernel_jitter = StrategyChaos.isKernelEnabled(prefs),
            doh = DnsOverHttps.isEnabled(prefs),
            doh_endpoint = DnsOverHttps.endpoint(prefs),
            dns = prefs.getStringNotNull("dns_ip", "1.1.1.1"),
            last_autotune = now,
            last_avg = avg,
            last_youtubei = "$youtubeiPasses/$youtubeiAttempts",
            scores_by_strategy = scores.withIndex()
                .filter { it.value >= 0 }
                .associate { StrategyCodes.codeFor(it.index) to it.value },
            // D1 (план 2027-01-01 §4.1): только записи «Своего списка», чьи
            // раскрытые тексты совпали с протестированными стратегиями пака
            // (сырые строки пака в карту не пишутся — не обходят маскирование
            // Стандартного списка); старые оценки своего списка не смешиваются.
            scores_by_text = scoresByTextForAutotune(context, prefs, scores),
            total_requests = totalRequests,
            threshold_avg = if (avg > 0) Math.max(0.0, avg - 0.5) else 0.0,
            saved_at = now,
            id_method = net?.method ?: METHOD_DEFAULT,
            net_name = net?.name ?: "",
            dns_system = describeSystemDns(context),
            rtt_baseline = existing?.rtt_baseline ?: 0.0,
            probe_cache = probeCache,
            fake_sni = fakeSniFor(DefaultStrategyPack.PACK[bestIndex], prefs),
        )
        saveAll(context, profiles)
        Log.i(TAG, "Autotune profile saved: net='${displayName(context, ssid)}' " +
            "(method=${net?.method ?: METHOD_DEFAULT}), " +
            "strategy=${StrategyCodes.codeFor(bestIndex)}, avg=$avg, " +
            "probe_cache=${probeCache.size}")
    }

    fun delete(context: Context, ssid: String) {
        val profiles = loadAll(context)
        if (profiles.remove(ssid) != null) {
            saveAll(context, profiles)
            Log.i(TAG, "Profile deleted: ssid='$ssid'")
        }
    }

    /**
     * D-2 (план v7.2 §1.1): запись профиля по завершении прогона по СВОЕМУ
     * списку стратегий. Победившая СТРОКА пользователя сохраняется дословно
     * (strategy_custom = true), пул — временные ключи c1..cN строк (в D-3
     * заменяются на U-коды), баллы — c1..cN. Повторный прогон перезаписывает.
     *
     * @param results результаты прогона (строки в [StrategyResult.command])
     * @param scores баллы строк (−1 — не тестировалась)
     * @param bestRow индекс лучшей строки (>0 — вызов только при найденном
     *   кандидате; прогон без кандидата пишет снимок —
     *   [writeSnapshotFromCurrent])
     * @param totalRequests D-5/1: totalRequests прогона (знаменатель оценок)
     */
    fun writeFromUserRun(
        context: Context,
        results: List<StrategyResult>,
        scores: List<Int>,
        bestRow: Int,
        youtubeiPasses: Int,
        youtubeiAttempts: Int,
        /** D-4: cache-узлы пробы здоровья — прошедшие у победителя (§4.1). */
        probeCache: List<String> = emptyList(),
        /** D-5/1: totalRequests прогона-победителя (0 — нет данных). */
        totalRequests: Int = 0,
    ) {
        val winningCommand = results.getOrNull(bestRow)?.command ?: return
        if (winningCommand.isBlank()) return
        val prefs = context.getPreferences()
        val net = currentNetworkId(context)
        val ssid = net?.key ?: DEFAULT_SSID
        val profiles = loadAll(context)
        val validScores = scores.filter { it >= 0 }
        val avg = if (validScores.isEmpty()) 0.0
        else Math.round(validScores.average() * 100.0) / 100.0
        val now = nowIso()
        val poolThreshold = validScores.maxOrNull()?.minus(1)
        val existing = profiles[ssid]
        profiles[ssid] = Profile(
            strategy = winningCommand,
            strategy_custom = true,
            pool = scores.indices
                .filter { poolThreshold != null && scores[it] >= poolThreshold }
                .map { "c${it + 1}" },
            chaos = StrategyChaos.isEnabled(prefs),
            kernel_jitter = StrategyChaos.isKernelEnabled(prefs),
            doh = DnsOverHttps.isEnabled(prefs),
            doh_endpoint = DnsOverHttps.endpoint(prefs),
            dns = prefs.getStringNotNull("dns_ip", "1.1.1.1"),
            last_autotune = now,
            last_avg = avg,
            last_youtubei = "$youtubeiPasses/$youtubeiAttempts",
            scores_by_strategy = scores.withIndex()
                .filter { it.value >= 0 }
                .associate { "c${it.index + 1}" to it.value },
            // D1 (план 2027-01-01 §4.1): карта «точный текст записи → балл»
            // (запись остаётся и по cN — обратная совместимость)
            scores_by_text = scoresByTextFor(context, results.map { it.command }, scores),
            total_requests = totalRequests,
            threshold_avg = if (avg > 0) Math.max(0.0, avg - 0.5) else 0.0,
            saved_at = now,
            id_method = net?.method ?: METHOD_DEFAULT,
            net_name = net?.name ?: existing?.net_name ?: "",
            dns_system = describeSystemDns(context),
            rtt_baseline = existing?.rtt_baseline ?: 0.0,
            probe_cache = probeCache,
            fake_sni = fakeSniFor(winningCommand, prefs),
        )
        saveAll(context, profiles)
        Log.i(TAG, "User-run profile saved: net='${displayName(context, ssid)}' " +
            "(method=${net?.method ?: METHOD_DEFAULT}), row=${bestRow + 1}, avg=$avg, " +
            "probe_cache=${probeCache.size}")
    }

    /**
     * D-2 (план v7.2 §3.2): «молчаливых отказов нет» — прогон завершился
     * БЕЗ уверенного кандидата: текущие настройки снимком пишутся в
     * профиль текущей сети (метаданные автоподбора сохраняются прежние,
     * если профиль уже был). Сеть определена — под своим ключом,
     * не определена — под ключом «по умолчанию».
     */
    fun writeSnapshotFromCurrent(context: Context) {
        overwriteFromCurrent(context, currentNetworkKey(context))
    }

    // ---------------- D1: баллы «Своего списка» по точному тексту ----------------

    /**
     * D1 (план 2027-01-01 §4.1): карта «точный текст записи «Своего
     * списка» → балл» для прогона СВОЕГО списка.
     *
     * [commands][i] — протестированная команда (уже с подставленным SNI,
     * как в [StrategyResult.command]); [scores][i] — балл (−1 — не
     * тестировалась). Сопоставление с записями «Своего списка» — по
     * раскрытию {sni} ТЕКУЩИМ SNI автотеста (byedpi_proxytest_sni); ключ
     * карты — ТОЧНЫЙ entry.text (включая {sni}, как хранится в [OwnList]).
     *
     * Fallback (список изменился во время прогона или SNI сменился):
     * позиционное сопоставление с [OwnList.enabledCommands] при
     * совпадении размеров (прогон идёт по включённым записям в порядке
     * списка), затем — сырая commands[i] как ключ (данные не теряются;
     * отображение по точному тексту записи их просто не найдёт, пока
     * текст не совпадёт).
     */
    private fun scoresByTextFor(
        context: Context,
        commands: List<String>,
        scores: List<Int>,
    ): Map<String, Int> {
        if (commands.isEmpty() || scores.isEmpty()) return emptyMap()
        val prefs = context.getPreferences()
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        // раскрытие записи → точный текст записи (дубли раскрытий — первый)
        val byExpanded = HashMap<String, String>()
        OwnList.entries(prefs).forEach { entry ->
            val expanded = OwnList.expandSni(entry.text, sni)
            // putIfAbsent недоступен до API 24 (minSdk 21)
            if (!byExpanded.containsKey(expanded)) byExpanded[expanded] = entry.text
        }
        val enabled = OwnList.enabledCommands(prefs)
        val positional = commands.size == enabled.size
        val result = LinkedHashMap<String, Int>()
        commands.forEachIndexed { i, command ->
            val score = scores.getOrNull(i) ?: return@forEachIndexed
            if (score < 0 || command.isBlank()) return@forEachIndexed
            val text = when {
                byExpanded.containsKey(command) -> byExpanded.getValue(command)
                positional -> byExpanded[OwnList.expandSni(enabled[i], sni)] ?: enabled[i]
                else -> command
            }
            if (result[text] == null) result[text] = score
        }
        return result
    }

    /**
     * D1 (план 2027-01-01 §4.1): карта для автоподбора ПАКА — только
     * записи «Своего списка», чьи раскрытые тексты совпали с
     * протестированными стратегиями пака (для каждого индекса i со
     * scores[i] >= 0 — DefaultStrategyPack.PACK[i] с подставленным SNI).
     * Ключ — точный entry.text, значение — scores[i]. Совпадений нет —
     * пустая карта (прогон пака не трогает оценки своего списка, как и
     * прежде scores_by_strategy перезаписывался).
     */
    private fun scoresByTextForAutotune(
        context: Context,
        prefs: android.content.SharedPreferences,
        scores: List<Int>,
    ): Map<String, Int> {
        if (scores.isEmpty()) return emptyMap()
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val tested = HashMap<String, Int>() // раскрытая стратегия пака → балл
        scores.forEachIndexed { i, score ->
            if (score >= 0) {
                DefaultStrategyPack.PACK.getOrNull(i)
                    ?.replace("{sni}", "\"$sni\"")
                    ?.let { tested[it] = score }
            }
        }
        if (tested.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, Int>()
        OwnList.entries(prefs).forEach { entry ->
            val score = tested[OwnList.expandSni(entry.text, sni)]
            if (score != null) result[entry.text] = score
        }
        return result
    }

    /** D1 (план 2027-01-01 §4.1): строка баллов одного профиля сети для карточки. */
    data class StrategyNetworkScore(
        /** Ключ профиля сети (SSID/отпечаток/DEFAULT_SSID). */
        val netKey: String,
        /** Отображаемое имя сети. */
        val netName: String,
        /** Балл стратегии в этой сети. */
        val score: Int,
        /** Знаменатель того же прогона (total_requests/чек-лист). */
        val total: Int,
    )

    /**
     * D1 (план 2027-01-01 §4.1): точный текст записи «Своего списка» →
     * баллы по ВСЕМ профилям сетей, где стратегия тестировалась.
     * Строки в списке оценки — в порядке профилей: DEFAULT_SSID («по
     * умолчанию») первым, затем остальные ключи по алфавиту (порядок
     * зафиксирован и покрыт тестом — карточка показывает строки в этом
     * же порядке).
     *
     * Профили старых версий (только «cN» в scores_by_strategy) читаются
     * по ДОСТУПНОМУ списку: ключ cN → N-я ВКЛЮЧЁННАЯ запись (та же
     * логика, что [resolvePoolCommand]; сопоставление привязано к
     * позиции включённых записей на момент чтения — после правок списка
     * оно может быть неточным, принятое решение «сопоставлять по
     * доступному списку»). Прочие ключи (коды пака) игнорируются. Старые
     * профили при чтении НЕ перезаписываются — миграция на лету;
     * scores_by_text появится при следующей записи профиля.
     *
     * Знаменатель оценки — total_requests профиля (0 — размер текущего
     * активного чек-листа, как в StandardListActivity).
     */
    fun ownListScores(context: Context): Map<String, List<StrategyNetworkScore>> {
        val profiles = loadAll(context)
        if (profiles.isEmpty()) return emptyMap()
        val defaultTotal = DomainListUtils.getActiveDomains(context).size
        val enabled = OwnList.enabledCommands(context.getPreferences())
        // Порядок профилей: «по умолчанию» первым, остальные по ключу
        val orderedKeys = buildList {
            if (profiles.containsKey(DEFAULT_SSID)) add(DEFAULT_SSID)
            addAll(profiles.keys.filter { it != DEFAULT_SSID }.sorted())
        }
        val result = LinkedHashMap<String, MutableList<StrategyNetworkScore>>()
        for (netKey in orderedKeys) {
            val profile = profiles[netKey] ?: continue
            // scores_by_text есть — используем его; иначе legacy cN
            val byText: Map<String, Int> = if (profile.scores_by_text.isNotEmpty()) {
                profile.scores_by_text
            } else {
                val legacy = LinkedHashMap<String, Int>()
                profile.scores_by_strategy.forEach { (code, score) ->
                    if (score < 0 || code.length < 2 || code[0] != 'c') return@forEach
                    val n = code.substring(1).toIntOrNull() ?: return@forEach
                    if (n >= 1) {
                        enabled.getOrNull(n - 1)?.let { legacy[it] = score }
                    }
                }
                legacy
            }
            if (byText.isEmpty()) continue
            val total = profile.total_requests.takeIf { it > 0 } ?: defaultTotal
            byText.forEach { (text, score) ->
                if (score < 0) return@forEach
                result.getOrPut(text) { mutableListOf() }.add(
                    StrategyNetworkScore(
                        netKey = netKey,
                        netName = displayName(context, netKey),
                        score = score,
                        total = total,
                    ),
                )
            }
        }
        return result
    }

    // ---------------- применение ----------------

    /**
     * Запись настроек профиля в prefs (стратегия + тумблеры).
     * @return применённая строка аргументов (для маркера/лога) или null.
     */
    private fun applyToPrefs(context: Context, profile: Profile): String? {
        val cmd = profile.resolveCommand()
        if (cmd.isNullOrBlank()) return null
        val prefs = context.getPreferences()
        prefs.edit {
            putString("byedpi_cmd_args", cmd)
            putBoolean(StrategyChaos.KEY_ENABLED, profile.chaos)
            putBoolean(StrategyChaos.KEY_KERNEL_FLAGS, profile.kernel_jitter)
            putBoolean(DnsOverHttps.KEY_ENABLED, profile.doh)
            putString(DnsOverHttps.KEY_ENDPOINT, profile.doh_endpoint)
            putString("dns_ip", profile.dns)
        }
        return cmd
    }

    /** D4fix/1: пометка «активная строка принадлежит этой сети». */
    fun markArgsOwner(prefs: android.content.SharedPreferences, key: String) {
        prefs.edit { putString(KEY_ARGS_OWNER_NET, key) }
    }


    /**
     * Код → строка пака; своя строка — как есть. D-3: коды «№N» разрешаются
     * стандартным паком S, коды A1..C10 — прежним паком 30 (старые профили
     * сетей продолжают применяться как есть; новое сканирование перезаписывает
     * профиль — решение пользователя 2026-12-15).
     */
    private fun Profile.resolveCommand(): String? {
        if (strategy.isBlank()) return null
        if (strategy_custom) return strategy
        return StrategyCodes.resolvePackCommand(strategy)
    }

    /**
     * Хук рабочего старта движка (вызывается из
     * [AutopilotManager.beforeEngineStart] ДО ротации):
     * профиль текущего SSID (или дефолт) подменяет активную строку
     * и тумблеры. D4fix/1 (решение пользователя по приёмке D-4,
     * «профиль следует за сетью»): применяется, если активная строка —
     * «машинная» (дефолт / автоподбор / профиль) ИЛИ её владелец — другая
     * сеть (смена Wi-Fi). Строка, выбранная пользователем В ЭТОЙ сети
     * (ручной выбор пикера/редактора), профилем не заменяется до смены
     * сети. Режим без командных настроек — профиль не применяется (false).
     *
     * Применённый профиль вытесняет ротацию пака на этом старте (W-R7);
     * ротация пула ПРОФИЛЯ выполняется отдельно
     * ([AutopilotManager.applyProfileRotation]) — решение пользователя:
     * профиль не глушит ротацию (пул профиля = балл >= max−1 при записи).
     */
    fun applyForEngineStart(context: Context): Boolean {
        val prefs = context.getPreferences()
        if (!prefs.getCmdEnable()) return false
        val net = currentNetworkId(context)
        val key = net?.key ?: DEFAULT_SSID
        val profile = loadAll(context)[key] ?: return false

        val current = prefs.getCmdArgs()
        val autopilotApplied = prefs.getStringNotNull(AutopilotManager.KEY_APPLIED, "")
        val profileApplied = prefs.getStringNotNull(KEY_APPLIED, "")
        val machineOwned = current == DEFAULT_CMD_ARGS || current == LEGACY_DEFAULT_CMD_ARGS ||
            current == autopilotApplied || current == profileApplied
        // D4fix/1: строка, записанная другой сетью, профилем этой сети
        // заменяется; пустой владелец (установки до обновления) — строка
        // считается своей сети (консервативно, без подмены до первой записи)
        val owner = prefs.getStringNotNull(KEY_ARGS_OWNER_NET, "")
        val argsForeign = owner.isNotBlank() && owner != key
        // «Своя» стратегия ЭТОЙ сети не заменяется ни профилем, ни ротацией
        if (!machineOwned && !argsForeign) return false

        val cmd = applyToPrefs(context, profile) ?: return false
        prefs.edit {
            putString(KEY_APPLIED, cmd)
            putString(KEY_ARGS_OWNER_NET, key)
            putLong(KEY_NOTICE_AT, System.currentTimeMillis())
            putString(KEY_NOTICE_SSID, key)
        }
        Log.i(TAG, "Network profile applied on engine start: " +
            "net='${displayName(context, key)}' (method=${net?.method ?: METHOD_DEFAULT}), " +
            "strategy=${profile.strategy}" +
            (if (argsForeign && !machineOwned) " (строка другой сети заменена профилем)" else ""))
        return true
    }

    /** Ручное «применить сейчас» (радиокнопка списка) — явное согласие пользователя. */
    fun applyNow(context: Context, ssid: String): Boolean {
        val profile = loadAll(context)[ssid] ?: return false
        val cmd = applyToPrefs(context, profile) ?: return false
        val prefs = context.getPreferences()
        prefs.edit {
            putString(KEY_APPLIED, cmd)
            putString(KEY_ARGS_OWNER_NET, currentNetworkKey(context))
            putLong(KEY_NOTICE_AT, System.currentTimeMillis())
            putString(KEY_NOTICE_SSID, ssid)
        }
        Log.i(TAG, "Profile applied manually: ssid='$ssid'")
        return true
    }

    /**
     * Свежий баннер «Сеть X: профиль применён» (P15) — читается
     * главным окном при старте движка; TTL [NOTICE_TTL_MS].
     */
    fun freshNotice(context: Context): String? {
        val prefs = context.getPreferences()
        val at = prefs.getLong(KEY_NOTICE_AT, 0)
        if (at <= 0 || System.currentTimeMillis() - at > NOTICE_TTL_MS) return null
        val ssid = prefs.getStringNotNull(KEY_NOTICE_SSID, DEFAULT_SSID)
        return displayName(context, ssid)
    }

    // ---------------- экспорт/импорт профилей (D-5/4) ----------------

    /**
     * D-5/4 (план v7.3 §6): все поля профиля → DTO экспорта
     * ({key, net_name, …поля Profile}). strategy-строки НЕ маскируются
     * здесь — маскирование (только Стандартный список, решение
     * пользователя по ОВ-5) делает [ProfilesTransfer] после преобразования.
     */
    fun payloadFor(context: Context, key: String, profile: Profile): io.github.romanvht.byedpi.data.ProfileExport {
        return io.github.romanvht.byedpi.data.ProfileExport(
            key = key,
            // Ключ «» (профиль «по умолчанию»): displayName вернул бы
            // локализованную строку UI — экспортируем поле профиля как есть.
            net_name = if (key == DEFAULT_SSID) profile.net_name
                else displayName(context, key),
            strategy = profile.strategy,
            strategy_custom = profile.strategy_custom,
            pool = profile.pool,
            chaos = profile.chaos,
            kernel_jitter = profile.kernel_jitter,
            doh = profile.doh,
            doh_endpoint = profile.doh_endpoint,
            dns = profile.dns,
            last_autotune = profile.last_autotune,
            last_avg = profile.last_avg,
            last_youtubei = profile.last_youtubei,
            scores_by_strategy = profile.scores_by_strategy,
            // D1: карта по точному тексту записи «Своего списка»
            scores_by_text = profile.scores_by_text,
            total_requests = profile.total_requests,
            threshold_avg = profile.threshold_avg,
            saved_at = profile.saved_at,
            id_method = profile.id_method,
            dns_system = profile.dns_system,
            rtt_baseline = profile.rtt_baseline,
            probe_cache = profile.probe_cache,
            fake_sni = profile.fake_sni,
        )
    }

    /**
     * D-5/4: DTO экспорта (или импорт из файла прошлых форматов — поля
     * nullable) → профиль. Все поля нормализуются к дефолтам [Profile];
     * null/пустая strategy — null (запись без стратегии не импортируется).
     */
    fun profileFromPayload(payload: io.github.romanvht.byedpi.data.ProfileExport): Profile? {
        val strategy = payload.strategy?.takeIf { it.isNotBlank() } ?: return null
        return Profile(
            strategy = strategy,
            strategy_custom = payload.strategy_custom ?: false,
            pool = payload.pool ?: emptyList(),
            chaos = payload.chaos ?: false,
            kernel_jitter = payload.kernel_jitter ?: false,
            doh = payload.doh ?: false,
            doh_endpoint = payload.doh_endpoint ?: DnsOverHttps.ENDPOINT_DEFAULT,
            dns = payload.dns ?: "1.1.1.1",
            last_autotune = payload.last_autotune ?: "",
            last_avg = payload.last_avg ?: 0.0,
            last_youtubei = payload.last_youtubei ?: "",
            scores_by_strategy = payload.scores_by_strategy ?: emptyMap(),
            // D1: старый файл без поля → пустая карта
            scores_by_text = payload.scores_by_text ?: emptyMap(),
            total_requests = payload.total_requests ?: 0,
            threshold_avg = payload.threshold_avg ?: 0.0,
            saved_at = payload.saved_at ?: "",
            id_method = payload.id_method ?: "",
            net_name = payload.net_name ?: "",
            dns_system = payload.dns_system ?: "",
            rtt_baseline = payload.rtt_baseline ?: 0.0,
            probe_cache = payload.probe_cache ?: emptyList(),
            fake_sni = payload.fake_sni ?: "",
        )
    }

    /**
     * D-5/4: запись профиля под заданным ключом (импорт; конфликт решает
     * вызывающий код — [ProfilesTransfer]). Импортированный net_name идёт
     * внутри профиля: displayName подхватывает его, если ручного имени
     * сети на устройстве нет (риск §10 п.6 — сети без имени).
     */
    fun putProfile(context: Context, key: String, profile: Profile) {
        try {
            val profiles = loadAll(context)
            profiles[key] = profile
            saveAll(context, profiles)
            Log.i(TAG, "Profile imported: key='${key.take(10)}…' -> ${displayName(context, key)}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to import profile", e)
        }
    }

    private fun nowIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT).format(Date())
}
