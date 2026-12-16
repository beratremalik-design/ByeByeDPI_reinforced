package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.DiagnosticsService
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * D-4 (план v7.2 §4): «Здоровье сети v2» — веса + RTT + вердикты
 * BLOCKED/STALE. Строится поверх частичного фикса D-3 (invalidate()
 * при старте движка и при смене стратегии — не трогается).
 *
 * Проба (§4.1) — 6 критичных доменов с весами:
 * - youtubei.googleapis.com (вес 2) — API плеера, правило ТСПУ заточено
 *   под него;
 * - manifest.googlevideo.com (вес 2) — манифест видео;
 * - youtube.com (вес 1) — UI;
 * - i.ytimg.com (вес 1) — превью/ресурсы плеера;
 * - 2 cache-узла googlevideo ИЗ ПРОФИЛЯ СЕТИ (прошедшие у победителя
 *   последнего автоподбора; [NetworkProfiles.Profile.probe_cache]); без
 *   профиля — фиксированная пара [FALLBACK_CACHE_SITES] (решение
 *   пользователя 2026-12-16: o8ge + n8v6 — первые в эталонном списке,
 *   без истории блоков/флейков). Запрещённые планом §4.1 узлы
 *   (rr1---sn-8ph2xajvh-5xge, gufl) в пробу не попадают никогда.
 *
 * Каждому узлу: 1 соединение через движок + RTT (TCP+TLS+HTTP GET) +
 * ретрай 1 раз при отказе. Задержка после старта движка 4 с → 6 с;
 * при ручной пробе на временном движке прогрев 600 мс → 1500 мс.
 * Во время TestService/DiagnosticsService проба не запускается.
 *
 * Вердикты (§4.2):
 * - BLOCKED («Похоже, ТСПУ перенастроено… запустите автоподбор»): сумма
 *   весов отказавших (после ретрая) >= 3. Единичный отказ «фонового»
 *   домена баннера не даёт;
 * - STALE («Профиль сети устарел»): при отсутствии BLOCKED —
 *   (а) балл пробы ниже threshold_avg − 1 при отказах НЕ критичных
 *       узлов: балл считается по прошедшим узлам и отказавшим КРИТИЧНЫМ
 *       (вес 2) — отказ фоновых cache-узлов балл не портит (лечит
 *       хронические ложные срабатывания: D-3 «баннер 2/4 при 27/27»);
 *   (б) медиана RTT прошедших узлов >= 3× RTT-базы профиля (база пишется
 *       сразу после автоподбора — решение пользователя 2026-12-16);
 * - молчание = здоровье.
 *
 * D4fix/3 (решения пользователя по приёмке D-4):
 * - БАННЕР ЗДОРОВЬЯ показывается только В ТЕЧЕНИЕ МИНУТЫ после включения
 *   движка ([BANNER_WINDOW_MS], [withinStartupWindow]); вне окна вердикт
 *   автоматической пробы баннер не поднимает (ручная проба — в тосте).
 *   Мигание «по каждой одиночной пробе» исключено: автоматическая проба
 *   — одна на старт движка;
 * - АНТИ-«МАЯК» для ТСПУ: без всякой периодичности. Автоматическое
 *   обращение к доменам — ОДНА проба на старт движка (6–12 соединений
 *   с учётом ретрая, после прогрева 6 с); база после скана — три пробы
 *   с паузами ([runBaselineProbe]); остальное — только по явному
 *   действию пользователя;
 * - RTT-БАЗА: (1) после скана три пробы с паузой 5 с — первая (прогрев
 *   сети после скана; в логе D-4 база зафиксировалась завышенной —
 *   3279 мс при типичных 500–700) отбрасывается, база = медиана двух
 *   оставшихся ([runBaselineProbe]); (2) уточнение вниз: здоровая проба
 *   с медианой заметно ниже базы (>= 2×) переписывает базу меньшим
 *   значением, а при её отсутствии — создаёт (в [run]).
 *
 * Результаты пробы (домены, RTT) — строкой в шапки X2-отчётов
 * ([reportLine], план §4.1).
 */
object NetworkHealth {
    private const val TAG = "NetworkHealth"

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

    /** BLOCKED: сумма весов отказавших (после ретрая) >= порога (§4.2). */
    const val FAIL_WEIGHT_THRESHOLD = 3

    /** STALE (б): медиана RTT прошедших узлов >= базы × этот фактор. */
    private const val RTT_BASELINE_FACTOR = 3.0

    /** Таймаут одного соединения пробы, с (прежний P16). */
    private const val PROBE_TIMEOUT_S = 5L

    /** Прогрев движка перед пробой при старте: 4 с → 6 с (план §4.1). */
    private const val START_DELAY_MS = 6_000L

    /** Прогрев временного движка ручной пробы: 600 мс → 1500 мс (§4.1). */
    private const val TEMP_ENGINE_WARMUP_MS = 1_500L

    /**
     * D4fix/3 (решение пользователя): окно баннера здоровья — минута
     * после включения движка. Вердикт автоматической пробы поднимает
     * баннер только в этом окне; после — тишина (и обращений к доменам
     * больше нет — «не маяк» для ТСПУ).
     */
    const val BANNER_WINDOW_MS = 60_000L

    /** D4fix/3: база RTT после скана — число проб (первая отбрасывается). */
    private const val BASELINE_SAMPLES = 3

    /** D4fix/3: пауза между пробами базы, мс. */
    private const val BASELINE_SAMPLE_GAP_MS = 5_000L

    /** D4fix/3: момент последнего включения движка (epoch ms; 0 — нет). */
    private var engineStartedAt = 0L

    enum class Verdict { HEALTHY, BLOCKED, STALE_PROFILE }

    /** D-4: причина вердикта STALE — для разных текстов баннера. */
    enum class StaleCause { NONE, CRITICAL_SITE, RTT }

    /** D-4: результат пробы одного узла — для шапок X2-отчётов. */
    data class ProbeItem(
        val site: String,
        val weight: Int,
        val ok: Boolean,
        val rttMs: Long,
    )

    data class State(
        val running: Boolean = false,
        val passCount: Int = 0,
        val total: Int = 6,
        val verdict: Verdict = Verdict.HEALTHY,
        /** Момент завершения последней пробы (epoch ms); 0 — проб не было. */
        val checkedAt: Long = 0,
        /** D-4: сумма весов отказавших узлов (после ретрая). */
        val failWeight: Int = 0,
        /** D-4: медиана RTT прошедших узлов, мс (0 — не измерялась). */
        val medianRtt: Long = 0,
        /** D-4: RTT-база профиля, мс (0 — базы нет). */
        val baseline: Double = 0.0,
        /** D-4: причина STALE (NONE при HEALTHY/BLOCKED). */
        val staleCause: StaleCause = StaleCause.NONE,
        /** D-4: поузловые результаты пробы (шапка X2). */
        val items: List<ProbeItem> = emptyList(),
    )

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scheduledJob: Job? = null

    /**
     * D-3 (сохраняется в D-4): сброс ПОСЛЕДНЕЙ пробы (вердикта и счёта).
     * Проба относится к конкретному запуску движка с конкретной стратегией;
     * без сброса баннер показывал устаревший вердикт прежней стратегии.
     * Вызывается: при старте движка и при смене активной строки
     * автоподбором/уведомлением. До свежей пробы действует правило
     * «молчание — здоровье».
     */
    fun invalidate() {
        scheduledJob?.cancel()
        mutableState.value = State()
    }

    /**
     * Крюк после успешного старта движка: сброс устаревшей пробы и
     * отложенная тихая проба (задержка 6 с — план §4.1; попадает в окно
     * баннера D4fix/3). Диагностические прогоны глушат её ([run] вернёт
     * null — но сброс уже выполнен, старый вердикт не висит).
     */
    fun onEngineStarted(context: Context) {
        val app = context.applicationContext
        engineStartedAt = System.currentTimeMillis()
        invalidate()
        scheduledJob = scope.launch {
            delay(START_DELAY_MS)
            try {
                run(app, allowTemporaryEngine = false)
            } catch (e: Exception) {
                Log.w(TAG, "Scheduled health probe failed", e)
            }
        }
    }

    /**
     * D4fix/3: верно ли окно баннера — минута после включения движка.
     * false — вердикт автоматической пробы баннер не поднимает
     * (ручная проба по-прежнему информирует тостом).
     */
    fun withinStartupWindow(): Boolean {
        if (engineStartedAt <= 0) return false
        return System.currentTimeMillis() - engineStartedAt <= BANNER_WINDOW_MS
    }

    /** D4fix/3: сколько осталось до конца окна баннера (мс; 0 — окно закрыто). */
    fun startupWindowRemainingMs(): Long {
        if (engineStartedAt <= 0) return 0
        val remaining = BANNER_WINDOW_MS - (System.currentTimeMillis() - engineStartedAt)
        return if (remaining > 0) remaining else 0
    }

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
     * Проба сейчас (мануальный вызов и отложенный старт).
     * @param allowTemporaryEngine true — при выключенном движке поднять
     * временный Proxy (как QuickProbe); для авто-пробы после старта —
     * false (движок уже должен быть жив; исчез — тихо пропустить).
     * @param publishState false — проба не публикует состояние (баннер не
     * показывается): базовый прогиб для RTT-базы после автоподбора.
     * @return состояние после пробы или null (движка нет / идёт тест).
     */
    suspend fun run(
        context: Context,
        allowTemporaryEngine: Boolean = true,
        publishState: Boolean = true,
    ): State? {
        val app = context.applicationContext
        if (TestService.isRunning || DiagnosticsService.isRunning) {
            Log.i(TAG, "Health probe skipped: diagnostics in progress")
            return null
        }
        if (publishState) mutableState.value = State(running = true)
        try {
            val (ip, port) = app.getPreferences().getProxyIpAndPort()
            var engine: NativeEngine? = null
            val items = try {
                val engineAlive = appStatus.first == AppStatus.Running ||
                    NativeEngine.running(app) != null
                if (!engineAlive) {
                    if (!allowTemporaryEngine) {
                        Log.i(TAG, "Health probe skipped: engine is gone")
                        return null
                    }
                    engine = NativeEngine(app, Mode.Proxy, foreground = false)
                    engine.start(NativeEngine.configuration(app))
                    delay(TEMP_ENGINE_WARMUP_MS)
                }
                probe(app, ip, port.toInt())
            } finally {
                engine?.let { current ->
                    runCatching { current.stop() }
                        .onFailure { Log.e(TAG, "Failed to stop probe engine", it) }
                }
            }
            val passed = items.filter { it.ok }
            val failWeight = items.filter { !it.ok }.sumOf { it.weight }
            val median = medianOf(passed.map { it.rttMs })
            val profile = currentProfile(app)
            val baseline = profile?.rtt_baseline ?: 0.0
            val threshold = profile?.threshold_avg ?: 0.0
            val (verdict, staleCause) = verdictFor(failWeight, items, baseline, threshold)
            val state = State(
                running = false,
                passCount = passed.size,
                total = items.size,
                verdict = verdict,
                checkedAt = System.currentTimeMillis(),
                failWeight = failWeight,
                medianRtt = median,
                baseline = baseline,
                staleCause = staleCause,
                items = items,
            )
            if (publishState) mutableState.value = state
            Log.i(TAG, "Health probe: $failWeight failWeight, $median ms median, verdict=$verdict" +
                (if (staleCause != StaleCause.NONE) " ($staleCause)" else ""))
            // D4fix/3: уточнение RTT-базы вниз — здоровая проба с медианой
            // заметно ниже базы (>= 2×) лечит завышенную базу (в логе D-4
            // база 3279 мс при типичных 500–700); при отсутствии базы
            // здоровая проба её создаёт. File IO — вне главного потока.
            if (verdict == Verdict.HEALTHY && median > 0) {
                val shouldRefine = baseline <= 0.0 || median < (baseline / 2).roundToInt()
                if (shouldRefine) {
                    withContext(Dispatchers.IO) {
                        NetworkProfiles.updateRttBaseline(app, median)
                    }
                    Log.i(TAG, "RTT baseline refined: ${baseline.roundToInt()} -> $median ms")
                }
            }
            return state
        } catch (e: Exception) {
            if (publishState) mutableState.value = State(checkedAt = System.currentTimeMillis())
            Log.e(TAG, "Health probe failed", e)
            return null
        }
    }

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

    /**
     * Вердикты (§4.2):
     * - BLOCKED: сумма весов отказавших (после ретрая) >= 3;
     * - STALE (а): балл пробы ниже threshold_avg − 1 при отказах НЕ
     *   критичных узлов — балл = прошедшие веса / (прошедшие + отказавшие
     *   критичные веса) × 27, отказ фоновых cache-узлов балл не портит;
     * - STALE (б): медиана RTT прошедших узлов >= 3× RTT-базы (база > 0);
     * - иначе HEALTHY (молчание — здоровье).
     */
    private fun verdictFor(
        failWeight: Int,
        items: List<ProbeItem>,
        baseline: Double,
        threshold: Double,
    ): Pair<Verdict, StaleCause> {
        if (failWeight >= FAIL_WEIGHT_THRESHOLD) return Verdict.BLOCKED to StaleCause.NONE

        // STALE (а) — «балл пробы ниже threshold_avg − 1 при отказах НЕ
        // критичных узлов»: отказавшие фоновые (вес 1) узлы исключаются
        // из базы балла — их отказ балл не портит (лечит хронические
        // ложные срабатывания: D-3 «баннер 2/4 при стратегии 27/27»).
        // Балл проваливается только при отказе критичного узла (вес 2):
        // 6/8 × 27 = 20.25 < порога.
        val failedCacheWeight = items.filter { !it.ok && it.weight == 1 }.sumOf { it.weight }
        val passedWeight = items.filter { it.ok }.sumOf { it.weight }
        val basis = passedWeight + items.filter { !it.ok && it.weight == 2 }.sumOf { it.weight }
        if (threshold > 0 && basis > 0) {
            val score27 = passedWeight.toDouble() / basis * 27.0
            if (score27 < threshold - NetworkProfiles.STALE_MARGIN) {
                return Verdict.STALE_PROFILE to StaleCause.CRITICAL_SITE
            }
        }
        if (baseline > 0) {
            val median = medianOf(items.filter { it.ok }.map { it.rttMs })
            if (median > 0 && median >= (baseline * RTT_BASELINE_FACTOR).roundToInt()) {
                return Verdict.STALE_PROFILE to StaleCause.RTT
            }
        }
        return Verdict.HEALTHY to StaleCause.NONE
    }

    /**
     * D-4 (решение пользователя 2026-12-16) + D4fix/3: RTT-база профиля —
     * три пробы 6 доменов с паузой 5 с, на временном движке с уже
     * применённой стратегией-победителем. ПЕРВАЯ проба (прогрев сети и
     * движка после скана — в логе D-4 она же дала завышенную базу 3279 мс
     * при типичных 500–700) ОТБРАСЫВАЕТСЯ; база = медиана оставшихся проб
     * (медиана двух = среднее). Одна проба из трёх — используется, если
     * остальные не удались. Не публикует состояние (баннер не
     * показывается) и не сбрасывает последнюю пробу.
     * @return медиана RTT (мс) или 0 — проба не удалась (база не пишется).
     */
    suspend fun runBaselineProbe(context: Context): Long {
        val app = context.applicationContext
        if (TestService.isRunning || DiagnosticsService.isRunning) return 0
        return try {
            val (ip, port) = app.getPreferences().getProxyIpAndPort()
            var engine: NativeEngine? = null
            val samples = mutableListOf<Long>()
            try {
                engine = NativeEngine(app, Mode.Proxy, foreground = false)
                engine.start(NativeEngine.configuration(app))
                delay(TEMP_ENGINE_WARMUP_MS)
                repeat(BASELINE_SAMPLES) { attempt ->
                    if (samples.isNotEmpty()) delay(BASELINE_SAMPLE_GAP_MS)
                    val items = probe(app, ip, port.toInt())
                    val median = medianOf(items.filter { it.ok }.map { it.rttMs })
                    if (median > 0) samples.add(median)
                    Log.i(TAG, "Baseline sample ${attempt + 1}/$BASELINE_SAMPLES: $median ms")
                }
            } finally {
                engine?.let { current ->
                    runCatching { current.stop() }
                        .onFailure { Log.e(TAG, "Failed to stop probe engine", it) }
                }
            }
            val usable = if (samples.size >= 2) samples.drop(1) else samples
            medianOf(usable)
        } catch (e: Exception) {
            Log.e(TAG, "Baseline probe failed", e)
            0
        }
    }

    /**
     * D-4 (план §4.1): результаты последней пробы — строкой в шапку
     * X2-отчётов. null — проб ещё не было (строка не печатается).
     * Вердикты и единицы фиксированы (отчёты — протокол эксперимента).
     */
    fun reportLine(context: Context): String? {
        val state = mutableState.value
        if (state.checkedAt <= 0 || state.items.isEmpty()) return null
        val ms = context.getString(R.string.diag_ms)
        val time = SimpleDateFormat("HH:mm", Locale.ENGLISH).format(Date(state.checkedAt))
        val verdict = when (state.verdict) {
            Verdict.BLOCKED -> "BLOCKED"
            Verdict.STALE_PROFILE -> "STALE"
            Verdict.HEALTHY -> "OK"
        }
        val baseline = if (state.baseline > 0)
            ", ${context.getString(R.string.diag_health_baseline)} ${state.baseline.roundToInt()} $ms"
        else ""
        val body = state.items.joinToString("; ") {
            "${it.site}=" + (if (it.ok) "OK" else "FAIL") + " ${it.rttMs} $ms"
        }
        return "${context.getString(R.string.diag_health_last, time)}: $verdict, " +
            "${state.passCount}/${state.total}, " +
            "${context.getString(R.string.diag_health_failweight)} $state.failWeight, " +
            "${context.getString(R.string.diag_health_median)} $state.medianRtt $ms$baseline; $body"
    }

    private fun medianOf(values: List<Long>): Long {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
