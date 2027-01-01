package io.github.romanvht.byedpi.data

data class AppSettings(
    val app: String,
    val version: String,
    val history: List<Command>?,
    val apps: List<String>?,
    val domainLists: List<DomainList>?,
    val settings: Map<String, Any?>?,
    /**
     * D-4/3 (план §5): DNS-метка экспорта — системный Частный DNS
     * (режим + specifier) и DNS приложения на момент экспорта.
     * null в файлах прежних версий — импорт принимает оба формата.
     */
    val dns_system: String? = null,
    /**
     * D-4/3 (план §5): фейк-SNI активной стратегии на момент экспорта
     * (значение -n «как есть» / «pool»). null в прежних файлах.
     */
    val fake_sni: String? = null,
    /**
     * D-5/4 (план v7.3 §6): секция «Профили сетей» — массив
     * {key, net_name, …поля Profile} (включая поля D-4: dns_system,
     * fake_sni, rtt_baseline, probe_cache). null в файлах прежних
     * версий — старый файл импортируется как прежде; новый файл на
     * старом приложении безопасен (Gson игнорирует неизвестные поля).
     * strategy-строки Стандартного списка маскируются StrategyMask
     * (см. ProfilesTransfer); импорт понимает оба формата.
     */
    val profiles: List<ProfileExport>? = null,
    /**
     * C (план 2027-01-01 §3.1): «Свой список» — файл переноса (экспорт/
     * импорт экрана «Свой список»). Все записи в порядке списка; text —
     * точный текст записи ({sni} как есть), enabled — фактическое
     * состояние тумблера (включая false). null в файлах прежних версий;
     * общий экспорт настроек (SettingsUtils) секцию не заполняет — там
     * список по-прежнему едет строкой в секции SETTINGS (ключ OwnList.KEY).
     */
    val own_list: List<OwnListEntryExport>? = null,
)

/**
 * C (план 2027-01-01 §3.1): запись «Своего списка» в файле переноса.
 * Поля nullable: отсутствие enabled в файле — запись включена (решение
 * пользователя по импорту); text null/пустой — запись пропускается
 * слиянием ([OwnList.merge] валидирует текст).
 */
data class OwnListEntryExport(
    val text: String? = null,
    val enabled: Boolean? = null,
)

/**
 * D-5/4 (план v7.3 §6): профиль одной сети в секции `profiles` экспорта.
 * Формат элемента — {key, net_name, …все поля NetworkProfiles.Profile}
 * (плоское представление). Все поля nullable с дефолтами: файлы прошлых
 * форматов и частичные записи читаются терпимо; нормализация к
 * [io.github.romanvht.byedpi.utility.NetworkProfiles.Profile] — на стороне
 * импорта (NetworkProfiles.profileFromPayload).
 */
data class ProfileExport(
    /** Ключ сети: SSID (Android 13+) или отпечаток «net:…» (Android 9–12) или «» (профиль «по умолчанию»). */
    val key: String? = null,
    /** Отображаемое имя сети (SSID или ручное имя отпечатка) — импортируется вместе с профилем. */
    val net_name: String? = null,
    /** Код пака («№N»/A1..C10) или своя строка пользователя. Маскируется (Стандартный список). */
    val strategy: String? = null,
    /** true — в [strategy] своя строка пользователя, не код пака. */
    val strategy_custom: Boolean? = null,
    /** Пул ротации на момент записи: коды пака или ключи «c1..cN» своего списка. */
    val pool: List<String>? = null,
    val chaos: Boolean? = null,
    val kernel_jitter: Boolean? = null,
    val doh: Boolean? = null,
    val doh_endpoint: String? = null,
    val dns: String? = null,
    val last_autotune: String? = null,
    val last_avg: Double? = null,
    val last_youtubei: String? = null,
    val scores_by_strategy: Map<String, Int>? = null,
    /** D1 (план 2027-01-01 §4.1): баллы «Своего списка» — точный текст записи → балл. null в прежних файлах → пустая карта. */
    val scores_by_text: Map<String, Int>? = null,
    val total_requests: Int? = null,
    val threshold_avg: Double? = null,
    val saved_at: String? = null,
    val id_method: String? = null,
    val dns_system: String? = null,
    val rtt_baseline: Double? = null,
    val probe_cache: List<String>? = null,
    val fake_sni: String? = null,
)
