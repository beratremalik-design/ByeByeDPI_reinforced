package io.github.romanvht.byedpi.utility

import android.content.Context
import android.net.VpnService
import android.util.Log
import android.widget.Toast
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

/**
 * D2: автоподбор стратегии при запуске приложения.
 *
 * Поверх существующего движка автотеста (TestService): запускает прогон
 * источника "pack" (DefaultStrategyPack, 30 стратегий), после завершения
 * выбирает лучшую по числу пройденных доменов и молча применяет её.
 *
 * D-2 (план v7.2 §1.1): единый контур завершения — при ЛЮБОМ источнике
 * прогона (пак ИЛИ свой список пользователя). Раньше колбэк гейтировался
 * источником, и при включённом тумблере «свой список стратегий» прогон
 * кнопкой «Автоподбор» молча терял весь контур: профиль сети не писался,
 * флаг автоподбора не обновлялся, VPN не включался.
 *
 * Правила применения (spec patches_D1_D2_spec.md §2.5):
 * - молча заменяется ТОЛЬКО дефолтная стратегия (первая стратегия пака,
 *   A1 — см. DEFAULT_CMD_ARGS) или предыдущая строка автоподбора —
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

    /**
     * W5 (п.4): признак «прогон запущен кнопкой/настройкой — полный
     * контур»: после завершения прогона движок включается
     * автоматически (прогон пака → лучшая → VPN/Proxy).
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

    data class State(
        val packVersion: Int,
        val lastRunAt: Long,
        val bestIndex: Int = -1,
        val bestScore: Int = 0,
        val bestTotal: Int = 0,
        val unresolved: Boolean = false,
        /**
         * W4 (п.2): баллы ВСЕХ стратегий последнего прогона пака
         * (−1 — не тестировалась); null — состояние прежних версий
         * (без баллов) — пул ротации тогда пуст до нового подбора.
         */
        val scores: List<Int>? = null,
        /**
         * D-2 (план v7.2 §1.1): источник последнего прогона — pack или
         * user (TestService.SOURCE_*). Для user [bestIndex] — номер строки
         * СВОЕГО списка (0-based), а не индекс пака; баллы — с временными
         * ключами c1..cN в профиле (в D-3 заменяются на U-коды).
         * Дефолт "pack" — совместимость со старым JSON (без поля).
         */
        val source: String = TestService.SOURCE_PACK,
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
            // D-2: прогон по своему списку — номер строки (c1..cN —
            // временные ключи до D-3), а не код пака A1..C10.
            state.source == TestService.SOURCE_USER -> context.getString(
                R.string.autopilot_state_user,
                state.bestIndex + 1,
                state.bestScore,
                state.bestTotal,
            )
            else -> context.getString(
                R.string.autopilot_state_ok,
                state.bestIndex + 1,
                StrategyCodes.codeFor(state.bestIndex),
                state.bestScore,
                state.bestTotal,
            )
        }
    }

    /**
     * Условия тихого запуска автоподбора при старте приложения:
     * включён, командный режим, движок и тест остановлены, пак
     * обновился либо прошлый прогон не нашёл кандидата (с cooldown).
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
     * W5 (п.4): единый механизм автоподбора для обоих входов — кнопка
     * «Автоподбор» на главном экране и «Запустить автоподбор сейчас»
     * в настройках. Полный контур: прогон пака 30 → применение лучшей →
     * включение VPN/Proxy ([KEY_CONNECT_AFTER]). Ручной режим (свой
     * список, выбор конкретной стратегии) остаётся отдельным экраном
     * подбора как второй путь — этот метод его не трогает.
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
        // D-2 (план v7.2 §1.1): при включённом «своём списке» прогон идёт
        // по нему (intent-метка пака не форсирует пак) — пустой список
        // означал бы прогон без стратегий и снова «зависший» контур.
        if (prefs.getBoolean("byedpi_proxytest_usercommands", false) &&
            prefs.getStringNotNull("byedpi_proxytest_commands", "").isBlank()
        ) {
            Toast.makeText(context, R.string.autopilot_user_list_empty, Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit { putBoolean(KEY_CONNECT_AFTER, true) }
        Toast.makeText(context, R.string.autopilot_started, Toast.LENGTH_LONG).show()
        TestService.start(context, TestService.SOURCE_PACK)
        Log.i(TAG, "Autopilot full cycle started (connect after run)")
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
        if (source == TestService.SOURCE_USER) {
            onUserRunCompleted(context, results)
        } else {
            onPackRunCompleted(context, results)
        }
    }

    /** Завершение прогона пака: сохранить состояние и применить лучшую. */
    private suspend fun onPackRunCompleted(context: Context, results: List<StrategyResult>) {
        val prefs = context.getPreferences()
        // W4 (п.2): баллы всех стратегий последнего прогона — источник
        // динамического пула ротации; не тестировавшиеся — с баллом −1.
        val scores = List(DefaultStrategyPack.PACK.size) { index ->
            results.getOrNull(index)
                ?.takeIf { it.isCompleted && it.totalRequests > 0 }
                ?.successCount ?: -1
        }
        val best = pickBest(results)
        if (best == null) {
            Log.w(TAG, "Autopilot: no strategy reached the threshold, keeping current")
            saveState(prefs, State(
                packVersion = DefaultStrategyPack.VERSION,
                lastRunAt = System.currentTimeMillis(),
                unresolved = true,
                scores = scores,
            ))
            // D-2 (план v7.2 §3.2): «молчаливых отказов нет» — прогон без
            // кандидата всё равно оставляет в сети профиль-снимок текущих
            // настроек (метаданные автоподбора не затираются).
            try {
                NetworkProfiles.writeSnapshotFromCurrent(context)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save network profile snapshot", e)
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
        ))
        apply(context, best)
        // P15: результат автоподбора сохраняется в профиль текущей сети
        // (plan v7.1 §2.1): повторный подбор перезаписывает. youtubei —
        // суммарные проходы по прогону (для строки профиля и P16).
        try {
            val (ytPasses, ytAttempts) = youtubeiTotals(results)
            NetworkProfiles.writeFromAutotune(
                context, best, rotationPool(getState(prefs)), scores, ytPasses, ytAttempts,
            )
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
     * D-2 (план v7.2 §1.1): завершение прогона по СВОЕМУ списку.
     * Полный контур как у пака: состояние с полем источника, применение
     * лучшей СТРОКИ (не индекса пака), профиль сети со своей строкой
     * (strategy_custom = true), автоподключение по [KEY_CONNECT_AFTER].
     *
     * До D-3 баллы своего списка хранятся с временными ключами c1..cN
     * (в D-3 заменяются на U-коды). Ротация W4 на прогоне своего списка
     * не обновляется — пул ротации остаётся паковым (переход S/U-пулов —
     * D-3, план §2.5).
     */
    private suspend fun onUserRunCompleted(context: Context, results: List<StrategyResult>) {
        val prefs = context.getPreferences()
        val scores = List(results.size) { index ->
            results[index].takeIf { it.isCompleted && it.totalRequests > 0 }?.successCount ?: -1
        }
        val best = pickBest(results)
        if (best == null) {
            Log.w(TAG, "Autopilot (user list): no strategy reached the threshold, keeping current")
            saveState(prefs, State(
                packVersion = DefaultStrategyPack.VERSION,
                lastRunAt = System.currentTimeMillis(),
                unresolved = true,
                scores = scores,
                source = TestService.SOURCE_USER,
            ))
            try {
                NetworkProfiles.writeSnapshotFromCurrent(context)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save network profile snapshot", e)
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
            source = TestService.SOURCE_USER,
        ))
        applyCommand(context, results[best].command)
        // P15/D-2: профиль сети — и для своей строки (strategy_custom = true)
        try {
            val (ytPasses, ytAttempts) = youtubeiTotals(results)
            NetworkProfiles.writeFromUserRun(context, results, scores, best, ytPasses, ytAttempts)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save network profile", e)
        }
        if (prefs.getBoolean(KEY_CONNECT_AFTER, false)) {
            prefs.edit { putBoolean(KEY_CONNECT_AFTER, false) }
            connectAfterRun(context)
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
     * W4 (п.2): динамический пул ротации из результатов последнего
     * прогона пака — стратегии с баллом >= maxScore − [POOL_MARGIN],
     * В ПОРЯДКЕ ИНДЕКСА ПАКА (стелс-правило §4.6: короче полотно /
     * меньше фейков — раньше). Порог сам подстраивается под
     * пользовательские списки доменов. Пустой список — результатов
     * нет (подбор не запускался или состояние прежних версий).
     *
     * D-2: прогон по своему списку ротацию НЕ обновляет — пул остаётся
     * паковым до D-3 (переход на S/U-пулы, план §2.5).
     */
    fun rotationPool(state: State?): List<Int> {
        if (state?.source == TestService.SOURCE_USER) return emptyList()
        val scores = state?.scores ?: return emptyList()
        val valid = scores.filter { it >= 0 }
        if (valid.isEmpty()) return emptyList()
        val threshold = valid.max() - POOL_MARGIN
        return scores.indices.filter { scores[it] >= threshold }
    }

    /**
     * Применение стратегии пака: молча — только если сейчас стоит дефолт
     * или прошлая строка автоподбора; иначе — уведомление с кнопкой.
     */
    fun apply(context: Context, index: Int) {
        val cmd = DefaultStrategyPack.PACK.getOrNull(index) ?: return
        applyCommand(context, cmd, "strategy ${StrategyCodes.codeFor(index)}")
    }

    /**
     * D-2: применение строки-победителя (пак или свой список) — те же
     * правила молчи/уведомления, что и у пака. Строка помечается как
     * автоподбор-строка ([KEY_APPLIED]) — ротация и профиль в дальнейшем
     * признают её своей.
     */
    fun applyCommand(context: Context, cmd: String, label: String = "user strategy") {
        val prefs = context.getPreferences()
        val current = prefs.getCmdArgs()
        val previousApplied = prefs.getStringNotNull(KEY_APPLIED, "")
        val profileApplied = prefs.getStringNotNull(NetworkProfiles.KEY_APPLIED, "")
        // D2-fix1: строка, применённая ПРОФИЛЕМ сети на старте движка, —
        // машинная (как дефолт и прошлая строка автоподбора), а не «своя»
        // стратегия пользователя — она молча заменяется строкой-победителем
        // нового прогона. Проверка синхронна с beforeEngineStart (дефолт /
        // автоподбор / профиль — те же три источника). Раньше профиль-
        // применённая строка (например, A2 из старого подбора пака) считалась
        // «ничейной»: победитель нового прогона уходил только в уведомление-
        // предложение, а движок автоподключался с устаревшей строкой профиля —
        // симптом «по завершении автоподбора включилась стратегия из старого
        // тестирования».
        val canSilentlyApply = current == DEFAULT_CMD_ARGS || current == previousApplied ||
            current == profileApplied

        if (prefs.getCmdEnable() && canSilentlyApply) {
            prefs.edit {
                putString("byedpi_cmd_args", cmd)
                putString(KEY_APPLIED, cmd)
            }
            HistoryUtils(context).addCommand(cmd)
            Log.i(TAG, "Autopilot applied $label")
        } else {
            Log.i(TAG, "Autopilot proposes $label: current args belong to user")
            notifyProposal(context, cmd)
        }
    }

    private fun notifyProposal(context: Context, cmd: String) {
        try {
            // Top-level функция из utility/NotificationUtils.kt (тот же пакет).
            // В тексте уведомления — только код (A1..C10), U2.
            io.github.romanvht.byedpi.utility.showAutopilotProposal(
                context,
                StrategyCodes.displayFor(cmd),
                cmd
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show autopilot proposal", e)
        }
    }

    /**
     * Применение из уведомления (AutopilotReceiver): пользователь явно
     * согласился — перезаписываем и перезапускаем движок, если он был
     * запущен. Строка помечается как автоподбор-строка (KEY_APPLIED).
     */
    suspend fun applyFromProposal(context: Context, cmd: String) {
        val prefs = context.getPreferences()
        prefs.edit {
            putString("byedpi_cmd_args", cmd)
            putString(KEY_APPLIED, cmd)
        }
        HistoryUtils(context).addCommand(cmd)
        val mode = prefs.mode()
        ServiceManager.handleAction(context, RESTART_ACTION, mode)
    }

    /**
     * W4 (п.2): ротация по ДИНАМИЧЕСКОМУ пулу вместо фиксированного
     * ядра A1..A4: на каждом старте движка берётся следующая стратегия
     * из пула лучших последнего подбора (балл >= max−1, порядок по
     * индексу пака). Тумблер по умолчанию ВКЛЮЧЁН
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
        // P15 (план v7.1 §2.1): профиль сети — ДО ротации; при применённом
        // профиле ротация пропускается (W-R7: профиль — единственный источник
        // рабочего пака). «Своя» стратегия пользователя не заменяется
        // ни профилем, ни ротацией (правило W4) — проверка внутри.
        try {
            if (NetworkProfiles.applyForEngineStart(context)) return
        } catch (e: Exception) {
            Log.w(TAG, "Network profile apply failed", e)
        }
        if (!prefs.getBoolean(KEY_ROTATION_ENABLED, DEFAULT_ROTATION_ENABLED)) return
        if (!prefs.getCmdEnable()) return
        val current = prefs.getCmdArgs()
        val previousApplied = prefs.getStringNotNull(KEY_APPLIED, "")
        val profileApplied = prefs.getStringNotNull(NetworkProfiles.KEY_APPLIED, "")
        val ownsCurrent = current == DEFAULT_CMD_ARGS || current == previousApplied ||
            current == profileApplied
        if (!ownsCurrent) return

        val pool = rotationPool(getState(prefs))
        if (pool.isEmpty()) {
            Log.i(TAG, "Rotation: no pack results yet — skipped (run the autopilot first)")
            return
        }

        val index = prefs.getInt(KEY_ROTATION_INDEX, 0)
        val packIndex = pool[index % pool.size]
        val cmd = DefaultStrategyPack.PACK[packIndex]
        prefs.edit {
            putString("byedpi_cmd_args", cmd)
            putString(KEY_APPLIED, cmd)
            putInt(KEY_ROTATION_INDEX, index + 1)
        }
        Log.i(TAG, "Rotation: applied strategy ${StrategyCodes.codeFor(packIndex)} (pool ${pool.size}, step $index)")
    }
}
