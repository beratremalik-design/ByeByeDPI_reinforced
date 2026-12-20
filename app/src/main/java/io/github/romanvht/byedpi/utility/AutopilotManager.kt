package io.github.romanvht.byedpi.utility

import android.app.Activity
import android.content.Context
import android.net.VpnService
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import com.google.gson.Gson
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.data.StrategyResult
import io.github.romanvht.byedpi.data.RESTART_ACTION
import io.github.romanvht.byedpi.data.START_ACTION
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import java.lang.ref.WeakReference

/**
 * D2: автоподбор стратегии при запуске приложения.
 *
 * Поверх существующего движка автотеста (TestService): запускает прогон
 * источника (СТАНДАРТНЫЙ ПАК S — DefaultStrategyPack, 22 стратегии, или
 * «свои стратегии» пользователя), после завершения выбирает лучшую по
 * числу пройденных доменов и молча применяет её.
 *
 * D-3 (решение пользователя 2026-12-15): кнопка «Автоподбор» и настройка
 * «Запустить автоподбор сейчас» ЯВНО спрашивают источник сканирования,
 * если список «свои стратегии» не пуст:
 *  - «Стандартные стратегии» — прогон пака S (№1..№22);
 *  - «Свои стратегии» — прогон пользовательского списка.
 * Выбор АКТИВИРУЕТ список (тумблер «свой список стратегий» в подборе
 * стратегий) — единый источник правды для прогона, отображения и профиля.
 * Пустой список своих — вопрос не задаётся, идёт прогон пака S.
 *
 * D-2 (план v7.2 §1.1): единый контур завершения — при ЛЮБОМ источнике
 * прогона (пак ИЛИ свой список пользователя). Раньше колбэк гейтировался
 * источником, и при включённом тумблере «свой список стратегий» прогон
 * кнопкой «Автоподбор» молча терял весь контур: профиль сети не писался,
 * флаг автоподбора не обновлялся, VPN не включался.
 *
 * Ротация (D-3, решение пользователя): пул строится из ТОГО СПИСКА, которым
 * сканировали — прогон пака даёт пул строк пака, прогон своего списка —
 * пул своих строк (State.pool — строки, а не индексы: свой список может
 * меняться между прогонами).
 *
 * Правила применения (spec patches_D1_D2_spec.md §2.5):
 * - молча заменяется ТОЛЬКО дефолтная стратегия (первая стратегия пака,
 *   см. DEFAULT_CMD_ARGS) или предыдущая строка автоподбора/профиля —
 *   пользователь ничего не теряет; для своего списка — аналогично, по
 *   строке ([applyCommand]);
 * - поверх собственной стратегии пользователя — только уведомление
 *   с кнопкой «Применить» (AutopilotReceiver);
 * - при равных баллах остаётся меньший индекс (стелс-порядок §4.6);
 * - порог уверенности: 24 из 27 доменов (DefaultStrategyPack.THRESHOLD);
 *   ниже — состояние unresolved и повтор не чаще раза в сутки;
 * - один прогон на кандидата — сознательное отклонение от §6.1 (два
 *   прогона): автоподбор — селектор, а не исследовательский протокол;
 *   выбранный кандидат далее проверяется суточным реальным тестом.
 */
object AutopilotManager {
    private const val TAG = "AutopilotManager"

    const val KEY_ENABLED = "byedpi_autopilot_enabled"
    const val KEY_STATE = "byedpi_autopilot_state"
    const val KEY_APPLIED = "byedpi_autopilot_applied_args"
    const val KEY_ROTATION_ENABLED = "byedpi_rotation_enabled"
    private const val KEY_ROTATION_INDEX = "byedpi_rotation_index"

    /** Тумблер «свой список стратегий» (источник прогона подбора стратегий). */
    const val KEY_USER_COMMANDS = "byedpi_proxytest_usercommands"
    const val KEY_USER_COMMANDS_LIST = "byedpi_proxytest_commands"

    /**
     * W5 (п.4): признак «прогон запущен кнопкой/настройкой — полный
     * контур»: после завершения прогона движок включается
     * автоматически (прогон → лучшая → VPN/Proxy).
     */
    const val KEY_CONNECT_AFTER = "byedpi_autopilot_connect_after"

    /**
     * W5 (п.4): согласие на VPN не выдано — автостарт из сервиса
     * невозможен; при следующем открытии приложения MainActivity
     * покажет системный диалог и дожмёт подключение.
     */
    const val KEY_PENDING_CONNECT = "byedpi_autopilot_pending_connect"

    /**
     * W4 (п.2): тумблер ротации по умолчанию ВКЛЮЧЁН (решение
     * пользователя; прежнее «OFF до стабилизации» сознательно изменено).
     * Активируется только после первого подбора: без результатов пака
     * ротировать нечего.
     */
    const val DEFAULT_ROTATION_ENABLED = true

    /**
     * W4 (п.2): пул ротации — стратегии с баллом не ниже максимума
     * на [POOL_MARGIN]; число любое, порог сам подстраивается под
     * пользовательские списки доменов (не хардкод 27).
     */
    private const val POOL_MARGIN = 1

    /** Повтор неудачного автоподбора — не чаще раза в сутки. */
    private const val RERUN_COOLDOWN_MS = 24L * 60 * 60 * 1000

    private val gson = Gson()

    /**
     * D-5/2 (план §4): Activity, начавшая текущий прогон (захват в
     * TestService.start через [noteRunActivity]). Провал-диалог показывается
     * ТОЛЬКО для прогонов с Activity-контекстом; тихие/программные пути
     * (автозапуск, context — сервис/приложение) ведут себя как прежде.
     * Ссылка живёт ровно один прогон — программный прогон без экрана
     * не покажет диалог от имени давно закрытой Activity.
     */
    private var runActivityRef: WeakReference<Activity>? = null

    /** D-5/2: захват Activity-контекста старта прогона (см. TestService.start). */
    fun noteRunActivity(context: Context) {
        runActivityRef = WeakReference(context as? Activity)
    }

    data class State(
        val packVersion: Int,
        val lastRunAt: Long,
        val bestIndex: Int = -1,
        val bestScore: Int = 0,
        val bestTotal: Int = 0,
        val unresolved: Boolean = false,
        /**
         * W4 (п.2): баллы ВСЕХ стратегий последнего прогона (−1 — не
         * тестировалась); null — состояние прежних версий (без баллов).
         */
        val scores: List<Int>? = null,
        /**
         * D-3: пул ротации последнего прогона — СТРОКИ аргументов
         * (не индексы): прогон пака даёт строки пака, прогон своего
         * списка — строки пользователя; свой список может меняться
         * между прогонами, индексы протухают, строки — нет.
         * null — состояние прежних версий (до D-3).
         */
        val pool: List<String>? = null,
        /**
         * D-2 (план v7.2 §1.1): источник последнего прогона — pack или
         * user (TestService.SOURCE_*). Для user [bestIndex] — номер строки
         * СВОЕГО списка (0-based), а не индекс пака.
         * Дефолт "pack" — совместимость со старым JSON (без поля).
         */
        val source: String = TestService.SOURCE_PACK,
        /**
         * D-4/3 (план §5): DNS-метка последнего подбора (системный Частный
         * DNS + DNS приложения). null — состояние прежних версий (до D-4).
         */
        val dns_system: String? = null,
        /**
         * D-4/3 (план §5): фейк-SNI победителя последнего подбора
         * (значение -n «как есть» / «pool»). null — прежние версии.
         */
        val fake_sni: String? = null,
    )

    fun isEnabled(prefs: android.content.SharedPreferences): Boolean =
        prefs.getBoolean(KEY_ENABLED, false)

    fun getState(prefs: android.content.SharedPreferences): State? = try {
        prefs.getString(KEY_STATE, null)?.let { gson.fromJson(it, State::class.java) }
    } catch (_: Exception) {
        null
    }

    private fun saveState(prefs: android.content.SharedPreferences, state: State) {
        prefs.edit { putString(KEY_STATE, gson.toJson(state)) }
    }

    fun stateDescription(context: Context): String {
        val state = getState(context.getPreferences())
        return when {
            state == null -> context.getString(R.string.autopilot_state_none)
            state.unresolved -> context.getString(R.string.autopilot_state_unresolved)
            // D-2: прогон по своему списку — номер строки своего списка.
            state.source == TestService.SOURCE_USER -> context.getString(
                R.string.autopilot_state_user,
                state.bestIndex + 1,
                state.bestScore,
                state.bestTotal,
            )
            else -> context.getString(
                R.string.autopilot_state_ok,
                state.bestIndex + 1,
                state.bestScore,
                state.bestTotal,
            )
        }
    }

    /**
     * Условия тихого запуска автоподбора при старте приложения:
     * включён, командный режим, движок и тест остановлены, пак
     * обновился либо прошлый прогон не нашёл кандидата (с cooldown).
     * Источник фонового прогона — тумблер «свой список» (диалог показать
     * неоткуда); пустой свой список при включённом тумблере — прогон
     * не запускается (иначе — прогон нуля стратегий).
     */
    fun maybeRunStartup(context: Context) {
        val prefs = context.getPreferences()
        // U8: автоподбор при запуске по умолчанию ВЫКЛЮЧЕН (решение
        // пользователя: автоматический прогон при старте только мешает);
        // включается явно в «Настройках».
        if (!prefs.getBoolean(KEY_ENABLED, false)) return
        if (!prefs.getCmdEnable()) return
        if (TestService.isRunning) return
        // Синхронная проверка живого движка (статус мог не успеть восстановиться
        // после рестарта процесса): TestService остановит VPN через waitStop().
        if (NativeEngine.running(context) != null) return
        if (prefs.getBoolean(KEY_USER_COMMANDS, false) &&
            OwnList.effectiveCommands(prefs).isBlank()
        ) {
            Log.i(TAG, "Startup autopilot skipped: own list empty (toggle on)")
            return
        }

        val state = getState(prefs)
        val stale = state == null || state.packVersion != DefaultStrategyPack.VERSION
        val cooldownPassed = state == null ||
            System.currentTimeMillis() - state.lastRunAt >= RERUN_COOLDOWN_MS
        if (!stale && !(state!!.unresolved && cooldownPassed)) return

        Log.i(TAG, "Starting autopilot (stale=$stale, state=$state)")
        Toast.makeText(context, R.string.autopilot_started, Toast.LENGTH_LONG).show()
        TestService.start(context, TestService.SOURCE_PACK)
    }

    /**
     * Выбор лучшей стратегии из результатов прогона пака.
     * Каждый домен = 1 запрос, балл = successCount; при равных баллах
     * побеждает меньший индекс (стелс-порядок пака, §4.6).
     * @return индекс в DefaultStrategyPack.PACK или null, если порог
     * не достигнут (24/27 пропорционально общему числу доменов).
     */
    fun pickBest(results: List<StrategyResult>): Int? {
        var best: Int? = null
        var bestScore = -1
        var total = 0
        results.forEachIndexed { index, r ->
            if (!r.isCompleted || r.totalRequests <= 0) return@forEachIndexed
            total = r.totalRequests
            if (r.successCount > bestScore) {
                bestScore = r.successCount
                best = index
            }
        }
        if (best == null || total <= 0) return null
        val ratio = DefaultStrategyPack.THRESHOLD.toDouble() / 27.0
        return if (bestScore.toDouble() / total >= ratio) best else null
    }

    /**
     * W5/D-3: единый механизм автоподбора для обоих входов — кнопка
     * «Автоподбор» на главном экране и «Запустить автоподбор сейчас»
     * в настройках. Полный контур: прогон выбранного списка → применение
     * лучшей → включение VPN/Proxy ([KEY_CONNECT_AFTER]).
     *
     * D-3: если список «свои стратегии» не пуст — диалог выбора источника
     * (две кнопки, неверный ввод невозможен): «Стандартные стратегии» /
     * «Свои стратегии». Выбор активирует список (тумблер) и запускает
     * прогон. Пустой список своих — прогон пака S без вопроса.
     */
    fun runFullCycle(context: Context) {
        val prefs = context.getPreferences()
        if (TestService.isRunning) {
            return
        }
        if (!prefs.getCmdEnable()) {
            Toast.makeText(context, R.string.autopilot_needs_cmd_mode, Toast.LENGTH_LONG).show()
            return
        }
        if (NativeEngine.running(context) != null) {
            Toast.makeText(context, R.string.diag_stop_engine_first, Toast.LENGTH_LONG).show()
            return
        }
        // D-5/2 (план §2.3/§4): источник «своих» — OwnList (ключ
        // byedpi_own_list); диалог показывается, только если есть ВКЛЮЧЕННЫЕ
        // стратегии (полный выкл — сразу Стандартные, приёмка D-5/2 п.4).
        // Миграция со старого ключа byedpi_proxytest_commands — при первом
        // чтении OwnList (формулировка диалога — ОВ-6, сверена с ТЗ).
        if (OwnList.hasEnabledEntries(prefs)) {
            val activity = context as? Activity
            if (activity != null && !activity.isFinishing) {
                showSourceDialog(activity)
                return
            }
            // Не Activity-контекст (редкий программный путь): диалог показать
            // неоткуда — идём по тумблеру, как в D-2.
            Log.i(TAG, "Autopilot: no activity context — following the own-list toggle")
            startScan(context, user = prefs.getBoolean(KEY_USER_COMMANDS, false))
            return
        }
        // Свой список пуст (нет включённых стратегий) — сразу Стандартные:
        // пустой прогон «Своих» не запускаем (приёмка D-5/2 п.4).
        startScan(context, user = false)
    }

    /**
     * D-3: диалог выбора источника сканирования (две кнопки + отмена).
     * D-5/2 (ОВ-6): формулировка сообщения сверена с ТЗ — «Запустить
     * «Свои стратегии» или «Стандартные стратегии»?».
     */
    private fun showSourceDialog(activity: Activity) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.autopilot_pick_title)
            .setMessage(R.string.autopilot_pick_message)
            .setPositiveButton(R.string.autopilot_pick_standard) { _, _ ->
                startScan(activity, user = false)
            }
            .setNegativeButton(R.string.autopilot_pick_own) { _, _ ->
                startScan(activity, user = true)
            }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
        Log.i(TAG, "Autopilot: source dialog shown (own list is not empty)")
    }

    /**
     * D-3: запуск сканирования выбранным списком. Выбор АКТИВИРУЕТ список
     * (тумблер «свой список стратегий» — единый источник правды для прогона,
     * экрана подбора и отображения) и включает полный контур завершения.
     */
    private fun startScan(context: Context, user: Boolean) {
        val prefs = context.getPreferences()
        prefs.edit {
            putBoolean(KEY_USER_COMMANDS, user)
            putBoolean(KEY_CONNECT_AFTER, true)
        }
        Toast.makeText(context, R.string.autopilot_started, Toast.LENGTH_LONG).show()
        TestService.start(
            context,
            if (user) TestService.SOURCE_USER else TestService.SOURCE_PACK,
        )
        Log.i(TAG, "Autopilot full cycle started (source=${if (user) "user" else "pack"}, connect after run)")
    }

    /**
     * W5 (п.4): включение движка после прогона, помеченного флагом
     * [KEY_CONNECT_AFTER]. VPN без согласия пользователя стартовать из
     * сервиса нельзя — тогда ставим [KEY_PENDING_CONNECT] и MainActivity
     * при следующем открытии дожмёт старт через системный диалог.
     */
    private suspend fun connectAfterRun(context: Context) {
        val prefs = context.getPreferences()
        if (NativeEngine.running(context) != null) return
        val mode = prefs.mode()
        val startable = mode != Mode.VPN || VpnService.prepare(context) == null
        if (startable) {
            Log.i(TAG, "Autopilot full cycle: connecting engine ($mode)")
            ServiceManager.handleAction(context, START_ACTION, mode)
        } else {
            Log.i(TAG, "Autopilot full cycle: VPN consent missing — deferring to MainActivity")
            prefs.edit { putBoolean(KEY_PENDING_CONNECT, true) }
        }
    }

    /**
     * D-2 (план v7.2 §1.1): единый контур завершения ПОЛНОГО прогона
     * (TestService) — при ЛЮБОМ источнике (пак или свой список).
     *
     * Одиночный X2 и Проба идут мимо TestService (DiagnosticsService /
     * QuickProbe) — профиль не пишут, как и прежде: контроль здоровья ≠
     * подбор (W-R6/W-R8).
     */
    suspend fun onTestRunCompleted(context: Context, results: List<StrategyResult>, source: String) {
        // D-5/2: ссылка на Activity-стартер живёт ровно один прогон —
        // следующий (программный) прогон не покажет диалог от её имени.
        val runActivity = runActivityRef?.get()
        runActivityRef = null
        if (source == TestService.SOURCE_USER) {
            onUserRunCompleted(context, results, runActivity)
        } else {
            onPackRunCompleted(context, results, runActivity)
        }
    }

    /** Завершение прогона пака: сохранить состояние и применить лучшую. */
    private suspend fun onPackRunCompleted(
        context: Context,
        results: List<StrategyResult>,
        runActivity: Activity?,
    ) {
        val prefs = context.getPreferences()
        // D4fix/2 (решение пользователя): был ли профиль сети ДО этого
        // прогона — определяет судьбу результата: без профиля он пишется
        // сразу (создание профиля), с профилем — только после «Да» в
        // карточке главного окна.
        val netKey = NetworkProfiles.currentNetworkKey(context)
        val hadProfile = NetworkProfiles.hasProfile(context, netKey)
        // W4 (п.2): баллы всех стратегий последнего прогона — источник
        // динамического пула ротации; не тестировавшиеся — с баллом −1.
        val scores = List(DefaultStrategyPack.PACK.size) { index ->
            results.getOrNull(index)
                ?.takeIf { it.isCompleted && it.totalRequests > 0 }
                ?.successCount ?: -1
        }
        val poolIndices = poolIndicesFromScores(scores)
        val best = pickBest(results)
        if (best == null) {
            Log.w(TAG, "Autopilot: no strategy reached the threshold, keeping current")
            saveState(prefs, State(
                packVersion = DefaultStrategyPack.VERSION,
                lastRunAt = System.currentTimeMillis(),
                unresolved = true,
                scores = scores,
                pool = poolIndices.mapNotNull { DefaultStrategyPack.PACK.getOrNull(it) },
                dns_system = NetworkProfiles.describeSystemDns(context),
            ))
            // D-5/2 (план §4): полный провал прогона — диалог «Все стратегии
            // провалились» с N/X (ТОЛЬКО для прогонов с Activity-контекстом;
            // текущая стратегия и профиль не меняются — как сегодня).
            showTotalFailureDialog(runActivity, results)
            // D-2 (план v7.2 §3.2): «молчаливых отказов нет» — прогон без
            // кандидата оставляет в сети профиль-снимок текущих настроек.
            // D4fix/2: ТОЛЬКО если профиля не было — сеть с профилем не
            // меняет его без подтверждения (в т. ч. снимком).
            if (!hadProfile) {
                try {
                    NetworkProfiles.writeSnapshotFromCurrent(context)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to save network profile snapshot", e)
                }
            }
            // W5 (п.4): полный контур завершается даже без кандидата —
            // иначе флаг «подключить после прогона» зависнет до следующего запуска
            if (prefs.getBoolean(KEY_CONNECT_AFTER, false)) {
                prefs.edit { putBoolean(KEY_CONNECT_AFTER, false) }
                connectAfterRun(context)
            }
            return
        }
        saveState(prefs, State(
            packVersion = DefaultStrategyPack.VERSION,
            lastRunAt = System.currentTimeMillis(),
            bestIndex = best,
            bestScore = results[best].successCount,
            bestTotal = results[best].totalRequests,
            scores = scores,
            pool = poolIndices.mapNotNull { DefaultStrategyPack.PACK.getOrNull(it) },
            // D-4/3 (план §5): история подборов — DNS-метка и фейк-SNI победителя
            dns_system = NetworkProfiles.describeSystemDns(context),
            fake_sni = NetworkProfiles.fakeSniFor(
                DefaultStrategyPack.PACK[best], context.getPreferences(),
            ),
        ))
        // D4fix/2: победитель применяется ВСЕГДА (и поверх ручного выбора)
        apply(context, best, force = true)
        try {
            val (ytPasses, ytAttempts) = youtubeiTotals(results)
            val probeCache = probeCacheNodes(results.getOrNull(best))
            val existing = NetworkProfiles.loadAll(context)[netKey]
            if (!hadProfile || existing?.strategy == StrategyCodes.codeFor(best)) {
                // Создание профиля (или победитель совпал со стратегией
                // профиля — профиль обновляется без вопроса): RTT-база —
                // пробой сразу после автоподбора (D-4, §4.2).
                NetworkProfiles.writeFromAutotune(
                    context, best, poolIndices, scores, ytPasses, ytAttempts,
                    probeCache = probeCache,
                    // D-5/1: знаменатель оценок — totalRequests того же прогона
                    totalRequests = results.getOrNull(best)?.totalRequests ?: 0,
                )
                try {
                    NetworkProfiles.updateRttBaseline(context, NetworkHealth.runBaselineProbe(context))
                } catch (e: Exception) {
                    Log.w(TAG, "Baseline probe failed", e)
                }
            } else {
                // D4fix/2 (решение пользователя): профиль существует, победитель
                // ДРУГОЙ — вопрос «обновить профиль?» карточкой В ГЛАВНОМ ОКНЕ
                // (не в строке уведомлений). «Да» — записать победителя и базу;
                // «Нет» — профиль остаётся. RTT-база снимается при подтверждении
                // на живом движке с уже применённым победителем.
                ProfilePrompts.offer(context, ProfilePrompts.Pending(
                    kind = ProfilePrompts.KIND_RESCAN,
                    netKey = netKey,
                    netName = NetworkProfiles.displayName(context, netKey),
                    strategyLabel = StrategyCodes.codeFor(best),
                    createdAt = System.currentTimeMillis(),
                    bestIndex = best,
                    poolIndices = poolIndices,
                    scores = scores,
                    ytPasses = ytPasses,
                    ytAttempts = ytAttempts,
                    probeCache = probeCache,
                    // D-5/1: знаменатель оценок — totalRequests того же прогона
                    bestTotal = results.getOrNull(best)?.totalRequests ?: 0,
                ))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save network profile", e)
        }
        // W5 (п.4): прогон, запущенный кнопкой/настройкой, заканчивается
        // включением движка — полная автоматизация
        if (prefs.getBoolean(KEY_CONNECT_AFTER, false)) {
            prefs.edit { putBoolean(KEY_CONNECT_AFTER, false) }
            connectAfterRun(context)
        }
    }

    /**
     * D-3: завершение прогона по СВОЕМУ списку. Полный контур как у пака:
     * состояние с полем источника, применение лучшей СТРОКИ (не индекса
     * пака), профиль сети со своей строкой (strategy_custom = true),
     * автоподключение по [KEY_CONNECT_AFTER]. Пул ротации — СТРОКИ своего
     * списка (решение пользователя: ротация из того списка, которым
     * сканировали).
     */
    private suspend fun onUserRunCompleted(
        context: Context,
        results: List<StrategyResult>,
        runActivity: Activity?,
    ) {
        val prefs = context.getPreferences()
        // D4fix/2: профиль до прогона — как у пака (см. onPackRunCompleted)
        val netKey = NetworkProfiles.currentNetworkKey(context)
        val hadProfile = NetworkProfiles.hasProfile(context, netKey)
        val scores = List(results.size) { index ->
            results[index].takeIf { it.isCompleted && it.totalRequests > 0 }?.successCount ?: -1
        }
        val poolCommands = poolCommandsFromScores(
            scores,
            results.map { it.command },
        )
        val best = pickBest(results)
        if (best == null) {
            Log.w(TAG, "Autopilot (user list): no strategy reached the threshold, keeping current")
            saveState(prefs, State(
                packVersion = DefaultStrategyPack.VERSION,
                lastRunAt = System.currentTimeMillis(),
                unresolved = true,
                scores = scores,
                pool = poolCommands,
                source = TestService.SOURCE_USER,
                dns_system = NetworkProfiles.describeSystemDns(context),
            ))
            // D-5/2 (план §4): провал-диалог — как у пака (см. выше)
            showTotalFailureDialog(runActivity, results)
            // D4fix/2: снимок — только когда профиля не было
            if (!hadProfile) {
                try {
                    NetworkProfiles.writeSnapshotFromCurrent(context)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to save network profile snapshot", e)
                }
            }
            if (prefs.getBoolean(KEY_CONNECT_AFTER, false)) {
                prefs.edit { putBoolean(KEY_CONNECT_AFTER, false) }
                connectAfterRun(context)
            }
            return
        }
        saveState(prefs, State(
            packVersion = DefaultStrategyPack.VERSION,
            lastRunAt = System.currentTimeMillis(),
            bestIndex = best,
            bestScore = results[best].successCount,
            bestTotal = results[best].totalRequests,
            scores = scores,
            pool = poolCommands,
            source = TestService.SOURCE_USER,
            // D-4/3 (план §5): история подборов — DNS-метка и фейк-SNI победителя
            dns_system = NetworkProfiles.describeSystemDns(context),
            fake_sni = NetworkProfiles.fakeSniFor(results[best].command, context.getPreferences()),
        ))
        // D4fix/2: победитель применяется ВСЕГДА (и поверх ручного выбора)
        applyCommand(context, results[best].command, force = true)
        try {
            val (ytPasses, ytAttempts) = youtubeiTotals(results)
            val probeCache = probeCacheNodes(results.getOrNull(best))
            val existing = NetworkProfiles.loadAll(context)[netKey]
            if (!hadProfile || existing?.strategy == results[best].command) {
                NetworkProfiles.writeFromUserRun(
                    context, results, scores, best, ytPasses, ytAttempts,
                    probeCache = probeCache,
                    // D-5/1: знаменатель оценок — totalRequests того же прогона
                    totalRequests = results.getOrNull(best)?.totalRequests ?: 0,
                )
                // D-4 (§4.2): RTT-база — проба сразу после автоподбора
                try {
                    NetworkProfiles.updateRttBaseline(context, NetworkHealth.runBaselineProbe(context))
                } catch (e: Exception) {
                    Log.w(TAG, "Baseline probe failed", e)
                }
            } else {
                // D4fix/2: профиль существует, победитель ДРУГОЙ — карточка
                // главного окна «обновить профиль?» (как у пака)
                ProfilePrompts.offer(context, ProfilePrompts.Pending(
                    kind = ProfilePrompts.KIND_RESCAN,
                    netKey = netKey,
                    netName = NetworkProfiles.displayName(context, netKey),
                    strategyLabel = StrategyCodes.displayFor(results[best].command),
                    createdAt = System.currentTimeMillis(),
                    scores = scores,
                    ytPasses = ytPasses,
                    ytAttempts = ytAttempts,
                    probeCache = probeCache,
                    command = results[best].command,
                ))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save network profile", e)
        }
        if (prefs.getBoolean(KEY_CONNECT_AFTER, false)) {
            prefs.edit { putBoolean(KEY_CONNECT_AFTER, false) }
            connectAfterRun(context)
        }
    }

    /**
     * D-5/2 (план §4): диалог полного провала прогона — «Самая лучшая
     * стратегия дала N баллов из X возможных. Попробуйте составить другие
     * стратегии.» + Ок. N = максимум баллов прогона, X = totalRequests ТОЙ
     * ЖЕ стратегии (знаменатель того же прогона, как в оценках D-5/1).
     *
     * Показывается ТОЛЬКО если прогон был запущен с Activity-контекста
     * ([runActivityRef] через TestService.start/noteRunActivity): тихие/
     * программные пути (автозапуск при старте приложения, контекст
     * сервиса) ведут себя как сегодня — unresolved-состояние без диалога.
     * Текущая стратегия, профиль и State не меняются (запись unresolved —
     * выше, как и прежде); контур [KEY_CONNECT_AFTER] продолжает работу.
     */
    private fun showTotalFailureDialog(runActivity: Activity?, results: List<StrategyResult>) {
        if (runActivity == null || runActivity.isFinishing || runActivity.isDestroyed) return
        // N/X есть только если хоть одна стратегия реально завершилась:
        // ноль измерений (краш прогона/остановка до старта) — тихий путь.
        val worstBest = results.filter { it.isCompleted && it.totalRequests > 0 }
            .maxByOrNull { it.successCount } ?: return
        try {
            AlertDialog.Builder(runActivity)
                .setTitle(R.string.autopilot_fail_title)
                .setMessage(
                    runActivity.getString(
                        R.string.autopilot_fail_message,
                        worstBest.successCount, worstBest.totalRequests,
                    )
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
            Log.i(TAG, "Autopilot: total failure dialog shown " +
                "(best ${worstBest.successCount}/${worstBest.totalRequests})")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to show total failure dialog", e)
        }
    }

    /** Суммарные проходы youtubei по прогону (для строки профиля и P16). */
    private fun youtubeiTotals(results: List<StrategyResult>): Pair<Int, Int> {
        var passes = 0
        var attempts = 0
        results.forEach { r ->
            if (!r.isCompleted || r.totalRequests <= 0) return@forEach
            r.siteResults.forEach { s ->
                if (s.site == "youtubei.googleapis.com") {
                    passes += s.successCount
                    attempts += s.totalCount
                }
            }
        }
        return passes to attempts
    }

    /**
     * D-4 (§4.1): cache-узлы для «Здоровья v2» — до 2 узлов googlevideo,
     * прошедших у ПОБЕДИТЕЛЯ последнего автоподбора (в порядке чек-листа,
     * distinct). manifest.googlevideo.com — сервисный домен пробы,
     * не cache-узел; выбор фильтрует и его.
     */
    private fun probeCacheNodes(winner: StrategyResult?): List<String> =
        winner?.siteResults
            ?.filter {
                it.successCount > 0 &&
                    it.site.endsWith("googlevideo.com") &&
                    it.site != NetworkHealth.SITE_MANIFEST &&
                    it.site.contains("sn-")
            }
            ?.map { it.site }
            ?.distinct()
            ?.take(2)
            ?: emptyList()

    /**
     * W4 (п.2): индексы пула ротации по баллам прогона — стратегии с
     * баллом >= maxScore − [POOL_MARGIN], В ПОРЯДКЕ ИНДЕКСОВ (стелс-
     * правило §4.6: короче полотно / меньше фейков — раньше).
     */
    private fun poolIndicesFromScores(scores: List<Int>): List<Int> {
        val valid = scores.filter { it >= 0 }
        if (valid.isEmpty()) return emptyList()
        val threshold = valid.max() - POOL_MARGIN
        return scores.indices.filter { scores[it] >= threshold }
    }

    /** D-3: строки пула ротации по баллам и списку команд прогона. */
    private fun poolCommandsFromScores(scores: List<Int>, commands: List<String>): List<String> =
        poolIndicesFromScores(scores).mapNotNull { commands.getOrNull(it) }

    /**
     * D-3: пул ротации ИНДЕКСАМИ пака (для кодов «№N» в профиле сети) —
     * только для прогонов пака; прогон своего списка ротацию паковыми
     * индексами не описывает (его пул — строки в [State.pool]).
     *
     * Состояние прежней версии пака (packVersion != VERSION) — пустой пул:
     * индексы протухли вместе с паком, ждём свежего сканирования.
     */
    fun rotationPool(state: State?): List<Int> {
        if (state == null || state.packVersion != DefaultStrategyPack.VERSION) return emptyList()
        if (state.source == TestService.SOURCE_USER) return emptyList()
        return poolIndicesFromScores(state.scores ?: return emptyList())
    }

    /**
     * D-3: пул ротации СТРОКАМИ для движка — из [State.pool] (строки
     * последнего прогона: пака или своего списка). Состояние прежней
     * версии пака или без поля pool — вывод индексов из баллов пака,
     * иначе пусто (ротация до свежего сканирования пропускается).
     */
    fun rotationPoolCommands(state: State?): List<String> {
        if (state == null || state.packVersion != DefaultStrategyPack.VERSION) return emptyList()
        state.pool?.let { return it.filter { cmd -> cmd.isNotBlank() } }
        return rotationPool(state).mapNotNull { DefaultStrategyPack.PACK.getOrNull(it) }
    }

    /**
     * Применение стратегии пака. D4fix/2 (решение пользователя по приёмке
     * D-4): по завершении скана победитель применяется ВСЕГДА —
     * вручную выбранная ранее стратегия заменяется (вопроса «Применить
     * Позже» больше нет; уточнение профиля сети — отдельная карточка).
     */
    fun apply(context: Context, index: Int, force: Boolean = false) {
        val cmd = DefaultStrategyPack.PACK.getOrNull(index) ?: return
        applyCommand(context, cmd, "standard strategy ${StrategyCodes.codeFor(index)}", force)
    }

    /**
     * D-2: применение строки-победителя (пак или свой список). Строка
     * помечается как автоподбор-строка ([KEY_APPLIED]) и владельцем-сетью
     * ([NetworkProfiles.KEY_ARGS_OWNER_NET], D4fix/1) — профиль этой сети
     * и ротация признают её своей.
     *
     * D4fix/2 (решение пользователя по приёмке D-4): [force] = true для
     * строки-победителя завершившегося скана — применяется даже поверх
     * вручную выбранной стратегии (пересканирование обновляет активную
     * стратегию). Уведомление-предложение «Применить Позже» УБРАНО:
     * остаётся запись в логе (принять решение можно по карточке профиля
     * или повторным сканом).
     */
    fun applyCommand(context: Context, cmd: String, label: String = "user strategy", force: Boolean = false) {
        val prefs = context.getPreferences()
        val current = prefs.getCmdArgs()
        val previousApplied = prefs.getStringNotNull(KEY_APPLIED, "")
        val profileApplied = prefs.getStringNotNull(NetworkProfiles.KEY_APPLIED, "")
        // D2-fix1 + D-3: «машинные» строки — дефолт (пак S), прежний дефолт
        // (пак 30, A1 — тихая миграция обновившихся установок), прошлая
        // строка автоподбора и строка, применённая ПРОФИЛЕМ сети на старте
        // движка, — они молча заменяются строкой-победителем нового прогона.
        // Проверка синхронна с beforeEngineStart (те же источники).
        val canSilentlyApply = force || current == DEFAULT_CMD_ARGS ||
            current == LEGACY_DEFAULT_CMD_ARGS ||
            current == previousApplied || current == profileApplied

        if (!prefs.getCmdEnable()) {
            Log.i(TAG, "Autopilot has $label: cmd mode is off — not applied")
            return
        }
        if (canSilentlyApply) {
            // D4fix/1: строка-победитель принадлежит сети, в которой шёл скан
            val ownerKey = NetworkProfiles.currentNetworkKey(context)
            prefs.edit {
                putString("byedpi_cmd_args", cmd)
                putString(KEY_APPLIED, cmd)
                putString(NetworkProfiles.KEY_ARGS_OWNER_NET, ownerKey)
            }
            HistoryUtils(context).addCommand(cmd)
            // D4fix/5: сброс «устаревшей пробы здоровья» (NetworkHealth.invalidate)
            // больше не нужен — пробы доменов удалены.
            Log.i(TAG, "Autopilot applied $label" + if (force) " (scan winner)" else "")
        } else {
            // D4fix/2: уведомление-предложение «Применить Позже» убрано
            // (решение пользователя) — строка предлагается в логе только
            // для диагностики; применить её можно повторным сканом или
            // вручную. Тишина — прежняя стратегия остаётся активной.
            Log.i(TAG, "Autopilot proposes $label: current args belong to user")
        }
    }

    /**
     * Применение из уведомления (AutopilotReceiver): пользователь явно
     * согласился — перезаписываем и перезапускаем движок, если он был
     * запущен. Строка помечается как автоподбор-строка (KEY_APPLIED)
     * и владельцем-сетью (D4fix/1).
     */
    suspend fun applyFromProposal(context: Context, cmd: String) {
        val prefs = context.getPreferences()
        val ownerKey = NetworkProfiles.currentNetworkKey(context)
        prefs.edit {
            putString("byedpi_cmd_args", cmd)
            putString(KEY_APPLIED, cmd)
            putString(NetworkProfiles.KEY_ARGS_OWNER_NET, ownerKey)
        }
        HistoryUtils(context).addCommand(cmd)
        val mode = prefs.mode()
        ServiceManager.handleAction(context, RESTART_ACTION, mode)
    }

    /**
     * W4/D-3: ротация по ДИНАМИЧЕСКОМУ пулу СТРОК последнего сканирования
     * ([rotationPoolCommands]): на каждом старте движка берётся следующая
     * строка пула лучших (балл >= max−1, порядок по индексу списка).
     * Пул строится из ТОГО списка, которым сканировали: прогон пака —
     * строки пака, прогон своего списка — свои строки (решение
     * пользователя). Тумблер по умолчанию ВКЛЮЧЁН
     * ([DEFAULT_ROTATION_ENABLED]); если подбор ещё не запускался —
     * ротация пропускается (сначала запустите подбор — пояснение в
     * описании тумблера). Меняется только автоподбор-строка или дефолт
     * — своя стратегия пользователя ротацией не затрагивается.
     */
    fun beforeEngineStart(context: Context) {
        val prefs = context.getPreferences()
        // D-2 (план v7.2 §3.2): идентификатор сети определяется и
        // записывается при КАЖДОМ старте движка, ДО профиля/ротации —
        // правило «никогда не ждать зря»: даже если в этой сети никогда
        // не сканировались стратегии, сеть уже определена.
        try {
            NetworkProfiles.recordCurrentNetwork(context)
        } catch (e: Exception) {
            Log.w(TAG, "Network id recording failed", e)
        }
        // D4fix/2: ждёт решения карточки «обновить профиль?» — стартуем
        // с уже применённой строкой (победитель последнего скана или
        // ручной выбор): ни профиль, ни ротация на этом старте строку
        // не подменяют. После «Да»/«Нет» карточки — обычный порядок.
        try {
            val netKey = NetworkProfiles.currentNetworkKey(context)
            if (ProfilePrompts.hasPending(context, netKey)) {
                Log.i(TAG, "Engine start with pending profile-update prompt — keeping current args")
                return
            }
        } catch (e: Exception) {
            Log.w(TAG, "Pending prompt check failed", e)
        }
        // P15 (план v7.1 §2.1): профиль сети — ДО ротации. D4fix/1
        // (решение пользователя по приёмке D-4): применённый профиль НЕ
        // глушит ротацию — при включённой ротации и пуле профиля из двух
        // и более стратегий на старте применяется очередная стратегия пула
        // ([applyProfileRotation], порог max−1 зафиксирован при записи).
        // «Своя» стратегия ЭТОЙ сети не заменяется ни профилем, ни
        // ротацией (правило W4) — проверки внутри.
        try {
            if (NetworkProfiles.applyForEngineStart(context)) {
                applyProfileRotation(context)
                return
            }
        } catch (e: Exception) {
            Log.w(TAG, "Network profile apply failed", e)
        }
        if (!prefs.getBoolean(KEY_ROTATION_ENABLED, DEFAULT_ROTATION_ENABLED)) return
        if (!prefs.getCmdEnable()) return
        val current = prefs.getCmdArgs()
        val previousApplied = prefs.getStringNotNull(KEY_APPLIED, "")
        val profileApplied = prefs.getStringNotNull(NetworkProfiles.KEY_APPLIED, "")
        val ownsCurrent = current == DEFAULT_CMD_ARGS || current == LEGACY_DEFAULT_CMD_ARGS ||
            current == previousApplied || current == profileApplied
        if (!ownsCurrent) return

        val pool = rotationPoolCommands(getState(prefs))
        if (pool.isEmpty()) {
            Log.i(TAG, "Rotation: no scan results yet — skipped (run the autopilot first)")
            return
        }

        val index = prefs.getInt(KEY_ROTATION_INDEX, 0)
        val cmd = pool[index % pool.size]
        prefs.edit {
            putString("byedpi_cmd_args", cmd)
            putString(KEY_APPLIED, cmd)
            putString(NetworkProfiles.KEY_ARGS_OWNER_NET, NetworkProfiles.currentNetworkKey(context))
            putInt(KEY_ROTATION_INDEX, index + 1)
        }
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        Log.i(TAG, "Rotation: applied ${StrategyCodes.displayFor(cmd, sni)} (pool ${pool.size}, step $index)")
    }

    /**
     * D4fix/1 (решение пользователя по приёмке D-4): ротация В СЕТИ С
     * ПРОФИЛЕМ — «пусть применяются разные стратегии и ротация работает».
     * Пул — [NetworkProfiles.Profile.pool], зафиксированный при записи
     * профиля (стратегии с баллом не ниже максимума на 1 — как в W4);
     * коды «№N»/A1..C10 разрешаются паками, «cN» — строками своего списка.
     * Меньше двух строк в пуле — ротировать нечего (работает стратегия
     * профиля). Счётчик шагов общий с ротацией W4 ([KEY_ROTATION_INDEX]).
     */
    private fun applyProfileRotation(context: Context) {
        val prefs = context.getPreferences()
        if (!prefs.getBoolean(KEY_ROTATION_ENABLED, DEFAULT_ROTATION_ENABLED)) return
        if (!prefs.getCmdEnable()) return
        try {
            val key = NetworkProfiles.currentNetworkKey(context)
            val profile = NetworkProfiles.loadAll(context)[key] ?: return
            val pool = profile.pool.mapNotNull { NetworkProfiles.resolvePoolCommand(context, it) }
                .filter { it.isNotBlank() }
                .distinct()
            if (pool.size < 2) return

            val index = prefs.getInt(KEY_ROTATION_INDEX, 0)
            val cmd = pool[index % pool.size]
            prefs.edit {
                putString("byedpi_cmd_args", cmd)
                putString(NetworkProfiles.KEY_APPLIED, cmd)
                putString(NetworkProfiles.KEY_ARGS_OWNER_NET, key)
                putInt(KEY_ROTATION_INDEX, index + 1)
            }
            // D4fix/5: сброс устаревшей пробы больше не нужен (пробы удалены)
            val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
            Log.i(TAG, "Rotation (profile pool): applied ${StrategyCodes.displayFor(cmd, sni)} " +
                "(pool ${pool.size}, step $index)")
        } catch (e: Exception) {
            Log.w(TAG, "Profile rotation failed", e)
        }
    }
}
