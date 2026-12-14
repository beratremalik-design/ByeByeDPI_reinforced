package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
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

/**
 * P16 (план развития v7.1 §2.2): детектор здоровья сети — «стратегия
 * на лету», минимальная версия.
 *
 * Мини-проба 4 доменов по 1 соединению через движок:
 * youtube.com, i.ytimg.com, rr1---sn-8ph2xajvh-5xge.googlevideo.com,
 * youtubei.googleapis.com (gufl в пробе НЕТ — хронический флейк не
 * должен давать ложных срабатываний, приёмка §2.2).
 *
 * Логика (§2.2):
 * - ≥2 из 4 не ответили — «Похоже, ТСПУ перенастроено для этой сети
 *   (стратегия не проходит). Запустите автоподбор»;
 * - есть профиль сети (P15) и балл пробы, пересчитанный к шкале 27,
 *   ниже threshold_avg − 1 — «Профиль сети устарел»;
 * - молчание — признак здоровья, баннера нет.
 *
 * Запуск: при каждом старте движка (крюк [onEngineStarted] из
 * ServiceManager, задержка ~4 с — дать движку и DNS подняться) и
 * вручную из главного окна (пункт меню / тап по баннеру). Проба
 * копеечна по скан-бюджету: 4 соединения на старт.
 *
 * Во время диагностических прогонов (TestService / DiagnosticsService)
 * проба не запускается: их временные движки — эталонный контур, им
 * чужие соединения мешать не должны.
 */
object NetworkHealth {
    private const val TAG = "NetworkHealth"

    /** Проба P16 — 4 домена (план §2.2, фиксированный список). */
    val SITES: List<String> = listOf(
        "youtube.com",
        "i.ytimg.com",
        "rr1---sn-8ph2xajvh-5xge.googlevideo.com",
        "youtubei.googleapis.com",
    )

    /** Сколько секунд ждать после старта движка перед пробой. */
    private const val START_DELAY_MS = 4_000L

    enum class Verdict { HEALTHY, BLOCKED, STALE_PROFILE }

    data class State(
        val running: Boolean = false,
        val passCount: Int = 0,
        val total: Int = SITES.size,
        val verdict: Verdict = Verdict.HEALTHY,
        /** Момент завершения последней пробы (epoch ms); 0 — проб не было. */
        val checkedAt: Long = 0,
    )

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scheduledJob: Job? = null

    /**
     * D-3: сброс ПОСЛЕДНЕЙ пробы (вердикта и счёта).
     *
     * Причина: проба относится к конкретному запуску движка с конкретной
     * стратегией. Без сброса баннер здоровья показывал устаревший вердикт
     * прежней стратегии (например «0 из 4, запустите автоподбор») уже после
     * того, как автоподбор применил новую стратегию с баллом 27/27 —
     * состояние в памяти жило до следующей пробы, а проба могла быть
     * пропущена (идёт тест) или отложена.
     *
     * Вызывается: при старте движка (проба от прежнего запуска больше не
     * актуальна) и при смене активной строки автоподбором/уведомлением.
     * До свежей пробы действует правило «молчание — здоровье» (баннер скрыт).
     */
    fun invalidate() {
        scheduledJob?.cancel()
        mutableState.value = State()
    }

    /**
     * Крюк после успешного старта движка: сброс устаревшей пробы и
     * отложенная тихая проба. Диагностические прогоны глушат её
     * ([run] вернёт null — но сброс уже выполнен, старый вердикт не висит).
     */
    fun onEngineStarted(context: Context) {
        val app = context.applicationContext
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
     * Проба сейчас (мануальный вызов и отложенный старт).
     * @param allowTemporaryEngine true — при выключенном движке поднять
     * временный Proxy (как QuickProbe); для авто-пробы после старта —
     * false (движок уже должен быть жив; исчез — тихо пропустить).
     * @return состояние после пробы или null (движка нет / идёт тест).
     */
    suspend fun run(context: Context, allowTemporaryEngine: Boolean = true): State? {
        val app = context.applicationContext
        if (TestService.isRunning || DiagnosticsService.isRunning) {
            Log.i(TAG, "Health probe skipped: diagnostics in progress")
            return null
        }
        mutableState.value = State(running = true)
        try {
            val (ip, port) = app.getPreferences().getProxyIpAndPort()
            var engine: NativeEngine? = null
            val results = try {
                val engineAlive = appStatus.first == AppStatus.Running ||
                    NativeEngine.running(app) != null
                if (!engineAlive) {
                    if (!allowTemporaryEngine) {
                        Log.i(TAG, "Health probe skipped: engine is gone")
                        return null
                    }
                    engine = NativeEngine(app, Mode.Proxy, foreground = false)
                    engine.start(NativeEngine.configuration(app))
                    delay(600)
                }
                SiteCheckUtils(ip, port.toInt()).checkSitesAsync(
                    sites = SITES,
                    requestsCount = 1,
                    requestTimeout = 5,
                    concurrentRequests = SITES.size,
                    fullLog = false,
                )
            } finally {
                engine?.let { current ->
                    runCatching { current.stop() }
                        .onFailure { Log.e(TAG, "Failed to stop probe engine", it) }
                }
            }
            val pass = results.sumOf { it.second }
            val verdict = verdictFor(app, pass)
            val state = State(
                running = false,
                passCount = pass,
                total = SITES.size,
                verdict = verdict,
                checkedAt = System.currentTimeMillis(),
            )
            mutableState.value = state
            Log.i(TAG, "Health probe: $pass/${SITES.size}, verdict=$verdict")
            return state
        } catch (e: Exception) {
            mutableState.value = State(checkedAt = System.currentTimeMillis())
            Log.e(TAG, "Health probe failed", e)
            return null
        }
    }

    /**
     * Вердикт по числу прошедших доменов (§2.2):
     * ≥2 отказов → BLOCKED; иначе при профиле сети с порогом —
     * проба к шкале 27 ниже threshold_avg − 1 → STALE_PROFILE; иначе HEALTHY.
     */
    private fun verdictFor(context: Context, pass: Int): Verdict {
        val fail = SITES.size - pass
        if (fail >= 2) return Verdict.BLOCKED

        val ssid = NetworkProfiles.currentSsid(context)
        val profile = NetworkProfiles.loadAll(context)[ssid ?: NetworkProfiles.DEFAULT_SSID]
        val threshold = profile?.threshold_avg ?: 0.0
        if (threshold > 0) {
            val score27 = pass.toDouble() / SITES.size * 27.0
            if (score27 < threshold - NetworkProfiles.STALE_MARGIN) {
                return Verdict.STALE_PROFILE
            }
        }
        return Verdict.HEALTHY
    }
}
