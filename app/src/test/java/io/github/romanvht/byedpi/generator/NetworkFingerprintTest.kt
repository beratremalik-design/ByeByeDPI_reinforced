package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты чистой (JVM) части networkFingerprint — Шаг 4
 * (master-promt_v2 §4 + нюансы_v2.md п. 11).
 *
 * Android-сборщики компонентов ([NetworkFingerprint.current] и
 * приватные читатели) тестируемы только на устройстве — по паттерну
 * проекта (184 теста Шагов 0–3 — чистые JVM; Robolectric не добавляется).
 * Здесь фиксируются: каноническая строка, детерминизм sha256, чувствительность
 * к КАЖДОМУ компоненту, деградация "unknown", формат хэша и эталонный
 * вектор sha256.
 */
class NetworkFingerprintTest {

    private val type = "wifi"
    private val ssid = "HomeNet"
    private val dns = "dns.google"
    private val range = "192.168.1.0/24"

    // --------------------------------------------------- канонизация

    @Test
    fun canonicalStringHasFixedOrderAndSchemaMarker() {
        // schema|type|ssid|privateDns|ipRange — п. 11: полный состав в KDoc.
        assertEquals("v1|wifi|HomeNet|dns.google|192.168.1.0/24",
            NetworkFingerprint.canonical(type, ssid, dns, range))
        // Смена порядка/маркера схемы = смена всех отпечатков (осознанная
        // эволюция состава): маркер "v1" в начале строки.
        assertTrue(NetworkFingerprint.canonical(type, ssid, dns, range).startsWith("v1|"))
    }

    // --------------------------------------------------- sha256-хэш

    @Test
    fun sha256MatchesKnownReferenceVector() {
        // Эталонный вектор (RFC 4868 / стандартный тест sha256("abc")).
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            NetworkFingerprint.sha256Hex("abc"),
        )
    }

    @Test
    fun hashIsDeterministic64HexLowercase() {
        val h1 = NetworkFingerprint.hash(type, ssid, dns, range)
        val h2 = NetworkFingerprint.hash(type, ssid, dns, range)
        assertEquals(h1, h2)
        assertTrue(h1.matches(Regex("^[0-9a-f]{64}$")))
    }

    @Test
    fun everyComponentChangesTheHash() {
        val base = NetworkFingerprint.hash(type, ssid, dns, range)
        // 1) тип сети: wifi → cellular (смена Wi-Fi/мобильный = новая сеть)
        assertNotEquals(base, NetworkFingerprint.hash("cellular", ssid, dns, range))
        // 2) SSID: соседняя сеть / разрешение отозвано → "unknown"
        assertNotEquals(base, NetworkFingerprint.hash(type, "unknown", dns, range))
        assertNotEquals(base, NetworkFingerprint.hash(type, "WorkNet", dns, range))
        // 3) частный DNS: включение/смена DoH — законный повод переоценки
        assertNotEquals(base, NetworkFingerprint.hash(type, ssid, "", range))
        assertNotEquals(base, NetworkFingerprint.hash(type, ssid, "one.one.one.one", range))
        // 4) ASN/гео-диапазон: оператор (MCC+MNC) или подсеть сменились
        assertNotEquals(base, NetworkFingerprint.hash(type, ssid, dns, "10.0.0.0/24"))
        assertNotEquals(base, NetworkFingerprint.hash(type, ssid, dns, ""))
    }

    @Test
    fun unknownComponentsDegradedHashIsStable() {
        // Полная деградация (сеть не определить): отпечаток всё равно
        // детерминирован — «unknown»-сеть против самой себя не мигает.
        val degraded = NetworkFingerprint.hash("unknown", "unknown", "", "")
        assertEquals(degraded, NetworkFingerprint.hash("unknown", "unknown", "", ""))
        // ... и отличается от любого опознанного отпечатка (даже с теми же
        // пустыми dns/range — SSID/type различны).
        assertNotEquals(degraded, NetworkFingerprint.hash("wifi", "unknown", "", ""))
    }

    @Test
    fun hashIgnoresNothingButComponents() {
        // Каноническая строка без концевых пробелов: «MyNet» и «MyNet »
        // РАЗНЫЕ отпечатки (компоненты передаются как есть — чистка
        // делает вызывающий Android-читатель; хэш честен к входу).
        assertNotEquals(
            NetworkFingerprint.hash(type, ssid, dns, range),
            NetworkFingerprint.hash(type, "$ssid ", dns, range),
        )
    }
}
