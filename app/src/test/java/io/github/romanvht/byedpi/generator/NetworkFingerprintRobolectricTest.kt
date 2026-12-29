package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Интеграционные тесты NetworkFingerprint на Robolectric (P6 → этап 15):
 * [NetworkFingerprint.current] на Android-рантайме JVM уровней API
 * 21/22/23/33. КЛЮЧЕВАЯ проверка (P6/этап 13): на API 21–22 путь с
 * allNetworks-фолбэком (без `activeNetwork`, API 23+) НЕ бросает
 * NoSuchMethodError — отпечаток всегда собирается и деградирует
 * к "unknown" без сети/разрешений. Чистые части (канонизация, sha256,
 * чувствительность к компонентам) покрыты [NetworkFingerprintTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 33])
class NetworkFingerprintRobolectricTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun currentNeverThrows_andReturns64Hex_onEverySdkLevel() {
        val fingerprint = NetworkFingerprint.current(app)
        assertTrue(
            "ожидался 64-hex sha256, получено: $fingerprint",
            fingerprint.matches(Regex("[0-9a-f]{64}")),
        )
    }

    @Test
    fun currentIsDeterministicWithinSameEnvironment() {
        assertEquals(NetworkFingerprint.current(app), NetworkFingerprint.current(app))
    }

    @Test
    fun currentDegradesWithoutPermissions_noRawComponentsLeaked() {
        // В тестовом окружении нет NEARBY-разрешения и сети: SSID/подсеть
        // деградируют к "unknown"/пустой строке; сам отпечаток — ТОЛЬКО
        // хэш (компоненты наружу не выходят — приватность п. 11).
        val fingerprint = NetworkFingerprint.current(app)
        // повторный вызов даёт тот же хэш — деградация детерминирована
        assertEquals(fingerprint, NetworkFingerprint.current(app))
        // канонизация известного набора — эталонный вектор (часть контракта)
        assertEquals(
            "v1|wifi|HomeNet|dns.google|192.168.1.0/24",
            NetworkFingerprint.canonical("wifi", "HomeNet", "dns.google", "192.168.1.0/24"),
        )
    }

    @Test
    fun differentComponentSetsGiveDifferentHashes() {
        val a = NetworkFingerprint.hash("wifi", "unknown", "", "")
        val b = NetworkFingerprint.hash("cellular", "unknown", "", "")
        val c = NetworkFingerprint.hash("wifi", "unknown", "dns.google", "")
        assertTrue(a != b && a != c && b != c)
    }
}
