package io.github.romanvht.byedpi.utility

import android.content.SharedPreferences

/**
 * P11 (спека patches_D1_D2_spec.md §5, дизайн зафиксирован 08.12):
 * DoH-резолвер ядра. При тумблере РАБОЧИЙ старт движка получает
 * `--doh <url>` — резолвинг ЦЕЛЕЙ идёт через DoH (TLS 443, mbedTLS)
 * мимо desync-эшелонов; при неудаче ядро само откатывается на
 * getaddrinfo (~3 с дедлайн), кэш с TTL cap 600 с.
 *
 * `dns_ip` остаётся объявленным системе (ByeDpiVpnService.addDnsServer):
 * чужие приложения продолжают резолвить по UDP53 через туннель —
 * флаг меняет только резолвинг целей самим ядром (socks5/http-цели
 * с доменным именем).
 *
 * Вставка — только на рабочем старте (тот же крюк, что kernel-джиттер
 * P10: ByeDpiProxyCmdPreferences(preferences, context) и
 * ByeDpiProxyUIPreferences(preferences)). Прогоны пака и временные
 * движки тестов идут явной командой — мимо вставки, эталонные.
 *
 * Дефолт — IP-direct `https://8.8.8.8/dns-query` (без плейнтекст-
 * бутстрапа; RFC 8484 wireformat живёт на /dns-query, живость обоих
 * URL подтверждена пользователем на РТ 08.12, Этап B). Cloudflare
 * 1.1.1.1 — опция «не проверен на РТ».
 */
object DnsOverHttps {

    /** Тумблер «DoH-резолвер (экспериментально)», default OFF. */
    const val KEY_ENABLED = "byedpi_doh_enabled"

    /** Выбранный эндпоинт (URL), default ENDPOINT_DEFAULT. */
    const val KEY_ENDPOINT = "byedpi_doh_endpoint"

    const val ENDPOINT_DEFAULT = "https://8.8.8.8/dns-query"

    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_ENABLED, false)

    fun endpoint(prefs: SharedPreferences): String =
        prefs.getString(KEY_ENDPOINT, null)?.takeIf { it.isNotBlank() }
            ?: ENDPOINT_DEFAULT

    /**
     * Аргументы ядра для рабочего старта; null — флаг не вставляется
     * (поведение байт-в-байт прежнее).
     */
    fun argsFor(prefs: SharedPreferences): List<String>? =
        if (isEnabled(prefs)) listOf("--doh", endpoint(prefs)) else null
}
