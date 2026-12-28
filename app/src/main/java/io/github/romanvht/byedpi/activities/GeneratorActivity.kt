package io.github.romanvht.byedpi.activities

import android.os.BatteryManager
import android.os.Bundle
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.databinding.ActivityGeneratorBinding
import io.github.romanvht.byedpi.generator.cache.StrategyCache
import io.github.romanvht.byedpi.generator.orchestrator.GeneratorOrchestrator
import io.github.romanvht.byedpi.generator.ui.BestMetrics
import io.github.romanvht.byedpi.generator.ui.GeneratorTopAdapter
import io.github.romanvht.byedpi.generator.ui.GeneratorViewModel
import io.github.romanvht.byedpi.generator.ui.PinMessage
import io.github.romanvht.byedpi.generator.ui.SessionMessage
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Экран «Умный генератор» (Шаг 7, master-promt_v2 «АРХИТЕКТУРА» §8):
 * Views + ViewBinding (Compose в проекте нет), панк-гамма BaseActivity.
 *
 * - состояние — [GeneratorViewModel] ([GeneratorUiState], StateFlow);
 *   сбор — lifecycleScope + repeatOnLifecycle(STARTED) (§8; собирается
 *   StateFlow СОСТОЯНИЯ, не cold flow сессии: повторный сбор cold flow
 *   запустил бы НОВУЮ сессию при возврате на экран — сессия живёт в
 *   ViewModel и гасится закрытием экрана/кнопкой, ≤ 2 с, нюансы п. 9/13);
 * - сессия — GeneratorOrchestrator.run (suspend-путь Шага 6; тот же
 *   поток событий, что и runFlow — контракт Шага 6);
 * - «Закрепить» → OwnList.add (дедуп по тексту готов, грилинг A5);
 * - прогресс-бары https/видео карточки — из кэша (Шаг 4) ПОСЛЕ
 *   терминала сессии ([StrategyCache], локальный JSON — без сети);
 * - дисклеймер батареи §8 — BatteryManager при старте (заряд < 20 %);
 * - вход — пункт хаба «Режимы» (ModesActivity); ручная проверка
 *   вёрстки на устройстве — пользователь (критерии приёмки №6–№8).
 */
class GeneratorActivity : BaseActivity() {

    private lateinit var binding: ActivityGeneratorBinding
    private val topAdapter = GeneratorTopAdapter(
        onPin = { viewModel.pin(it) },
        onDiscard = { viewModel.discard(it) },
    )

    /** ViewModel — фабрика с Android-зависимостями экрана (инъекции
     *  GeneratorViewModel; сама ViewModel — чистая JVM-логика). */
    private val viewModel: GeneratorViewModel by lazy {
        val prefs = getPreferences()
        val orchestrator = GeneratorOrchestrator(applicationContext)
        val cache = StrategyCache.forContext(applicationContext)
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = GeneratorViewModel(
                starter = { params, onEvent -> orchestrator.run(params, onEvent) },
                pinCommand = { cli -> OwnList.add(prefs, cli) },
                snapshotProvider = { cli, fingerprint -> loadBestMetrics(cache, cli, fingerprint) },
                batteryLevel = { readBatteryPercent() },
            ) as T
        }).get(GeneratorViewModel::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGeneratorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.gen_title)

        binding.genTopRecycler.layoutManager = LinearLayoutManager(this)
        binding.genTopRecycler.adapter = topAdapter
        binding.genStartStop.setOnClickListener {
            if (viewModel.isRunning) viewModel.stop() else viewModel.start()
        }

        // §8: сбор состояния — lifecycleScope + repeatOnLifecycle(STARTED).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    // ----------------------------------------------------------- рендер

    /** Рендер [GeneratorUiState] — единственный источник значений экрана. */
    private fun render(state: io.github.romanvht.byedpi.generator.ui.GeneratorUiState) {
        with(binding) {
            genBatteryWarning.isVisible = state.batteryWarning
            genSessionMessage.setText(
                when (state.sessionMessage) {
                    SessionMessage.RUNNING -> R.string.gen_msg_running
                    SessionMessage.TARGET_REACHED -> R.string.gen_msg_target
                    SessionMessage.GENERATIONS_DONE -> R.string.gen_msg_generations
                    SessionMessage.STOPPED -> R.string.gen_msg_stopped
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

    // ------------------------------------------------------- инъекции

    /**
     * Метрики лучшей стратегии для баров карточки (§8): запись кэша по cli
     * (Шаг 4; локальный JSON, без сети; all() — без reuse-политики get:
     * карточка показывает ЧЕСТНЫЕ метрики последнего прогона даже слабой
     * стратегии — stale/TTL решают reuse, не отображение).
     */
    private suspend fun loadBestMetrics(
        cache: StrategyCache,
        cli: String,
        @Suppress("UNUSED_PARAMETER") fingerprint: String,
    ): BestMetrics? {
        val entry = cache.all().firstOrNull { it.cli == cli } ?: return null
        return BestMetrics(https = entry.result.https, videoStart = entry.result.videoStart)
    }

    /** Заряд батареи в процентах (BatteryManager, без разрешений §8).
     *  Недоступен (эмулятор/service) — < 0: предупреждение не показывается. */
    private fun readBatteryPercent(): Int {
        val bm = getSystemService(BatteryManager::class.java) ?: return -1
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 1..100) level else -1
    }
}
