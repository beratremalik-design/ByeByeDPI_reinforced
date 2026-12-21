package io.github.romanvht.byedpi.utility

import android.content.SharedPreferences
import android.util.Base64
import java.net.URL
import javax.net.ssl.HttpsURLConnection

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

    /**
     * D-5/3fix3: проверка живости DoH-эндпоинта со стороны приложения
     * (RFC 8484 GET `?dns=` с минимальным A-запросом «ya.ru»); true —
     * только HTTP 2xx и ответ не короче DNS-заголовка (12 байт). Зачем:
     * при включённой лабораторной опции DoH недоступный эндпоинт не
     * ломает движок, но деградирует проверку — ядро на КАЖДОЕ соединение
     * ждёт DoH-дедлайн (~3 с), откатывается на getaddrinfo, и строгий
     * чеклист скана проваливается целиком (повседневный браузинг при
     * этом выживает тем же fallback — отчёт пользователя «включил DoH в
     * лаборатории, всё 0»). Проба — диагностическая: прогон НЕ
     * блокирует, пользователь получает toast с причиной ДО результатов.
     */
    fun probe(endpoint: String, timeoutMs: Int = 4000): Boolean = runCatching {
        // Минимальный DNS-запрос A «ya.ru»: заголовок (id/flags/counts) +
        // qname (2 y a 2 r u 0) + qtype=A, qclass=IN.
        val query = byteArrayOf(
            0x5A, 0x5A,                                     // id
            0x01, 0x00,                                     // flags: RD
            0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, // QD=1, rest 0
            0x02, 0x79, 0x61, 0x02, 0x72, 0x75, 0x00,       // qname ya.ru
            0x00, 0x01, 0x00, 0x01,                         // qtype A, qclass IN
        )
        val encoded = Base64.encodeToString(
            query,
            Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE,
        )
        val separator = if (endpoint.contains('?')) '&' else '?'
        val connection = URL("$endpoint${separator}dns=$encoded")
            .openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.requestMethod = "GET"
            connection.setRequestProperty("accept", "application/dns-message")
            val code = connection.responseCode
            code in 200..299 &&
                (connection.inputStream?.use { it.readBytes() }?.size ?: 0) >= 12
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
}
