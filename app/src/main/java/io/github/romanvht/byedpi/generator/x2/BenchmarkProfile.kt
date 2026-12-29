package io.github.romanvht.byedpi.generator.x2

import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint

/**
 * ПРОФИЛЬ ТЕСТИРОВАНИЯ (P1, этап 9): sha256 канонического описания условий
 * оценки стратегии. Хэш входит в ключ и запись кэша — переиспользование
 * fitness допустимо ТОЛЬКО при сопоставимых условиях: смена доменов
 * чекера/пробы, таймаута, SNI, весов fitness, числа прогонов, версии
 * приложения или включение chaos даёт ДРУГОЙ профиль (промах кэша, а не
 * переиспользование чужой оценки).
 *
 * В профиле НЕТ приватных компонент сети (SSID/IP и т.п. — §9): сетевые
 * условия учитываются ОТДЕЛЬНЫМ networkFingerprint (тоже хэш).
 *
 * Чистая JVM-функция — вызывается Android-слоем ([io.github.romanvht
 * .byedpi.generator.orchestrator.GeneratorOrchestrator]) при сборке входов
 * сессии и тестируется без Android.
 */
object BenchmarkProfile {

    /** Версия схемы оценки/парсера: изменение правил fitness/сборки
     *  X2Result должно поднимать её (профиль меняется → промах кэша). */
    const val X2_SCORING_VERSION = 1

    /**
     * @param domains домены активного чекера (порядок входа не важен —
     *        сортируются канонически);
     * @param probeSites домены пробы старта видео ([io.github.romanvht
     *        .byedpi.utility.QuickProbe.SITES] — из Android-слоя);
     * @param timeoutSeconds таймаут проверки (преф byedpi_proxytest_timeout);
     * @param sni значение SNI, подставляемое в {sni} (преф
     *        byedpi_proxytest_sni);
     * @param config веса fitness ([FitnessCalculator.FitnessConfig]);
     * @param runs число прогонов на кандидата (2 — стандарт);
     * @param appVersion версия приложения (BuildConfig.VERSION_NAME —
     *        передаётся с Android-слоя; JVM-ядро от Context не зависит);
     * @param chaosEnabled флаг chaos-режима (критерий 10; chaos-прогоны
     *        несопоставимы с обычными — отдельный профиль).
     */
    fun computeHash(
        domains: List<String>,
        probeSites: List<String>,
        timeoutSeconds: Long,
        sni: String,
        config: FitnessCalculator.FitnessConfig,
        runs: Int,
        appVersion: String,
        chaosEnabled: Boolean,
    ): String {
        val canonical = buildString {
            append("v").append(X2_SCORING_VERSION).append('\n')
            append("app=").append(appVersion).append('\n')
            append("timeout=").append(timeoutSeconds).append('\n')
            append("sni=").append(sni).append('\n')
            append("runs=").append(runs).append('\n')
            append("chaos=").append(chaosEnabled).append('\n')
            append("w_https=").append(config.wHttps).append('\n')
            append("w_video=").append(config.wVideo).append('\n')
            append("lambda=").append(config.latencyLambda).append('\n')
            append("floor=").append(config.stabilityFloor).append('\n')
            append("domains=").append(domains.sorted().joinToString(",")).append('\n')
            append("probe=").append(probeSites.sorted().joinToString(",")).append('\n')
        }
        return NetworkFingerprint.sha256Hex(canonical)
    }
}
