package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.edit
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.LegacyStrategyPack
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.generator.x2.X2ParseResult
import io.github.romanvht.byedpi.generator.x2.X2ResultAssembler
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.NativeEngineGate
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * U7: движок «Тест-диагностика-X2».
 *
 * Два сценария (уточнения пользователя 2026-11-27):
 *
 * 1. Одиночная выбранная стратегия (кнопка «Тест-диагностика-X2 выбранной
 *    стратегии»): окружение + контрастный тест «напрямую» определяются
 *    ОДИН раз, затем выбранная стратегия прогоняется дважды; каждый
 *    запуск = чекер (27 доменов) + проба старта видео (6 доменов) +
 *    DNS-тайминг, с метками «Стратегия A1 — запуск 1/2». Между запусками
 *    движок перезапускается (свежее рукопожатие); сравнение баллов двух
 *    прогонов — сигнал адаптации ТСПУ к стратегии.
 *
 * 2. Полный пак (кнопка «Тест-диагностика-X2 полного пака стратегий»):
 *    все 30 стратегий, каждая ×2, в каждом прогоне — полные результаты
 *    по доменам; экспресс-набор (окружение/напрямую) НЕ применяется.
 *
 * Приватность: никаких IMEI/гео/SSID; модель устройства в отчёт больше
 * не попадает (решение пользователя 2026-11-27); стратегия пака — только
 * код A1..C10. Язык отчёта — русский (решение №4). Сеть движок не
 * покидает: только локальный txt-отчёт.
 */
object DiagnosticsEngine {
    private const val TAG = "DiagnosticsEngine"

    /** Домены контрастного теста «напрямую». */
    private val DIRECT_SITES = listOf(
        "youtube.com",
        "googleapis.com",
        "ya.ru",
    )

    /** Кэш-узлы googlevideo = хронические флейки (§2.4 паспорта). */
    private const val FLAKY_MARKER = "googlevideo.com"

    /** Заголовок отчётов — фирменное имя без суффиксов (решение 2026-11-27). */
    private const val REPORT_BRAND = "ByeByeDPI-REINFORCED"

    // =====================================================================
    //  X2 одиночной выбранной стратегии
    // =====================================================================

    /**
     * @param command   сырая строка стратегии ({sni} подставлен вызывающим)
     * @param displayCode  «A1» для пака или «своя стратегия»
     * @param sourceLabel  «выбрана вручную» / «своя (пользовательская)»
     * @param isCustom  true = пользовательская стратегия (метки «Своя
     *   стратегия — запуск N»)
     * @param useRunningEngine true = проверки идут через уже запущенный
     *   движок (его стратегия совпадает с выбранной); false = временный
     *   Proxy-движок поднимается на каждый запуск.
     * @return готовый текст отчёта (сохраняет вызывающий код).
     */
    suspend fun runX2Single(
        context: Context,
        command: String,
        displayCode: String,
        sourceLabel: String,
        isCustom: Boolean,
        useRunningEngine: Boolean,
        onProgress: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val prefs = app.getPreferences()
        val sb = StringBuilder()
        val (ip, port) = prefs.getProxyIpAndPort()
        val timeout = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5).coerceAtLeast(1)
        DomainListUtils.syncLists(app)
        val sites = DomainListUtils.getActiveDomains(app).toList()

        // P9: если тумблер «Рандомизация» включён — сессия стратегии случайна.
        // Временный движок: свежий seed на весь тест (оба прогона — одна строка,
        // сравнение прогонов остаётся честным); работающий движок уже стартовал
        // со своей сессионной строкой — берём его сохранённый seed. Seed в
        // заголовке позволяет восстановить строку байт-в-байт (§2.3 спеки).
        val chaosEnabled = prefs.getBoolean(StrategyChaos.KEY_ENABLED, false)
        var chaosSeed: String? = null
        var effectiveCommand = command
        if (chaosEnabled) {
            if (useRunningEngine) {
                chaosSeed = prefs.getString(StrategyChaos.KEY_LAST_SEED, null)
            } else {
                val seed = SecureRandom().nextLong()
                val applied = StrategyRandomizer.apply(command, seed)
                if (applied.ok) {
                    effectiveCommand = applied.strategy
                    chaosSeed = seed.toString()
                    prefs.edit { putString(StrategyChaos.KEY_LAST_SEED, chaosSeed) }
                } else {
                    Log.w(TAG, "chaos: randomization failed (${applied.error}) — template used as is")
                }
            }
        }
        // Отчёт фиксированно на русском (решение №4) — как autopilotStateRu.
        val displayLabel = if (chaosSeed != null) "$displayCode+chaos" else displayCode

        // --- 1. Окружение — один раз перед прогонами ---
        onProgress.invoke(app.getString(R.string.diag_progress_env))
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.ENGLISH)
        val network = describeNetwork(app)
        val quicBlock = prefs.getBoolean("byedpi_block_quic", false)
        val (status, mode) = appStatus
        val engineLine = if (useRunningEngine) {
            (if (mode == Mode.VPN) app.getString(R.string.diag_engine_vpn)
            else app.getString(R.string.diag_engine_proxy)) + uptimeSuffix(app)
        } else {
            app.getString(R.string.diag_engine_temp)
        }

        sb.appendLine("== $REPORT_BRAND :: ${app.getString(R.string.diag_x2_title_single)} ==")
        sb.appendLine(app.getString(R.string.diag_warning))
        sb.appendLine("${app.getString(R.string.diag_time)}: ${timeFmt.format(Date())}")
        sb.appendLine("${app.getString(R.string.diag_app)}: ${BuildConfig.VERSION_NAME}, " +
            app.getString(
                R.string.diag_pack_versions,
                DefaultStrategyPack.VERSION, DefaultStrategyPack.PACK.size,
                LegacyStrategyPack.VERSION, LegacyStrategyPack.PACK.size,
            ))
        // Модель устройства НЕ печатается (решение пользователя 2026-11-27)
        sb.appendLine("${app.getString(R.string.diag_android)}: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("${app.getString(R.string.diag_network)}: $network")
        // D-2 (план v7.2 §3.2/§3.4): метод идентификации сети и результат
        // самопроверки записи filesDir — строка окружения. SSID/отпечаток
        // НЕ печатаются (приватность отчётов, решение 2026-11-27): только
        // метод и наличие профиля.
        sb.appendLine(
            "${app.getString(R.string.diag_network_method)}: " +
                NetworkProfiles.describeNetworkForDiagnostics(app)
        )
        sb.appendLine(
            "${app.getString(R.string.diag_filesdir_check)}: " +
                StorageSelfCheck.describe(app)
        )
        // D4fix/5: строка «Здоровье (последняя проба)» в шапке X2-отчёта
        // удалена вместе с пробой доменов — скорость сети теперь измеряет
        // пассивный монитор ([TrafficMonitor]), проб в NetworkHealth больше нет.
        val provider = prefs.getStringNotNull("diagnostic_provider", "").trim()
        if (provider.isNotEmpty()) {
            sb.appendLine("${app.getString(R.string.diag_provider)}: $provider (${app.getString(R.string.diag_provider_manual)})")
        }
        // D-4/3 (план §5): полная DNS-метка в шапке — системный Частный DNS
        // (режим off/opportunistic/secure + specifier) И DNS приложения.
        // Заменяет условную строку P11/4 (только DNS приложения в VPN без
        // Частного DNS) и отдельную строку «Приватный DNS» — метка
        // печатается ВСЕГДА, одной строкой
        sb.appendLine("DNS: ${NetworkProfiles.describeSystemDns(app)}")
        sb.appendLine("$engineLine; ${app.getString(R.string.diag_quic)}: ${onOff(app, quicBlock)}")
        // P11: режим резолвинга целей ядром (КОНФИГУРАЦИЯ; вставка --doh
        // происходит на рабочем старте, прогоны X2 идут мимо неё —
        // эталонные). Fallback на getaddrinfo выполняет само ядро при
        // неудаче (виден только в логе ядра).
        sb.appendLine(
            "DoH: " + if (DnsOverHttps.isEnabled(prefs))
                "ON (${DnsOverHttps.endpoint(prefs)})"
            else
                "OFF (плейнтекст UDP53)"
        )
        sb.appendLine("${app.getString(R.string.diag_strategy)}: $displayLabel ($sourceLabel)")
        // B (план 2027-01-01 §2): строка команды — ТОЛЬКО для своей стратегии
        // (isCustom), в раскрытом виде: {sni} уже подставлен вызывающим
        // (DiagnosticsActivity.runSingle). Для кодов пака строка не печатается.
        customCommandLine(app, isCustom, command)?.let { sb.appendLine(it) }
        if (chaosSeed != null) {
            sb.appendLine("Рандомизация: ON, seed=$chaosSeed")
        }
        // P10: kernel-джиттер — вставляется на РАБОЧЕМ старте движка;
        // временные движки одиночного X2 идут вторым конструктором
        // ByeDpiProxyCmdPreferences (мимо вставки) — эталонность прогонов
        // сохраняется. Значения — из StrategyChaos.KERNEL_ARGS.
        if (StrategyChaos.isKernelEnabled(prefs)) {
            sb.appendLine("Джиттер ядра: ON (split±${StrategyChaos.KERNEL_SPLIT_JITTER}, " +
                "ttl ${StrategyChaos.KERNEL_FAKE_TTL_MIN}..${StrategyChaos.KERNEL_FAKE_TTL_MAX}, " +
                "tlsrec±${StrategyChaos.KERNEL_TLSREC_JITTER}, pool:conn; вставка на рабочем старте)")
        }
        sb.appendLine("${app.getString(R.string.diag_autopilot)}: ${autopilotStateRu(app)}")
        val note = prefs.getStringNotNull("diagnostic_note", "").trim()
        if (note.isNotEmpty()) {
            sb.appendLine("${app.getString(R.string.diag_note)}: $note")
        }

        // --- 2. Контрастный тест «напрямую» — один раз ---
        onProgress.invoke(app.getString(R.string.diag_progress_direct))
        val applistType = prefs.getStringNotNull("applist_type", "disable")
        val selectedApps = prefs.getSelectedApps()
        val selfInWhitelist = applistType == "whitelist" && selectedApps.contains(app.packageName)
        sb.appendLine()
        sb.appendLine("— ${app.getString(R.string.diag_direct_title)} —")
        if (selfInWhitelist) {
            sb.appendLine(app.getString(R.string.diag_direct_via_tunnel))
        }
        val direct = directTest()
        sb.appendLine(direct.joinToString(" | ") { "${it.site}: ${fmtDirect(app, it)}" })
        sb.appendLine("→ ${directVerdict(app, direct)}")

        // --- 3. Два прогона выбранной стратегии ---
        val scores = mutableListOf<Int>()
        val total = sites.size
        for (run in 1..2) {
            // D-4/2 (план §6): скан-бюджет — распространяется на все прогоны
            // диагностики (W-R4); «Остановить» = прекращение как по кнопке
            // «Стоп» (данные не сохраняются)
            if (!ScanBudget.gate(app)) throw ScanBudgetStoppedException("scan budget: остановлен пользователем или истёк таймаут ответа")
            onProgress.invoke(runLabel(app, displayLabel, isCustom, run))
            sb.appendLine()
            sb.appendLine("— ${runLabel(app, displayLabel, isCustom, run)} —")
            if (!useRunningEngine) {
                // K1b (этап 3): временный движок — через общий на процесс
                // шлюз [NativeEngineGate]: два временных движка в одном
                // :native-процессе недопустимы (одна нативная сессия).
                // Занятость шлюза → [EngineBusyException] (fail-fast —
                // ошибка прогона, НЕ отмена). Создание, проверки и
                // ОСТАНОВКА движка — внутри шлюза.
                NativeEngineGate.withTemporaryEngine {
                    var engine: NativeEngine? = null
                    try {
                        engine = NativeEngine(app, Mode.Proxy, foreground = false)
                        engine.start(testConfiguration(app, effectiveCommand, ip, port.toInt()))
                        delay(600)
                        scores.add(appendChecks(app, sb, ip, port.toInt(), timeout, sites))
                    } finally {
                        withContext(NonCancellable) {
                            engine?.let { current ->
                                runCatching { current.stop() }
                                    .onFailure { Log.e(TAG, "Failed to stop X2 engine", it) }
                            }
                        }
                    }
                }
            } else {
                scores.add(appendChecks(app, sb, ip, port.toInt(), timeout, sites))
            }
            if (run == 1) delay(1500) // пауза между прогонами (§6)
        }

        // --- 4. Сравнение прогонов — сигнал адаптации ТСПУ ---
        sb.appendLine()
        sb.appendLine("— ${app.getString(R.string.diag_compare_title)} —")
        sb.appendLine(
            app.getString(R.string.diag_compare_scores, scores.getOrElse(0) { 0 }, total, scores.getOrElse(1) { 0 }, total)
        )
        val verdict = when {
            scores.size < 2 -> app.getString(R.string.diag_adapt_incomplete)
            scores[1] < scores[0] -> app.getString(R.string.diag_adapt_worse)
            scores[1] == scores[0] -> app.getString(R.string.diag_adapt_same)
            else -> app.getString(R.string.diag_adapt_better)
        }
        sb.appendLine("→ $verdict")

        sb.appendLine()
        sb.appendLine(app.getString(R.string.diag_footer))
        sb.toString()
    }

    // =====================================================================
    //  Структурированный X2-бенчмарк генератора (K2, этап 5)
    // =====================================================================

    /**
     * Структурированный X2-прогон ДЛЯ ГЕНЕРАТОРА (K2, этап 5): возвращает
     * [X2ParseResult] напрямую из сырых чисел через [X2ResultAssembler] —
     * БЕЗ парсинга локализованного текста отчёта (оценки не зависят от
     * языка интерфейса) и БЕЗ человекочитаемой шапки/сравнения прогонов.
     *
     * Отличия от [runX2Single] (ручной UI не затронут — его сигнатура и
     * формат отчёта прежние):
     * - НЕ собирается шапка отчёта (сеть/StorageSelfCheck/NetworkProfiles/
     *   DoH/автопилот — для fitness не нужны);
     * - НЕ выполняется контрастный directTest() (результат в fitness
     *   не используется);
     * - НЕ выполняются DNS-тайминги (dnsMedianMs в fitness не входит —
     *   грилинг B2/B3; dnsMedianMs = null в сборке даёт partial=true,
     *   что для генератора НЕ ошибка парсинга — критерий несостоявшегося
     *   прогона: https == null / total <= 0);
     * - БЕЗ delay(600) после старта: [NativeEngine.start] ждёт
     *   awaitStarted() — STARTED уходит только после успешного
     *   SOCKS-рукопожатия (NativeSession.awaitProxy);
     * - chaos: [StrategyRandomizer] применяется при включённом тумблере
     *   (критерий 10), seed — на вызов, в общие prefs НЕ пишется
     *   (генератор не трогает глобальное состояние — этап 9);
     * - скан-бюджет ([ScanBudget.gate]) и общий шлюз временного движка
     *   ([NativeEngineGate]) — как в ручном X2;
     * - rawLog — пустой ([includeReport] не добавляет текст в кэш:
     *   приватность §9); problems — русские описания для логов.
     *
     * @param runs число прогонов (2 — стандарт, совместимо с текущими
     *        оценками; 1 — черновая оценка, stability = null → фактор 1.0).
     * @param interRunPauseMs пауза между прогонами (1500 — сопоставимо
     *        с ручным X2; 0 — без паузы).
     */
    suspend fun runX2Benchmark(
        context: Context,
        command: String,
        runs: Int = 2,
        interRunPauseMs: Long = 1500,
    ): X2ParseResult = withContext(Dispatchers.IO) {
        require(runs in 1..4) { "runs $runs вне 1..4" }
        val app = context.applicationContext
        val prefs = app.getPreferences()
        val (ip, port) = prefs.getProxyIpAndPort()
        val timeout = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5).coerceAtLeast(1)
        DomainListUtils.syncLists(app)
        val sites = DomainListUtils.getActiveDomains(app).toList()

        // Chaos (критерий 10): случайная строка на вызов; seed только в
        // лог — KEY_LAST_SEED не пишем (генератор не пишет глобальное
        // состояние, этап 9).
        var effectiveCommand = command
        if (prefs.getBoolean(StrategyChaos.KEY_ENABLED, false)) {
            val seed = SecureRandom().nextLong()
            val applied = StrategyRandomizer.apply(command, seed)
            if (applied.ok) {
                effectiveCommand = applied.strategy
                Log.i(TAG, "benchmark chaos: applied, seed=$seed")
            } else {
                Log.w(TAG, "benchmark chaos: randomization failed (${applied.error}) — template used as is")
            }
        }

        val runResults = ArrayList<X2ResultAssembler.RunData>(runs)
        for (run in 1..runs) {
            // D-4/2 (план §6): скан-бюджет — на все прогоны диагностики.
            if (!ScanBudget.gate(app)) {
                throw ScanBudgetStoppedException(
                    "scan budget: остановлен пользователем или истёк таймаут ответа",
                )
            }
            // K1b (этап 3): временный движок — через общий шлюз; создание,
            // проверки и остановка — внутри шлюза.
            NativeEngineGate.withTemporaryEngine {
                var engine: NativeEngine? = null
                try {
                    engine = NativeEngine(app, Mode.Proxy, foreground = false)
                    engine.start(testConfiguration(app, effectiveCommand, ip, port.toInt()))
                    val checker = SiteCheckUtils(ip, port.toInt()).checkSitesDetailedAsync(
                        sites = sites,
                        requestsCount = 1,
                        requestTimeout = timeout,
                        concurrentRequests = 12,
                    )
                    val probe = SiteCheckUtils(ip, port.toInt()).checkSitesDetailedAsync(
                        sites = QuickProbe.SITES,
                        requestsCount = 1,
                        requestTimeout = timeout,
                        concurrentRequests = QuickProbe.SITES.size,
                    )
                    // D-4/2: учёт соединений — чекер + проба старта видео.
                    ScanBudget.add(app, sites.size + QuickProbe.SITES.size)
                    runResults.add(
                        X2ResultAssembler.RunData(
                            runNo = run,
                            score = checker.sumOf { it.successCount },
                            total = sites.size,
                            medianMs = median(checker.map { it.latencyMs }),
                            probeOk = probe.count { it.successCount == it.totalCount },
                            probeTotal = QuickProbe.SITES.size,
                            dnsMedianMs = null,
                        ),
                    )
                } finally {
                    withContext(NonCancellable) {
                        engine?.let { current ->
                            runCatching { current.stop() }
                                .onFailure { Log.e(TAG, "Failed to stop benchmark engine", it) }
                        }
                    }
                }
            }
            if (run < runs && interRunPauseMs > 0) delay(interRunPauseMs)
        }
        X2ResultAssembler.assemble(runResults, rawLog = "")
    }

    // =====================================================================
    //  X2 полного пака (30 стратегий × 2 прогона)
    // =====================================================================

    /**
     * Все 30 стратегий, каждая ×2 прогона, в каждом прогоне — полные
     * результаты по доменам. Экспресс-набор (окружение/напрямую) для
     * полного пака НЕ применяется (решение пользователя 2026-11-27).
     *
     * @param onRunEvent W1: структурный прогресс «стратегия N из 30,
     *   прогон r из 2» — для уведомления сервиса и баннера главного
     *   экрана (стратегия по порядку пака, 1-базная).
     * @return готовый текст отчёта (сохраняет вызывающий код).
     */
    suspend fun runX2FullPack(
        context: Context,
        onProgress: (String) -> Unit,
        onRunEvent: ((strategyOrdinal: Int, strategyTotal: Int, run: Int, runTotal: Int) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val prefs = app.getPreferences()
        val sb = StringBuilder()
        val (ip, port) = prefs.getProxyIpAndPort()
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val timeout = prefs.getLongStringNotNull("byedpi_proxytest_timeout", 5).coerceAtLeast(1)
        DomainListUtils.syncLists(app)
        val sites = DomainListUtils.getActiveDomains(app).toList()
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.ENGLISH)

        sb.appendLine("== $REPORT_BRAND :: ${app.getString(R.string.diag_x2_title_fullpack)} ==")
        sb.appendLine(app.getString(R.string.diag_warning))
        sb.appendLine("${app.getString(R.string.diag_time)}: ${timeFmt.format(Date())}")
        sb.appendLine("${app.getString(R.string.diag_app)}: ${BuildConfig.VERSION_NAME}, " +
            app.getString(
                R.string.diag_pack_versions,
                DefaultStrategyPack.VERSION, DefaultStrategyPack.PACK.size,
                LegacyStrategyPack.VERSION, LegacyStrategyPack.PACK.size,
            ))
        sb.appendLine("${app.getString(R.string.diag_android)}: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("${app.getString(R.string.diag_network)}: ${describeNetwork(app)}")
        // D-4/3 (план §5): полная DNS-метка в шапке полного пака
        // (ДОБАВЛЕНИЕ строки, методика та же — план §11)
        sb.appendLine("DNS: ${NetworkProfiles.describeSystemDns(app)}")
        // D4fix/5: строка «Здоровье (последняя проба)» в шапке полного
        // пака удалена вместе с пробой доменов (см. выше).
        val provider = prefs.getStringNotNull("diagnostic_provider", "").trim()
        if (provider.isNotEmpty()) {
            sb.appendLine("${app.getString(R.string.diag_provider)}: $provider (${app.getString(R.string.diag_provider_manual)})")
        }
        val note = prefs.getStringNotNull("diagnostic_note", "").trim()
        if (note.isNotEmpty()) {
            sb.appendLine("${app.getString(R.string.diag_note)}: $note")
        }
        // P11: режим резолвинга целей ядром — конфигурация (см. одиночный X2)
        sb.appendLine(
            "DoH: " + if (DnsOverHttps.isEnabled(prefs))
                "ON (${DnsOverHttps.endpoint(prefs)})"
            else
                "OFF (плейнтекст UDP53)"
        )
        sb.appendLine(app.getString(R.string.diag_x2_fullpack_rules))
        sb.appendLine()

        // D-3: полный прогон — ПРЕЖНИЙ пак 30 (LegacyStrategyPack): решение
        // пользователя — зашифрованные 30 стратегий остались только для
        // режима «Диагностика»; стандартный автоподбор идёт по паку S.
        // D-5/1 (ОВ-4): баллы всех стратегий собираются в снимок для
        // карточки «Диагностический список» хаба «Режимы».
        val packScores = HashMap<String, Int>()
        LegacyStrategyPack.PACK.forEachIndexed { index, rawCmd ->
            val code = StrategyCodes.legacyCodeFor(index)
            val command = rawCmd.replace("{sni}", "\"$sni\"")
            for (run in 1..2) {
                // D-4/2 (план §6): скан-бюджет — на все прогоны диагностики
                // (W-R4); при отказе продолжения эталонный прогон прекращается
                // как по кнопке «Стоп» (данные не сохраняются). При набранном
                // пороге БЕЗ подтверждения прогон не меняет таймингов:
                // врата стоят только МЕЖДУ прогонами
                if (!ScanBudget.gate(app)) throw ScanBudgetStoppedException("scan budget: остановлен пользователем или истёк таймаут ответа")
                onRunEvent?.invoke(index + 1, LegacyStrategyPack.PACK.size, run, 2)
                val label = app.getString(R.string.diag_run_label, code, run)
                onProgress.invoke(label)
                sb.appendLine("— $label —")
                // K1b (этап 3): временный движок — через общий на процесс
                // шлюз [NativeEngineGate] (как в runX2Single); занятость —
                // EngineBusyException → ERROR-строка отчёта (существующий
                // catch), движок владельца не затрагивается.
                NativeEngineGate.withTemporaryEngine {
                    var engine: NativeEngine? = null
                    try {
                        engine = NativeEngine(app, Mode.Proxy, foreground = false)
                        engine.start(testConfiguration(app, command, ip, port.toInt()))
                        delay(600)
                        val started = System.currentTimeMillis()
                        val results = SiteCheckUtils(ip, port.toInt())
                            .checkSitesDetailedAsync(
                                sites = sites,
                                requestsCount = 1,
                                requestTimeout = timeout,
                                concurrentRequests = 12,
                            )
                        val score = results.sumOf { it.successCount }
                        // D-5/1 (ОВ-4): лучший балл из двух прогонов X2 — в снимок
                        val prevBest = packScores[code] ?: -1
                        if (score > prevBest) packScores[code] = score
                        // D-4/2 (план §6): учёт соединений диагностики (W-R4)
                        ScanBudget.add(app, sites.size)
                        val seconds = (System.currentTimeMillis() - started) / 1000.0
                        sb.appendLine("${app.getString(R.string.diag_score)}: $score/${sites.size}; ${app.getString(R.string.diag_median)}: ${median(results.map { it.latencyMs })} ${app.getString(R.string.diag_ms)}; ${app.getString(R.string.diag_total_time)}: ${"%.1f".format(seconds)} ${app.getString(R.string.diag_seconds_short)}")
                        // полный список по доменам — «как в одиночном тесте»
                        results.forEach {
                            sb.appendLine("  ${it.site}: ${it.successCount}/${it.totalCount}, ${it.latencyMs} ${app.getString(R.string.diag_ms)}")
                        }
                    } catch (e: Exception) {
                        sb.appendLine("ERROR: ${e.message}")
                        Log.e(TAG, "Full pack X2 run failed at $code run $run", e)
                    } finally {
                        engine?.let { current ->
                            withContext(NonCancellable) {
                                runCatching { current.stop() }
                                    .onFailure { Log.e(TAG, "Failed to stop X2 pack engine", it) }
                            }
                        }
                    }
                }
                sb.appendLine()
                delay(1500) // пауза между кандидатами (§6)
                // D-4/2 (план §6): паузы 3–10 с в эталонной диагностике —
                // ТОЛЬКО по тумблеру, default OFF: тайминг эталонного X2
                // пака 30 байт-в-байт прежний (приёмка P12 сохраняется)
                if (prefs.getBoolean(ScanBudget.KEY_DIAG_PAUSES, false)) {
                    delay(Random.nextLong(ScanBudget.PAUSE_MIN_MS, ScanBudget.PAUSE_MAX_EXCLUSIVE_MS))
                }
            }
        }
        // D-5/1 (ОВ-4): снимок баллов — ТОЛЬКО при нормальном завершении
        // (прерывание по «Стоп»/сбой выбрасывает до этой точки, прежний
        // снимок сохраняется).
        if (packScores.isNotEmpty()) {
            DiagnosticStorage.saveLastFullPackRun(
                app,
                DiagnosticStorage.LastFullPackRun(
                    scores = packScores,
                    total = sites.size,
                    at = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ENGLISH).format(Date()),
                ),
            )
        }
        sb.toString()
    }

    // =====================================================================
    //  внутренние блоки
    // =====================================================================

    /**
     * Чекер (27 доменов) + проба старта видео (6 доменов) + DNS-тайминг
     * — содержимое одного запуска стратегии.
     * @return балл чекера (успешных доменов).
     */
    private suspend fun appendChecks(
        app: Context,
        sb: StringBuilder,
        ip: String,
        port: Int,
        timeout: Long,
        sites: List<String>,
    ): Int {
        // --- Чекер ---
        val checkerStarted = System.currentTimeMillis()
        val checker = SiteCheckUtils(ip, port)
            .checkSitesDetailedAsync(
                sites = sites,
                requestsCount = 1,
                requestTimeout = timeout,
                concurrentRequests = 12,
            )
        val checkerSeconds = (System.currentTimeMillis() - checkerStarted) / 1000.0
        val score = checker.sumOf { it.successCount }
        // D-4/2 (план §6): учёт соединений — чекер + проба старта видео (W-R4)
        ScanBudget.add(app, sites.size + QuickProbe.SITES.size)
        sb.appendLine("— ${app.getString(R.string.diag_checker_title, sites.size)} —")
        sb.appendLine("${app.getString(R.string.diag_score)}: $score/${sites.size}; ${app.getString(R.string.diag_median)}: ${median(checker.map { it.latencyMs })} ${app.getString(R.string.diag_ms)}; ${app.getString(R.string.diag_total_time)}: ${"%.1f".format(checkerSeconds)} ${app.getString(R.string.diag_seconds_short)}")
        val failures = checker.filter { it.successCount < it.totalCount }
        if (failures.isEmpty()) {
            sb.appendLine(app.getString(R.string.diag_all_ok))
        } else {
            sb.appendLine("${app.getString(R.string.diag_failures)}: " + failures.joinToString("; ") {
                "${it.site} (${fmtLatency(app, it.latencyMs)})" +
                    if (it.site.contains(FLAKY_MARKER)) " [${app.getString(R.string.diag_flaky)}]" else ""
            })
            checker.forEach {
                sb.appendLine("  ${it.site}: ${it.successCount}/${it.totalCount}, ${it.latencyMs} ${app.getString(R.string.diag_ms)}")
            }
        }

        // --- Проба старта видео ---
        val probe = SiteCheckUtils(ip, port)
            .checkSitesDetailedAsync(
                sites = QuickProbe.SITES,
                requestsCount = 1,
                requestTimeout = timeout,
                concurrentRequests = QuickProbe.SITES.size,
            )
        sb.appendLine()
        sb.appendLine("— ${app.getString(R.string.diag_probe_title)} —")
        sb.appendLine(probe.joinToString("; ") { "${it.site}: ${fmtCheck(app, it)}" })
        val youtubei = probe.firstOrNull { it.site == "youtubei.googleapis.com" }
        if (youtubei != null && youtubei.successCount == 0) {
            sb.appendLine("→ ${app.getString(R.string.diag_probe_youtubei_hint)}")
        }

        // --- DNS-тайминг ---
        val dnsMedian = dnsTiming(DIRECT_SITES)
        sb.appendLine()
        sb.appendLine("— ${app.getString(R.string.diag_dns_title)} —")
        sb.appendLine("${app.getString(R.string.diag_dns_median)}: $dnsMedian ${app.getString(R.string.diag_ms)} (${app.getString(R.string.diag_dns_system)})")
        return score
    }

    private fun runLabel(app: Context, displayCode: String, isCustom: Boolean, run: Int): String =
        if (isCustom) app.getString(R.string.diag_run_label_custom, run)
        else app.getString(R.string.diag_run_label, displayCode, run)

    /**
     * B (план 2027-01-01 §2): строка «Команда: …» шапки X2-отчёта — только
     * для СВОЕЙ стратегии ([isCustom] = CHOICE_CUSTOM) и непустой команды.
     * [command] — уже РАСКРЫТАЯ строка (подстановку {sni} → «"<sni>"» делает
     * вызывающий код, DiagnosticsActivity.runSingle; НЕ effectiveCommand
     * после chaos-рандома и НЕ шаблон с {sni} — seed печатается отдельной
     * строкой). Для кодов пака — null (отчёт не меняется).
     */
    internal fun customCommandLine(context: Context, isCustom: Boolean, command: String): String? =
        if (isCustom && command.isNotBlank()) {
            context.getString(R.string.diag_command, command)
        } else {
            null
        }

    // ---------- вспомогательные (D5) ----------

    /** Прямой результат контрастного теста (мимо SOCKS). */
    private data class DirectCheck(val site: String, val ok: Boolean, val latencyMs: Long)

    /**
     * Строка о состоянии автоподбора на русском (язык отчёта фиксирован,
     * решение №4) — независимо от локали устройства.
     */
    private fun autopilotStateRu(context: Context): String {
        val state = AutopilotManager.getState(context.getPreferences())
        return when {
            state == null -> "не запускался"
            state.unresolved -> "кандидат не найден (порог не достигнут)"
            // D-3: прогон своего списка — номер строки своего списка,
            // прогон пака — код «№N» стандартного пака.
            state.source == TestService.SOURCE_USER ->
                "строка ${state.bestIndex + 1} своего списка, балл ${state.bestScore}/${state.bestTotal}"
            else -> "стратегия ${StrategyCodes.codeFor(state.bestIndex)}, балл ${state.bestScore}/${state.bestTotal}"
        }
    }

    private suspend fun directTest(): List<DirectCheck> = coroutineScope {
        DIRECT_SITES.map { site ->
            async(Dispatchers.IO) {
                val started = System.currentTimeMillis()
                var connection: HttpURLConnection? = null
                val ok = try {
                    val url = URL("https://$site")
                    connection = url.openConnection() as HttpURLConnection
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000
                    connection.setRequestProperty("Connection", "close")
                    connection.responseCode in 200..399
                } catch (_: Exception) {
                    false
                } finally {
                    connection?.disconnect()
                }
                DirectCheck(site, ok, System.currentTimeMillis() - started)
            }
        }.awaitAll()
    }

    private suspend fun dnsTiming(sites: List<String>): Long = withContext(Dispatchers.IO) {
        val times = mutableListOf<Long>()
        sites.forEach { site ->
            val started = System.currentTimeMillis()
            try {
                InetAddress.getAllByName(site)
            } catch (_: Exception) {
                // сбой резолва тоже фиксируется по времени
            }
            times.add(System.currentTimeMillis() - started)
        }
        median(times)
    }

    private fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun describeNetwork(context: Context): String {
        // P6 (этап 13): activeNetwork — API 23; на API 21–22 — резервный
        // путь по allNetworks (API 21+); Throwable — OEM NoSuchMethodError
        // не роняет диагностику.
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            } else {
                cm?.allNetworks?.asSequence()
                    ?.mapNotNull { cm.getNetworkCapabilities(it) }
                    ?.firstOrNull {
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    }
            }
            when {
                caps == null -> context.getString(R.string.diag_network_unknown)
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                    context.getString(R.string.diag_network_wifi)
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                    val operator = tm?.networkOperatorName?.takeIf { it.isNotBlank() }
                    if (operator != null) {
                        context.getString(R.string.diag_network_cellular_op, operator)
                    } else {
                        context.getString(R.string.diag_network_cellular)
                    }
                }
                else -> context.getString(R.string.diag_network_other)
            }
        } catch (_: Throwable) {
            context.getString(R.string.diag_network_unknown)
        }
    }

    /**
     * D-4/3: прежняя строка «Приватный DNS» и условная строка DNS
     * приложения заменены полной DNS-меткой
     * [NetworkProfiles.describeSystemDns] (печатающей оба значения
     * всегда, одной строкой).
     */

    private fun uptimeSuffix(context: Context): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return ""
        val services = try {
            am.getRunningServices(Int.MAX_VALUE)
        } catch (_: Exception) {
            null
        } ?: return ""
        val target = setOf(
            io.github.romanvht.byedpi.services.ByeDpiVpnService::class.java.name,
            io.github.romanvht.byedpi.services.ByeDpiProxyService::class.java.name,
        )
        val service = services.firstOrNull { it.service.className in target && it.activeSince > 0 }
            ?: return ""
        val uptimeSec = (System.currentTimeMillis() - service.activeSince) / 1000
        if (uptimeSec <= 0) return ""
        return String.format(Locale.ENGLISH, ", %s %02d:%02d",
            context.getString(R.string.diag_uptime), uptimeSec / 60, uptimeSec % 60)
    }

    /** Строка состояния для результатов через SOCKS (SiteCheckResult). */
    private fun fmtCheck(context: Context, r: SiteCheckResult): String =
        if (r.successCount == r.totalCount) "OK (${fmtLatency(context, r.latencyMs)})"
        else "FAIL (${fmtLatency(context, r.latencyMs)})"

    /** Строка состояния для контрастного теста (DirectCheck) — D5. */
    private fun fmtDirect(context: Context, r: DirectCheck): String =
        if (r.ok) "OK (${fmtLatency(context, r.latencyMs)})"
        else "FAIL (${fmtLatency(context, r.latencyMs)})"

    private fun fmtLatency(context: Context, ms: Long): String =
        "$ms ${context.getString(R.string.diag_ms)}"

    private fun onOff(context: Context, value: Boolean): String =
        context.getString(if (value) R.string.diag_on else R.string.diag_off)

    private fun directVerdict(context: Context, results: List<DirectCheck>): String {
        val blocked = results.filter { !it.ok }
        return when {
            blocked.isEmpty() -> context.getString(R.string.diag_verdict_no_block)
            blocked.size == results.size -> context.getString(R.string.diag_verdict_all_blocked)
            results.first { it.site == "youtube.com" }.let { !it.ok } ->
                context.getString(R.string.diag_verdict_selective)
            else -> context.getString(R.string.diag_verdict_partial)
        }
    }
}
