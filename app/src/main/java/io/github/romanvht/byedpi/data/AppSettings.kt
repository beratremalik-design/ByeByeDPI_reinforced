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
)
