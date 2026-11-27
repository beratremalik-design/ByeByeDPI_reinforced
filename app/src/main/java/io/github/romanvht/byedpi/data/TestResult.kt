package io.github.romanvht.byedpi.data

data class StrategyResult(
    val command: String,
    var successCount: Int = 0,
    var totalRequests: Int = 0,
    var currentProgress: Int = 0,
    var isCompleted: Boolean = false,
    val siteResults: MutableList<SiteResult> = mutableListOf(),
    var isExpanded: Boolean = false,
    /**
     * U5: код стратегии пака (A1..C10), известный уже при старте прогона —
     * источник «pack» строится по индексу, поэтому код достовернее
     * строкового сопоставления (у части стратегий пака SNI прописан
     * жёстко, и восстановление {sni} ломало совпадение — код пропадал,
     * вместо него показывалась сырая строка аргументов).
     * Для своих стратегий пользователя = null (строка показывается как есть).
     */
    var code: String? = null,
) {
    val successPercentage: Int
        get() = if (totalRequests > 0) (successCount * 100) / totalRequests else 0
}

data class SiteResult(
    val site: String,
    val successCount: Int,
    val totalCount: Int
)
