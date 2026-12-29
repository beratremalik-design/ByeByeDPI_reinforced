package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.LegacyStrategyPack
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.services.DiagnosticsService
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.ClipboardUtils
import io.github.romanvht.byedpi.utility.DiagnosticStorage
import io.github.romanvht.byedpi.utility.DiagnosticsEngine
import io.github.romanvht.byedpi.utility.ScanBudget
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.launch

/**
 * U7: экран «Диагностика» — живёт в настройках (кнопка не на главном
 * окне). Формирует отчёт локально; сетевых отправок нет — доставка v1 =
 * [Скопировать] / [Поделиться] (ACTION_SEND) и сохранение в папку
 * X2_diagnostic_tests (U6), нулевой сетевой след.
 *
 * «Тест-диагностика-X2 выбранной стратегии» — окружение + «напрямую»
 * один раз, затем выбранная стратегия ×2 (чекер 27 + проба 6 + DNS),
 * метки «Стратегия A1 — запуск 1/2», сравнение прогонов (адаптация ТСПУ).
 *
 * «Тест-диагностика-X2 полного пака стратегий» — все 30 стратегий ×2,
 * полные результаты по доменам; экспресс-набор не применяется.
 *
 * W1 (п.8): сами прогоны выполняет foreground-сервис
 * [DiagnosticsService] — экран можно свободно покидать и поворачивать,
 * сканирование не прерывается; данные не «умирают» вместе с Activity.
 * Активность только подписана на состояние сервиса и рисует его.
 *
 * Кнопка «Стоп» прерывает сканирование сервиса и очищает собранные
 * данные (как если бы запуска не производилось). «Открыть папку с
 * тестом» открывает папку последнего сохранённого сканирования —
 * указатель персистится (W1), после рестарта приложения работает.
 */
class DiagnosticsActivity : BaseActivity() {

    private lateinit var providerInput: TextInputEditText
    private lateinit var noteInput: TextInputEditText
    private lateinit var strategyPicker: MaterialAutoCompleteTextView
    private lateinit var customLayout: TextInputLayout
    private lateinit var customInput: TextInputEditText
    private lateinit var startButton: MaterialButton
    private lateinit var stopButton: MaterialButton
    private lateinit var fullPackButton: MaterialButton
    private lateinit var openFolderButton: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var statusView: MaterialTextView
    private lateinit var resultView: MaterialTextView
    private lateinit var buttonsRow: View

    /** Выбор после диалога хранилища: куда продолжать. */
    private enum class Pending { NONE, SINGLE, FULLPACK }
    private var pendingAction = Pending.NONE

    /** Последний выбор в выпадающем списке, не являющийся «своей стратегией». */
    private var lastPackChoice: String = "A1"

    /** Идентификаторы уже отрисованных событий состояния (runId). */
    private var renderedRunId = 0
    private var renderedFinishHandled = false

    private val pickerItems: List<String> by lazy {
        // D-3: «Диагностика» работает с ПРЕЖНИМ паком 30 (коды A1..C10):
        // зашифрованные 30 стратегий остались только здесь; стандартный
        // автоподбор идёт по паку S (см. DefaultStrategyPack).
        (0 until LegacyStrategyPack.PACK.size).map { StrategyCodes.legacyCodeFor(it) } +
            getString(R.string.diag_custom_strategy_item)
    }

    private val treePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri != null && DiagnosticStorage.setPickedTreeUri(this, uri)) {
                Toast.makeText(this, R.string.diag_storage_saved, Toast.LENGTH_SHORT).show()
                runPending()
            } else if (uri == null) {
                // отменили выбор — действие не выполняем молча
                pendingAction = Pending.NONE
            } else {
                Toast.makeText(this, R.string.diag_storage_failed, Toast.LENGTH_LONG).show()
                pendingAction = Pending.NONE
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        providerInput = findViewById(R.id.diagProvider)
        noteInput = findViewById(R.id.diagNote)
        strategyPicker = findViewById(R.id.diagStrategyPicker)
        customLayout = findViewById(R.id.diagCustomLayout)
        customInput = findViewById(R.id.diagCustomInput)
        startButton = findViewById(R.id.diagStart)
        stopButton = findViewById(R.id.diagStop)
        fullPackButton = findViewById(R.id.diagFullPack)
        openFolderButton = findViewById(R.id.diagOpenFolder)
        progress = findViewById(R.id.diagProgress)
        statusView = findViewById(R.id.diagStatus)
        resultView = findViewById(R.id.diagResult)
        buttonsRow = findViewById(R.id.diagButtonsRow)

        val prefs = getPreferences()
        providerInput.setText(prefs.getStringNotNull("diagnostic_provider", ""))
        noteInput.setText(prefs.getStringNotNull("diagnostic_note", ""))

        // Выбор стратегии: прошлый выбор пользователя, иначе текущая стратегия
        // пака, иначе A1 (список «вставить свою стратегию…» замыкает меню).
        val savedChoice = prefs.getStringNotNull("diagnostic_strategy_choice", "")
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val current = prefs.getCmdArgs()
        lastPackChoice = when {
            savedChoice.isNotBlank() && savedChoice != CHOICE_CUSTOM &&
                StrategyCodes.legacyIndexOrNull(savedChoice) != null -> savedChoice
            StrategyCodes.legacyIndexOrNull(StrategyCodes.displayFor(current, sni)) != null ->
                StrategyCodes.displayFor(current, sni)
            else -> "A1"
        }
        strategyPicker.setSimpleItems(pickerItems.toTypedArray())
        val savedCustom = prefs.getStringNotNull("diagnostic_custom_args", "")
        if (savedChoice == CHOICE_CUSTOM && savedCustom.isNotBlank()) {
            strategyPicker.setText(getString(R.string.diag_custom_strategy_item), false)
            customLayout.isVisible = true
            customInput.setText(savedCustom)
        } else {
            strategyPicker.setText(lastPackChoice, false)
        }

        // Этап 14 (P5): «Проверить в X2» из генератора — предзаполнение
        // «своей стратегии» через intent-extra. РУЧНОЙ сценарий не меняется:
        // сохранённый выбор/аргументы в префах не читаются вслепую и не
        // перезаписываются — extra имеет приоритет ТОЛЬКО в этом запуске.
        intent.getStringExtra(EXTRA_PREFILL_CUSTOM_ARGS)?.takeIf { it.isNotBlank() }?.let { cli ->
            strategyPicker.setText(getString(R.string.diag_custom_strategy_item), false)
            customLayout.isVisible = true
            customInput.setText(cli)
        }

        strategyPicker.setOnItemClickListener { _, _, position, _ ->
            if (position >= pickerItems.size - 1) {
                // «вставить свою стратегию…» — показать скрытое поле
                customLayout.isVisible = true
                customInput.requestFocus()
                saveChoice(CHOICE_CUSTOM)
            } else {
                lastPackChoice = pickerItems[position]
                customLayout.isVisible = false
                customInput.setText("")
                saveChoice(lastPackChoice)
            }
        }

        // Поле опустело — деактивировать и скрыть; повторная активация —
        // выбором пункта «вставить свою стратегию…»
        customInput.doAfterTextChanged { text ->
            if (customLayout.isVisible && text.isNullOrBlank()) {
                customLayout.isVisible = false
                strategyPicker.setText(lastPackChoice, false)
                saveChoice(lastPackChoice)
            }
        }

        startButton.setOnClickListener {
            if (DiagnosticsService.isRunning) return@setOnClickListener
            if (TestService.isRunning) {
                Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveOptionalFields()
            beforeRun(Pending.SINGLE)
        }

        fullPackButton.setOnClickListener {
            if (DiagnosticsService.isRunning) return@setOnClickListener
            if (TestService.isRunning) {
                Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveOptionalFields()
            beforeRun(Pending.FULLPACK)
        }

        stopButton.setOnClickListener {
            // W1: остановка через сервис; экран обновится из состояния
            DiagnosticsService.stop(this)
        }

        openFolderButton.setOnClickListener {
            // W1: сначала результат текущего прогона, затем персистентный
            // указатель, затем fallback «последняя датная папка»
            val saved = DiagnosticsService.state.value.saved
                ?: DiagnosticStorage.lastSavedScan(this)
            if (saved == null) {
                Toast.makeText(this, R.string.diag_no_reports_yet, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                startActivity(saved.openIntent)
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.diag_open_failed, saved.location),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

        findViewById<MaterialButton>(R.id.diagCopy).setOnClickListener {
            DiagnosticsService.state.value.report?.let { report ->
                ClipboardUtils.copy(this, report, getString(R.string.diagnostics))
                Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<MaterialButton>(R.id.diagShare).setOnClickListener {
            DiagnosticsService.state.value.report?.let { report ->
                // v1: системный шеринг (Telegram/почта/любой канал) —
                // приложение само ничего не отправляет и никуда не ходит.
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, report)
                startActivity(Intent.createChooser(send, getString(R.string.diag_share)))
            }
        }

        // W1: экран — только отражение состояния сервиса
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DiagnosticsService.state.collect { renderState(it) }
            }
        }

        // D-4/2 (план §6): диалог подтверждения скан-бюджета (порог
        // 1500 соединений/час) — экран Диагностики тоже участвует
        ScanBudget.observeDialog(this)
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    private fun saveChoice(value: String) {
        getPreferences().edit { putString("diagnostic_strategy_choice", value) }
        if (value == CHOICE_CUSTOM) {
            getPreferences().edit {
                putString("diagnostic_custom_args", customInput.text?.toString()?.trim() ?: "")
            }
        }
    }

    private fun saveOptionalFields() {
        val prefs = getPreferences()
        prefs.edit {
            putString("diagnostic_provider", providerInput.text?.toString()?.trim() ?: "")
            putString("diagnostic_note", noteInput.text?.toString()?.trim() ?: "")
            putString("diagnostic_custom_args", customInput.text?.toString()?.trim() ?: "")
        }
    }

    /**
     * Перед первым прогоном на Android 11+ (где проводник не заглядывает
     * в Android/data) предлагаем выбрать постоянную папку для отчётов;
     * пользователь может остаться в папке приложения.
     */
    private fun beforeRun(action: Pending) {
        pendingAction = action
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            DiagnosticStorage.usesAppFolder(this)
        ) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.diag_storage_title))
                .setMessage(getString(R.string.diag_storage_message))
                .setPositiveButton(getString(R.string.diag_storage_pick)) { _, _ ->
                    treePickerLauncher.launch(null)
                }
                .setNegativeButton(getString(R.string.diag_storage_app)) { _, _ ->
                    runPending()
                }
                .show()
        } else {
            runPending()
        }
    }

    private fun runPending() {
        val action = pendingAction
        pendingAction = Pending.NONE
        when (action) {
            Pending.SINGLE -> runSingle()
            Pending.FULLPACK -> runFullPack()
            Pending.NONE -> Unit
        }
    }

    // ---------- запуск одиночного X2 ----------

    private fun runSingle() {
        if (DiagnosticsService.isRunning) return
        val prefs = getPreferences()
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val isCustom = strategyPicker.text?.toString() == getString(R.string.diag_custom_strategy_item)

        val command: String
        val displayCode: String
        val sourceLabel: String
        if (isCustom) {
            val raw = customInput.text?.toString()?.trim().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, R.string.diag_custom_empty, Toast.LENGTH_SHORT).show()
                return
            }
            command = raw.replace("{sni}", "\"$sni\"")
            displayCode = getString(R.string.diag_custom_display)
            sourceLabel = getString(R.string.diag_source_custom)
        } else {
            val code = strategyPicker.text?.toString()?.trim().orEmpty()
            val index = StrategyCodes.legacyIndexOrNull(code)
            if (index == null) {
                Toast.makeText(this, R.string.diag_custom_empty, Toast.LENGTH_SHORT).show()
                return
            }
            command = LegacyStrategyPack.PACK[index].replace("{sni}", "\"$sni\"")
            displayCode = code
            sourceLabel = getString(R.string.diag_source_selected)
        }

        // Движок приложения: тест идёт через него, только если его
        // стратегия совпадает с выбранной; иначе просим остановить.
        val engineAlive = NativeEngine.running(this) != null || appStatus.first == io.github.romanvht.byedpi.data.AppStatus.Running
        val useRunningEngine: Boolean
        if (engineAlive) {
            val currentMatches = !isCustom &&
                StrategyCodes.displayFor(prefs.getCmdArgs(), sni) == displayCode
            if (!currentMatches) {
                Toast.makeText(this, R.string.diag_stop_engine_first, Toast.LENGTH_LONG).show()
                return
            }
            useRunningEngine = true
        } else {
            useRunningEngine = false
        }

        DiagnosticsService.startSingle(
            this,
            command,
            displayCode,
            sourceLabel,
            isCustom,
            useRunningEngine,
        )
    }

    // ---------- запуск X2 полного пака ----------

    private fun runFullPack() {
        if (DiagnosticsService.isRunning) return
        if (NativeEngine.running(this) != null || appStatus.first == io.github.romanvht.byedpi.data.AppStatus.Running) {
            Toast.makeText(this, R.string.diag_stop_engine_first, Toast.LENGTH_LONG).show()
            return
        }
        DiagnosticsService.startFullPack(this)
    }

    // ---------- отрисовка состояния сервиса (W1) ----------

    private fun renderState(state: DiagnosticsService.RunState) {
        if (state.runId != renderedRunId) {
            renderedRunId = state.runId
            renderedFinishHandled = false
            if (state.isRunning) {
                // новый прогон: экран сбрасывается
                resultView.text = ""
                resultView.isVisible = false
                buttonsRow.isVisible = false
                statusView.text = state.progressText(this)
            }
        }
        when {
            state.isRunning -> {
                setBusy(true)
                statusView.text = state.progressText(this)
                updateProgress(state)
            }
            state.isStopping -> setBusy(true)
            state.finished && !renderedFinishHandled -> {
                renderedFinishHandled = true
                setBusy(false)
                val saved = state.saved
                statusView.text = when {
                    saved != null -> getString(R.string.diag_saved, saved.location)
                    state.saveFailed -> getString(R.string.diag_save_failed)
                    state.error != null -> getString(R.string.diag_failed, state.error)
                    else -> ""
                }
                // Полотно полного пака в интерфейс не выводим — только файл
                if (state.kind == DiagnosticsService.Kind.SINGLE) {
                    state.report?.let { showResult(it) }
                }
            }
            state.stopped && !renderedFinishHandled -> {
                renderedFinishHandled = true
                setBusy(false)
                resultView.text = ""
                resultView.isVisible = false
                buttonsRow.isVisible = false
                statusView.text = getString(R.string.diag_stopped)
            }
        }
    }

    private fun updateProgress(state: DiagnosticsService.RunState) {
        if (state.kind == DiagnosticsService.Kind.FULLPACK && state.runsTotal > 0) {
            progress.isIndeterminate = false
            progress.max = state.runsTotal
            progress.setProgressCompat(state.runsDone, true)
        } else {
            progress.isIndeterminate = true
        }
    }

    private fun showResult(report: String) {
        resultView.text = report
        resultView.isVisible = true
        buttonsRow.isVisible = true
    }

    private fun setBusy(busy: Boolean, statusText: String? = null) {
        startButton.isEnabled = !busy
        fullPackButton.isEnabled = !busy
        stopButton.isVisible = busy
        progress.isVisible = busy
        if (statusText != null) statusView.text = statusText
        if (busy) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    companion object {
        const val CHOICE_CUSTOM = "custom"

        /** Этап 14 (P5): intent-extra «Проверить в X2» из генератора —
         *  CLI стратегии для предзаполнения «своей стратегии» (вызывающий
         *  — [GeneratorActivity]; см. KDoc onCreate). */
        const val EXTRA_PREFILL_CUSTOM_ARGS = "io.github.romanvht.byedpi.extra.GEN_CHECK_X2"
    }
}
