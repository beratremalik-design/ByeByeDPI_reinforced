package io.github.romanvht.byedpi.data

data class TestSettings(
    val sites: List<String>,
    val commands: List<String>,
    /** U5: коды (A1..C10) для стратегий пака; для своих списков — null. */
    val codes: List<String?> = emptyList(),
    val host: String,
    val port: Int,
    val delaySec: Int,
    val requestsCount: Int,
    val requestTimeout: Long,
    val requestLimit: Int,
    /** Откуда взяты стратегии: pack / user (см. TestSettings.SOURCE_*). */
    val source: String = SOURCE_PACK,
) {
    companion object {
        const val SOURCE_PACK = "pack"
        const val SOURCE_USER = "user"
        /**
         * D-5/3 (план v7.3 §5): экспериментальный прогон «Экспериментальных
         * тестов» — ЯВНЫЙ набор строк экрана, dry-run (dry-run контур в
         * TestService; стратегия/профиль/RTT-база/State не затрагиваются).
         */
        const val SOURCE_EXPERIMENTAL = "experimental"
    }
}
