package io.github.romanvht.byedpi.utility

import android.content.Context
import android.os.PowerManager
import android.util.Log
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.DiagnosticsService
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * RTT-ДИАГНОСТИКА ДЛЯ АВТОПИЛОТА (остаток «Здоровья сети v2», D-4).
 *
 * D4fix/5 (решение пользователя 2026-12-19): ручная проба «Проверить
 * здоровье сети» (6 доменов + RTT-вердикты BLOCKED/STALE, тост) УДАЛЕНА —
 * пункт меню и тап по баннеру главного окна теперь показывают пассивное
 * измерение скорости ([TrafficMonitor], ноль пакетов в сеть, медиана за
 * последние 10 активных минут потока). Проба доменов отправляла пакеты в
 * сеть (potential ТСПУ-маяк) и мерила не то, что чувствует пользователь:
 * вердикты, состояние ([State]), строка X2-отчётов ([reportLine]) и
 * уточнение RTT-базы вниз удалены вместе с ней. invalidate() больше не
 * нужен — сбрасывать нечего. Здесь остаётся только то, что нужно
 * автопилоту:
 *
 * - [runBaselineProbe] — RTT-база профиля сразу после автоподбора
 *   ([NetworkProfiles.updateRttBaseline] на стороне вызывающих):
 *   три пробы с паузой 5 с, ПЕРВАЯ (прогрев сети и движка после скана —
 *   в логе D-4 она же дала завышенную базу 3279 мс при типичных
 *   500–700) отбрасывается, база = медиана оставшихся;
 * - [probeSites] — состав узлов пробы: 4 сервисных домена с весами +
 *   до 2 cache-узлов из профиля сети ([NetworkProfiles.Profile.probe_cache]);
 *   без профиля — фиксированная пара [FALLBACK_CACHE_SITES] (решение
 *   пользователя 2026-12-16: o8ge + n8v6). Запрещённые узлы
 *   ([FORBIDDEN_CACHE_SITES]) отбрасываются всегда.
 *
 * Проба узла: 1 соединение через движок + RTT (TCP+TLS+HTTP GET) +
 * ретрай 1 раз при отказе; прогрев временного движка 1500 мс; во время
 * TestService/DiagnosticsService, при активном/стартующем основном
 * движке ([ServiceManager.isEngineActive]) и при выключенном экране
 * (D-5/1fix2: под блокировкой/Doze таймеры пробы замирают) проба
 * не запускается.
 */
object NetworkHealth {
    private const val TAG = "NetworkHealth"

    /**
     * D-5/1fix: активна ли сейчас проба RTT-базы (временный движок в
     * :native). [ServiceManager.startSession] гасит такую пробу перед
     * стартом основного движка — см. [runBaselineProbe].
     */
    @Volatile
    var probeRunning: Boolean = false
        private set

    @Volatile
    private var probeJob: Job? = null

    /**
     * Отмена активной пробы RTT-базы. Вызывается [ServiceManager] перед
     * стартом основного движка: проба останавливает свой временный движок
     * (порт и процесс :native освобождаются), после чего старт безопасен.
     */
    fun abortProbe() {
        probeJob?.cancel()
    }

    /** Узел пробы с весом (план §4.1): критичные = 2, фоновые = 1. */
    data class ProbeSite(val site: String, val weight: Int)

    const val SITE_YOUTUBEI = "youtubei.googleapis.com"
    const val SITE_MANIFEST = "manifest.googlevideo.com"

    /**
     * D-4 (решение пользователя 2026-12-16): фиксированная пара cache-узлов
     * для пробы БЕЗ профиля сети — o8ge и n8v6, первые в эталонном списке,
     * за всю историю наблюдений не помечены per-day блоками/флейками.
     */
    val FALLBACK_CACHE_SITES: List<String> = listOf(
        "rr1---sn-gvnuxaxjvh-o8ge.googlevideo.com",
        "rr1---sn-ug5onuxaxjvh-n8v6.googlevideo.com",
    )

    /**
     * Узлы, ЗАПРЕЩЁННЫЕ в пробе (план §4.1): rr1---sn-8ph2xajvh-5xge —
     * история per-day блоков на РТ; gufl — хронический флейк. Значения из
     * старых профилей фильтруются.
     */
    private val FORBIDDEN_CACHE_SITES = listOf(
        "rr1---sn-8ph2xajvh-5xge.googlevideo.com",
        "rr1---sn-xguxaxjvh-gufl.googlevideo.com",
    )

    /** Таймаут одного соединения пробы, с (прежний P16). */
    private const val PROBE_TIMEOUT_S = 5L

    /** Прогрев временного движка пробы: 600 мс → 1500 мс (§4.1). */
    private const val TEMP_ENGINE_WARMUP_MS = 1_500L

    /** D4fix/3: база RTT после скана — число проб (первая отбрасывается). */
    private const val BASELINE_SAMPLES = 3

    /** D4fix/3: пауза между пробами базы, мс. */
    private const val BASELINE_SAMPLE_GAP_MS = 5_000L

    /**
     * Узлы пробы: 4 сервисных домена с весами + до 2 cache-узлов профиля
     * ([Profile.probe_cache]); недостающие — из [FALLBACK_CACHE_SITES].
     * Запрещённые узлы ([FORBIDDEN_CACHE_SITES]) отбрасываются всегда.
     */
    fun probeSites(profile: NetworkProfiles.Profile?): List<ProbeSite> {
        val fromProfile = profile?.probe_cache.orEmpty()
            .filter {
                it.isNotBlank() && it.endsWith("googlevideo.com") &&
                    it != SITE_MANIFEST && it !in FORBIDDEN_CACHE_SITES
            }
            .distinct()
        val caches = (fromProfile + FALLBACK_CACHE_SITES).distinct().take(2)
        return listOf(
            ProbeSite(SITE_YOUTUBEI, 2),
            ProbeSite(SITE_MANIFEST, 2),
            ProbeSite("youtube.com", 1),
            ProbeSite("i.ytimg.com", 1),
        ) + caches.map { ProbeSite(it, 1) }
    }

    private fun currentProfile(app: Context): NetworkProfiles.Profile? =
        NetworkProfiles.loadAll(app)[NetworkProfiles.currentNetworkKey(app)]

    /**
     * Проба одного прогона: 1 соединение на узел через движок + RTT
     * (TCP+TLS+HTTP GET, замер D5) + ретрай 1 раз при отказе (§4.1).
     */
    private suspend fun probe(app: Context, ip: String, port: Int): List<ProbeItem> {
        val sites = probeSites(currentProfile(app))
        val first = SiteCheckUtils(ip, port).checkSitesDetailedAsync(
            sites = sites.map { it.site },
            requestsCount = 1,
            requestTimeout = PROBE_TIMEOUT_S,
            concurrentRequests = sites.size,
        ).associateBy { it.site }
        val failed = first.values.filter { it.successCount == 0 }
        val retry = if (failed.isEmpty()) emptyMap() else
            SiteCheckUtils(ip, port).checkSitesDetailedAsync(
                sites = failed.map { it.site },
                requestsCount = 1,
                requestTimeout = PROBE_TIMEOUT_S,
                concurrentRequests = failed.size,
            ).associateBy { it.site }

        return sites.map { probeSite ->
            val r1 = first[probeSite.site]
            val r2 = retry[probeSite.site]
            val okFirst = (r1?.successCount ?: 0) > 0
            val okRetry = (r2?.successCount ?: 0) > 0
            val rtt = when {
                okFirst -> r1!!.latencyMs
                okRetry -> r2!!.latencyMs
                else -> r1?.latencyMs ?: 0L
            }
            ProbeItem(probeSite.site, probeSite.weight, okFirst || okRetry, rtt)
        }
    }

    /** Результат пробы одного узла — для логов RTT-базы. */
    data class ProbeItem(
        val site: String,
        val weight: Int,
        val ok: Boolean,
        val rttMs: Long,
    )

    /**
     * D-4 (решение пользователя 2026-12-16) + D4fix/3: RTT-база профиля —
     * три пробы 6 доменов с паузой 5 с, на временном движке с уже
     * применённой стратегией-победителем. ПЕРВАЯ проба (прогрев сети и
     * движка после скана — в логе D-4 она же дала завышенную базу 3279 мс
     * при типичных 500–700) ОТБРАСЫВАЕТСЯ; база = медиана оставшихся проб
     * (медиана двух = среднее). Одна проба из трёх — используется, если
     * остальные не удались.
     *
     * D-5/1fix (2026-12-19): временный движок пробы живёт в ТОМ ЖЕ
     * процессе :native и слушает ТОТ ЖЕ порт, что и основной движок.
     * [NativeSession] рассчитан на одного владельца процесса (статический
     * CAS `processStarted`; `fail()` завершается `terminate()` ->
     * `killProcess(:native)`), поэтому коллизия пробы с активным/стартующим
     * движком убивала ЗДОРОВЫЙ движок — пользователь видел «Не удалось
     * запустить …» сразу после «Да» на карточке «обновить профиль?»
     * (D4fix/2), а повторные включения не шли, пока проба (~15-20 с)
     * держала порт. Отсюда правила:
     *  - движок активен/стартует ([ServiceManager.isEngineActive]) — проба
     *    НЕ запускается, база не пишется (0; [NetworkProfiles
     *    .updateRttBaseline] ноль не записывает);
     *  - старт движка запросили ВО ВРЕМЯ пробы — [ServiceManager] гасит
     *    пробу [abortProbe] и ждёт её завершения до старта.
     *  - экран выключен (устройство заблокировано, Doze) — проба НЕ
     *    запускается вовсе (D-5/1fix2): таймеры корутин и сетевые таймауты
     *    замирают под блокировкой, проба «растягивается» до разблокировки
     *    и держит контур «connect after run» — лог 2026-12-19: скан
     *    завершился под блокировкой, проба 10,5 минуты не сделала ни
     *    одной выборки (sample 1 только на SCREEN_ON), включение движка
     *    стояло за ней. База не пишется (0), включение движка идёт сразу.
     *    Блокировка ПОСРЕДИ пробы гасит остаток пробы (см. тело пробы).
     *
     * @return медиана RTT (мс) или 0 — проба не удалась/не запускалась.
     */
    suspend fun runBaselineProbe(context: Context): Long {
        val app = context.applicationContext
        if (TestService.isRunning || DiagnosticsService.isRunning) return 0
        if (ServiceManager.isEngineActive(app)) return 0
        // D-5/1fix2: под блокировкой/Doze проба замирает (таймеры корутин
        // и сетевые таймауты не срабатывают до пробуждения CPU) и держит
        // «connect after run» — см. KDoc выше. Не запускаем её вовсе:
        // база не пишется ([NetworkProfiles.updateRttBaseline] ноль не
        // записывает), автопилот сразу переходит к включению движка.
        if (!screenInteractive(app)) {
            Log.i(TAG, "Baseline probe skipped: screen off (device locked) — engine connect proceeds")
            return 0
        }
        var result = 0L
        probeRunning = true
        try {
            coroutineScope {
                // Отдельная дочерняя корутина: [abortProbe] гасит только
                // пробу, а не контекст вызывающего (у автопилота это
                // NonCancellable-finally TestService)
                val job = launch { result = probeEngineBaseline(app) }
                probeJob = job
                job.join()
            }
        } finally {
            probeRunning = false
            probeJob = null
        }
        return result
    }

    /** Тело пробы на временном движке (гейт-проверки — в [runBaselineProbe]). */
    private suspend fun probeEngineBaseline(app: Context): Long {
        var engine: NativeEngine? = null
        try {
            val (ip, port) = app.getPreferences().getProxyIpAndPort()
            val samples = mutableListOf<Long>()
            // D-5/1fix2: проба прервана блокировкой посреди выборок — флаг
            // объявлен ДО inner try, чтобы читаться после finally
            // (остановка движка пробы)
            var interrupted = false
            try {
                engine = NativeEngine(app, Mode.Proxy, foreground = false)
                engine.start(NativeEngine.configuration(app))
                delay(TEMP_ENGINE_WARMUP_MS)
                for (attempt in 0 until BASELINE_SAMPLES) {
                    if (samples.isNotEmpty()) delay(BASELINE_SAMPLE_GAP_MS)
                    // D-5/1fix2: блокировка посреди пробы (~15-20 с) — те
                    // же замирающие таймеры; остаток пробы гасим, база не
                    // пишется (как при штатной отмене), движок пробы
                    // остановится в finally ниже.
                    if (!screenInteractive(app)) {
                        Log.i(TAG, "Baseline probe interrupted: screen off mid-probe (device locked)")
                        interrupted = true
                        break
                    }
                    val items = probe(app, ip, port.toInt())
                    val median = medianOf(items.filter { it.ok }.map { it.rttMs })
                    if (median > 0) samples.add(median)
                    Log.i(TAG, "Baseline sample ${attempt + 1}/$BASELINE_SAMPLES: $median ms")
                }
            } finally {
                // NonCancellable: остановка движка пробы обязательна и при
                // отмене — иначе отменённая проба оставила бы процесс
                // :native с занятым портом
                withContext(NonCancellable) {
                    engine?.let { current ->
                        runCatching { current.stop() }
                            .onFailure { Log.e(TAG, "Failed to stop probe engine", it) }
                    }
                }
            }
            // Прервана блокировкой посреди пробы — база не пишется
            // (0), как при штатной отмене [abortProbe]
            if (interrupted) return 0
            val usable = if (samples.size >= 2) samples.drop(1) else samples
            return medianOf(usable)
        } catch (e: CancellationException) {
            // Штатная отмена ([abortProbe]) — движок уже остановлен выше
            Log.i(TAG, "Baseline probe aborted (engine start requested)")
            return 0
        } catch (e: Exception) {
            Log.e(TAG, "Baseline probe failed", e)
            return 0
        }
    }

    /** D-5/1fix2: активен ли экран (устройство не заблокировано). */
    private fun screenInteractive(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    private fun medianOf(values: List<Long>): Long {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
