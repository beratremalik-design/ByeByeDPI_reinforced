package io.github.romanvht.byedpi.activities

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.databinding.ActivityGeneratorBinding
import io.github.romanvht.byedpi.generator.cache.NetworkFingerprint
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.orchestrator.GeneratorOrchestrator
import io.github.romanvht.byedpi.generator.session.SessionCheckpoint
import io.github.romanvht.byedpi.generator.session.SessionCheckpointStore
import io.github.romanvht.byedpi.generator.service.GeneratorSessionState
import io.github.romanvht.byedpi.generator.ui.GeneratorTopAdapter
import io.github.romanvht.byedpi.generator.ui.GeneratorViewModel
import io.github.romanvht.byedpi.generator.ui.PinMessage
import io.github.romanvht.byedpi.generator.ui.SessionMessage
import io.github.romanvht.byedpi.services.GeneratorService
import io.github.romanvht.byedpi.utility.DomainListUtils
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.PermissionUtils
import io.github.romanvht.byedpi.utility.QuickProbe
import io.github.romanvht.byedpi.utility.ScanBudget
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Экран «Умный генератор» (Шаг 7 + K5a, этап 7): Views + ViewBinding
 * (Compose в проекте нет), панк-гамма BaseActivity.
 *
 * - состояние — [GeneratorSessionState] (синглтон ВНЕ ViewModel):
 *   сессия выполняется foreground-сервисом [GeneratorService] и переживает
 *   уход с экрана/сворачивание/Doze/пересоздание Activity; возврат на
 *   экран показывает актуальный прогресс/финал;
 * - параметры сессии читаются из префов ([readParams]), проверяются на
 *   скан-бюджете и совместимости чекпоинта и передаются в сервис через
 *   Intent extras (в сервисе fallback — те же префы);
 * - старт — предстартовый чек скан-бюджета (K4, этап 6) → команда сервису;
 *   остановка — команда сервису (событие Cancelled с накопленным топом);
 * - подтверждение выхода (K5a): при активной сессии «Назад» открывает
 *   диалог «Свернуть (продолжить в фоне) / Остановить / Отмена» — без
 *   подтверждения сессия не теряется;
 * - «Закрепить» → OwnList.add (дедуп по тексту готов, грилинг A5);
 * - дисклеймер батареи §8 — BatteryManager при старте (заряд < 20 %);
 * - API 33+: при входе на экран (первое создание) запрашивает
 *   POST_NOTIFICATIONS, чтобы уведомление-прогресс FGS было видно;
 * - вход — пункт хаба «Режимы» (ModesActivity); ручная проверка
 *   вёрстки на устройстве — пользователь (критерии приёмки №6–№8).
 */
class GeneratorActivity : BaseActivity() {

    private companion object {
        /** Код запроса POST_NOTIFICATIONS (MainActivity использует 1). */
        const val REQUEST_CODE_NOTIFICATION = 2
    }

    private lateinit var binding: ActivityGeneratorBinding
    private val topAdapter = GeneratorTopAdapter(
        onPin = { viewModel.pin(it) },
        onDiscard = { viewModel.discard(it) },
        onCopy = { cli -> copyCli(cli) },
        onCheckX2 = { cli -> checkInX2(cli) },
    )

    /** Этап 14 (P5): развернутость CLI карточки (клик по genBestCommand —
     *  toggle; render применяет актуальное состояние). */
    private var bestCommandExpanded = false

    /** ViewModel — фабрика с Android-зависимостями экрана (инъекции
     *  GeneratorViewModel; состояние — синглтон [GeneratorSessionState],
     *  команды — интенты [GeneratorService]; сама ViewModel — чистая
     *  JVM-логика). */
    private val viewModel: GeneratorViewModel by lazy {
        val prefs = getPreferences()
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = GeneratorViewModel(
                store = GeneratorSessionState,
                startCommand = { params, resume ->
                    GeneratorService.start(applicationContext, params, resume)
                },
                stopCommand = { GeneratorService.stop(applicationContext) },
                pinCommand = { cli -> OwnList.add(prefs, cli) },
                batteryLevel = { readBatteryPercent() },
            ) as T
        }).get(GeneratorViewModel::class.java)
    }

    /** K5a: подтверждение выхода при активной сессии (без него сессия
     *  терялась вместе с экраном). */
    private val exitGuard = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (viewModel.isRunning) showExitDialog() else finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGeneratorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.gen_title)

        // API 33+: уведомление-прогресс FGS видно только с POST_NOTIFICATIONS;
        // спрашиваем при первом входе на экран (не при повороте), старт
        // генерации от ответа не зависит.
        if (savedInstanceState == null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !PermissionUtils.hasNotificationPermission(this)
        ) {
            PermissionUtils.requestNotificationPermission(this, REQUEST_CODE_NOTIFICATION)
        }

        binding.genTopRecycler.layoutManager = LinearLayoutManager(this)
        binding.genTopRecycler.adapter = topAdapter
        binding.genStartStop.setOnClickListener {
            if (viewModel.isRunning) viewModel.stop() else requestStartWithBudgetCheck()
        }
        // Этап 14 (P5): настройки генератора — отдельный экран (PreferenceFragment).
        binding.genOpenSettings.setOnClickListener {
            startActivity(android.content.Intent(this, GeneratorSettingsActivity::class.java))
        }
        // Этап 14 (P5): действия карточки лучшей стратегии — копирование CLI
        // (ClipboardManager) и проверка в ручной диагностике (DiagnosticsActivity
        // с предзаполнением своей стратегии; сохранённый выбор не перезаписывается).
        binding.genBestCopy.setOnClickListener { copyCli(binding.genBestCommand.text?.toString()) }
        binding.genBestCheckX2.setOnClickListener { checkInX2(binding.genBestCommand.text?.toString()) }
        // Раскрытие CLI: клик по команде — toggle 6 строк / весь текст.
        binding.genBestCommand.setOnClickListener {
            bestCommandExpanded = !bestCommandExpanded
            applyBestCommandExpanded()
        }
        onBackPressedDispatcher.addCallback(this, exitGuard)

        // K4 (этап 6): диалог подтверждения скан-бюджета на экране
        // генератора — при достижении порога в ходе сессии пользователь
        // видит «Продолжить/Остановить», а не только уведомление.
        ScanBudget.observeDialog(this)

        // §8: сбор состояния — lifecycleScope + repeatOnLifecycle(STARTED).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed() // через exitGuard — K5a
        return true
    }

    /**
     * K5a (этап 7): подтверждение выхода при активной сессии.
     * «Свернуть» — Activity закрывается, сессия продолжается в сервисе;
     * «Остановить» — команда STOP и закрытие; «Отмена» — остаться.
     */
    private fun showExitDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.gen_exit_title)
            .setMessage(R.string.gen_exit_message)
            .setPositiveButton(R.string.gen_exit_minimize) { _, _ -> finish() }
            .setNeutralButton(R.string.gen_exit_stop) { _, _ ->
                viewModel.stop()
                finish()
            }
            .setNegativeButton(R.string.gen_exit_cancel) { dialog, _ -> dialog.dismiss() }
            .setCancelable(true)
            .show()
    }

    /**
     * K4 (этап 6), предстартовая политика скан-бюджета: верхняя оценка
     * соединений сессии ([ScanBudget.estimateConnections], кэш-попадания
     * уменьшают фактический объём — оценка сверху). Если текущее часовое
     * окно не покроет объём и не подтверждено — явный диалог
     * «Продолжить» ([ScanBudget.confirmCurrentWindow] + старт) /
     * «Отмена» (сессия не стартует).
     */
    private fun requestStartWithBudgetCheck() {
        val params = readParams()
        lifecycleScope.launch {
            val estimated = withContext(Dispatchers.IO) {
                val domains = DomainListUtils.getActiveDomains(applicationContext).size
                ScanBudget.estimateConnections(
                    populationSize = params.populationSize,
                    generations = params.generations,
                    runsPerCandidate = 2,
                    domainsPerRun = domains,
                    probeSites = QuickProbe.SITES.size,
                )
            }
            if (!ScanBudget.wouldAskInCurrentWindow(applicationContext, estimated)) {
                maybeOfferResume()
                return@launch
            }
            AlertDialog.Builder(this@GeneratorActivity)
                .setTitle(R.string.gen_budget_dialog_title)
                .setMessage(getString(R.string.gen_budget_dialog_message, estimated, ScanBudget.THRESHOLD))
                .setPositiveButton(R.string.budget_continue) { _, _ ->
                    ScanBudget.confirmCurrentWindow(applicationContext)
                    lifecycleScope.launch { maybeOfferResume() }
                }
                .setNegativeButton(R.string.budget_stop) { dialog, _ -> dialog.dismiss() }
                .setCancelable(false)
                .show()
        }
    }

    /**
     * K5b (этап 8): предложение возобновить прерванную сессию. Чекпоинт
     * совместим (сеть/профиль/параметры) — диалог «Продолжить с
     * поколения X/Y» / «Начать заново»; несовместим — только «Начать
     * заново» (не смешивать оценки разных условий). Чекпоинта нет — старт
     * с нуля без диалога.
     */
    private suspend fun maybeOfferResume() {
        val params = readParams()
        val store = SessionCheckpointStore.forContext(applicationContext)
        val checkpoint = withContext(Dispatchers.IO) { store.load() } ?: run {
            viewModel.start(params, resume = false)
            return
        }
        val fingerprint = withContext(Dispatchers.IO) {
            NetworkFingerprint.current(applicationContext)
        }
        val profileHash = GeneratorOrchestrator(applicationContext).currentProfileHash()
        val compatible = SessionCheckpointStore.isCompatible(
            checkpoint,
            fingerprint,
            profileHash,
            params,
        )
        if (compatible) {
            AlertDialog.Builder(this)
                .setTitle(R.string.gen_resume_title)
                .setMessage(
                    getString(
                        R.string.gen_resume_message,
                        checkpoint.generation,
                        params.generations,
                        fmt2(bestCheckpointFitness(checkpoint)),
                    ),
                )
                .setPositiveButton(R.string.gen_resume_continue) { _, _ ->
                    viewModel.start(params, resume = true)
                }
                .setNegativeButton(R.string.gen_resume_fresh) { _, _ ->
                    viewModel.start(params, resume = false)
                }
                .setCancelable(true)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.gen_resume_title)
                .setMessage(R.string.gen_resume_incompatible)
                .setPositiveButton(R.string.gen_resume_fresh) { _, _ ->
                    viewModel.start(params, resume = false)
                }
                .setNegativeButton(R.string.gen_exit_cancel) { dialog, _ -> dialog.dismiss() }
                .setCancelable(true)
                .show()
        }
    }

    /** Лучший fitness популяции чекпоинта (для сообщения диалога). */
    private fun bestCheckpointFitness(checkpoint: SessionCheckpoint): Float =
        checkpoint.population.maxOfOrNull { it.fitness } ?: 0f

    /** Параметры сессии из тех же префов, что читает GeneratorService. */
    private fun readParams(): GenerationParams {
        val prefs = applicationContext.getPreferences()
        return GenerationParams.fromPrefs { key -> prefs.getString(key, null) }
    }

    // ----------------------------------------------------------- рендер

    /** Рендер [io.github.romanvht.byedpi.generator.ui.GeneratorUiState] —
     *  единственный источник значений экрана. */
    private fun render(state: io.github.romanvht.byedpi.generator.ui.GeneratorUiState) {
        with(binding) {
            genBatteryWarning.isVisible = state.batteryWarning
            genSessionMessage.setText(
                when (state.sessionMessage) {
                    SessionMessage.RUNNING -> R.string.gen_msg_running
                    SessionMessage.TARGET_REACHED -> R.string.gen_msg_target
                    SessionMessage.GENERATIONS_DONE -> R.string.gen_msg_generations
                    SessionMessage.STOPPED -> R.string.gen_msg_stopped
                    SessionMessage.ERROR -> R.string.gen_msg_error
                    SessionMessage.INTERRUPTED -> R.string.gen_msg_interrupted
                    null -> R.string.gen_msg_idle
                },
            )

            val pinText = when (state.pinMessage) {
                PinMessage.PINNED -> R.string.gen_pinned
                PinMessage.PIN_FAILED -> R.string.gen_pin_failed
                PinMessage.DISCARDED -> R.string.gen_discarded
                null -> null
            }
            genPinMessage.isVisible = pinText != null
            if (pinText != null) genPinMessage.setText(pinText)

            genStartStop.setText(
                if (state.isRunning) R.string.gen_stop else R.string.gen_start,
            )

            val hasPlan = state.totalGenerations > 0
            genGenerationLabel.text = if (hasPlan) {
                getString(R.string.gen_generation_fmt, state.currentGeneration, state.totalGenerations)
            } else {
                getString(R.string.gen_generation_idle)
            }
            genGenerationProgress.max = state.totalGenerations.coerceAtLeast(1)
            genGenerationProgress.progress = state.currentGeneration

            genBestFitness.text = if (state.bestFitness >= 0f) {
                getString(R.string.gen_fitness_fmt, fmt2(state.bestFitness))
            } else {
                getString(R.string.gen_no_best)
            }
            genBestCommand.text = state.bestCli ?: getString(R.string.gen_no_best_cli)
            applyBestCommandExpanded()

            val metricsVisible = state.bestHttps != null || state.bestVideo != null
            genBestMetricsLayout.isVisible = metricsVisible
            state.bestHttps?.let { genBestHttps.progress = (it * 100).roundToInt() }
            state.bestVideo?.let { genBestVideo.progress = (it * 100).roundToInt() }

            genImportanceLowConfidence.isVisible = state.importanceLowConfidence
            genImportanceText.text = if (state.importantParams.isEmpty()) {
                getString(R.string.gen_no_importance)
            } else {
                state.importantParams.joinToString("\n") {
                    getString(R.string.gen_importance_row_fmt, it.name, fmt2(it.importance.toFloat()))
                }
            }

            topAdapter.submit(state.topStrategies, state.canPinTop)

            genErrorText.isVisible = state.error != null
            state.error?.let { genErrorText.text = getString(R.string.gen_error_fmt, it) }
        }
    }

    private fun fmt2(value: Float): String =
        String.format(Locale.US, "%.2f", value)

    // ------------------------------------------------ этап 14 (P5): действия

    /** CLI, пригодный для действий (не заглушка «нет стратегии»). */
    private fun actionableCli(text: String?): String? =
        text?.takeIf { it.isNotBlank() && it != getString(R.string.gen_no_best_cli) }

    /** «Копировать CLI»: ClipboardManager + тост-подтверждение. */
    private fun copyCli(text: String?) {
        val cli = actionableCli(text) ?: return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            ?: return
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText(getString(R.string.gen_best_title), cli),
        )
        Toast.makeText(this, R.string.gen_cli_copied, Toast.LENGTH_SHORT).show()
    }

    /** «Проверить в X2»: ручная диагностика с предзаполнением своей
     *  стратегии (intent-extra; сохранённый выбор не перезаписывается). */
    private fun checkInX2(text: String?) {
        val cli = actionableCli(text) ?: return
        val intent = android.content.Intent(this, DiagnosticsActivity::class.java)
            .putExtra(DiagnosticsActivity.EXTRA_PREFILL_CUSTOM_ARGS, cli)
        startActivity(intent)
    }

    /** Раскрытие CLI карточки: 6 строк (свернуто) / весь текст. */
    private fun applyBestCommandExpanded() {
        if (bestCommandExpanded) {
            binding.genBestCommand.maxLines = Int.MAX_VALUE
            binding.genBestCommand.ellipsize = null
        } else {
            binding.genBestCommand.maxLines = 6
            binding.genBestCommand.ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    // ------------------------------------------------------- инъекции

    /** Заряд батареи в процентах (BatteryManager, без разрешений §8).
     *  Недоступен (эмулятор/service) — < 0: предупреждение не показывается. */
    private fun readBatteryPercent(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return -1
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 1..100) level else -1
    }
}
