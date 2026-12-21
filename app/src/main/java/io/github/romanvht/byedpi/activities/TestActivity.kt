package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.content.res.ColorStateList
import android.net.VpnService
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.adapters.StrategyResultAdapter
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.data.StrategyResult
import io.github.romanvht.byedpi.data.TestState
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.NetworkProfiles
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.ScanBudget
import io.github.romanvht.byedpi.utility.TestOptionsRegistry
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * D-5/3 (план v7.3 §5): экран «Подбор стратегий» (W5) модифицирован в
 * «Экспериментальные тесты» (грилинг Q3 — развитие, не новый экран).
 * Лаборатория пользователя: прогон одиночной стратегии или набора
 * (ВКЛЮЧЕННЫЕ записи Своего списка «cN» / свои строки экрана) с полным
 * набором опций и индикатором их состояния; результаты — поставщик
 * Своего списка (чекбоксы «в Свой список» + «Добавить отмеченные»,
 * дедуп OwnList.add).
 *
 * D-5/3fix1 (отчёт пользователя 2026-12-22): пак «Стандартный список»
 * (№1..№22) из набора УБРАН — не отображается и не задействуется:
 * экспериментальный прогон — методика ручного подбора и тестирования
 * ТОЛЬКО стратегий, придуманных самим пользователем; набор по умолчанию
 * ПУСТ (минимум 1 выбирается на экране, guard остался). Свои строки
 * экрана удаляются ЯВНЫМ режимом с чекбоксами — механика D-5/2fix1
 * «Своего списка»: «Удалить…» → отметки (текст развёрнут полностью) →
 * «Выбрать все»/«Отмена»/«Удалить (N)» → подтверждение; Back в режиме
 * выходит из режима, а не закрывает диалог; записи Своего списка в
 * режиме не участвуют (управляются на своём экране).
 *
 * Dry-run (план §2.4): прогон идёт с флагом EXPERIMENTAL — по завершении
 * НЕ применяет стратегию, НЕ пишет профиль сети и RTT-базу, НЕ обновляет
 * State автоподбора (контур AutopilotManager не вызывается); победитель
 * виден в таблице, лучшие строки переносятся в Свой список вручную.
 * Скан-бюджет и паузы D-4 действуют штатно (тот же TestService).
 *
 * Входы: пункт хаба «Режимы» (первичный) + долгий тап по «Автоподбор»
 * (ярлык с W5 — одиночная view, урок D-5/2fix1 §3.2 соблюдён).
 * Обычный «Автоподбор» (тап) не меняется (приёмка D-5/3 п.8).
 *
 * Опции — TestOptionsRegistry: тумблеры экрана читают/пишут СОБСТВЕННЫЕ
 * lab-ключи реестра (byedpi_exp_opt_*), НЕ глобальные ключи «Настроек»
 * (D-5/3fix2: глобальное состояние профиля сети — рандомизация/DoH/
 * джиттер — молча наследовалось лабораторией, прогон терял эталонность
 * («Автоподбор» 25/27, лаборатория 0), и мутировало настройки рабочего
 * движка при отщёлкивании). Прогон по умолчанию ЭТАЛОННЫЙ (стратегии
 * тестируются как есть); опция применяется только при явном включении.
 * Индикатор над прогрессом живой (до и во время прогона); несовместимая
 * опция на прогоне «отщёлкивается» в свой lab-ключ с toast (ОВ-1),
 * прогон продолжается. Старт при работающем движке запрещён
 * (diag_stop_engine_first — как у «Автоподбора»); dry-run движок
 * пользователя не трогает.
 *
 * Таблица результатов не персистится (dry-run в TestService не вызывает
 * saveResults; журнал — вне D-5, backlog).
 *
 * Тематика — панк-оверлей BaseActivity (W11).
 */
class TestActivity : BaseActivity() {

    private lateinit var strategiesRecyclerView: RecyclerView
    private lateinit var progressTextView: TextView
    private lateinit var disclaimerTextView: TextView
    private lateinit var optionsIndicatorTextView: TextView
    private lateinit var startStopButton: MaterialButton
    private lateinit var selectButton: MaterialButton
    private lateinit var paramsButton: MaterialButton
    private lateinit var addSelectedButton: MaterialButton
    private lateinit var modeToggle: MaterialButtonToggleGroup
    private lateinit var optionsExpandIcon: ImageView
    private lateinit var optionsContainer: LinearLayout
    /** D-5/3fix3: подсказка в карточке «Опции» (видна в раскрытом виде). */
    private lateinit var optionsHintTextView: TextView
    private lateinit var strategyAdapter: StrategyResultAdapter
    private lateinit var cmdHistoryUtils: HistoryUtils

    private val strategies = mutableListOf<StrategyResult>()
    private var renderedRunId = -1L
    private val isTesting: Boolean get() = TestService.isRunning
    private val prefs by lazy { getPreferences() }

    // ---------- D-5/3: набор прогона (сессия, не персистится) ----------

    /** Режим прогона: одиночная стратегия (радио-выбор) или несколько. */
    private var singleMode = true

    /** Ключи выбранных элементов набора (см. RunItem.key). */
    private val selectedKeys = mutableSetOf<String>()

    /** Свои строки набора (добавлены на экране; в OwnList не пишутся). */
    private val customItems = mutableListOf<String>()

    // ---------- D-5/3fix1: режим удаления своих строк (механика D-5/2fix1) ----------

    /**
     * Режим удаления в диалоге набора: строки своих строк показывают
     * чекбоксы-отметки, записи Своего списка скрыты (удаляются на своём
     * экране), удаление — после подтверждения.
     */
    private var selectDeleteMode = false

    /** Отмеченные к удалению ключи своих строк (валидны только в режиме). */
    private val deleteMarks = mutableSetOf<String>()

    /** Панели/кнопки диалога набора (перестраиваются на каждое открытие). */
    private var selectAddBar: View? = null
    private var selectDeleteBar: View? = null
    private var selectDeleteButton: MaterialButton? = null
    private var selectAllMarksButton: MaterialButton? = null
    private var applyDeleteMarksButton: MaterialButton? = null

    /** Карточка опций развёрнута (сворачиваемая, старт — свёрнута). */
    private var optionsExpanded = false

    /** Тумблеры опций экрана (построены из реестра, по option.id). */
    private val optionSwitches = mutableMapOf<String, SwitchMaterial>()

    /**
     * Guard программной синхронизации тумблеров: setChecked вызывает
     * listener при смене состояния — экранная пересинхронизация не должна
     * писать pref-ключи (пишет только РЕАЛЬНЫЙ тап пользователя).
     */
    private var syncingOptions = false

    /**
     * Элемент набора прогона. Команда — КАК В OwnList ({sni} не тронут).
     * D-5/3fix1: detail непустой всегда — паковык «только код» ушли вместе
     * с паком из набора, у всех элементов показывается свой текст.
     */
    private data class RunItem(
        val key: String,
        val label: String,
        val detail: String,
        val command: String,
    )

    // ---------- диалог выбора (пересобирается на открытие) ----------

    private var selectRowsContainer: LinearLayout? = null
    private var selectItems: List<RunItem> = emptyList()

    companion object {
        private const val OWN_KEY_PREFIX = "o:"
        private const val CUSTOM_KEY_PREFIX = "x:"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)
        setContentView(R.layout.activity_proxy_test)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.exp_title)

        cmdHistoryUtils = HistoryUtils(this)
        strategiesRecyclerView = findViewById(R.id.strategiesRecyclerView)
        startStopButton = findViewById(R.id.startStopButton)
        progressTextView = findViewById(R.id.progressTextView)
        disclaimerTextView = findViewById(R.id.disclaimerTextView)
        optionsIndicatorTextView = findViewById(R.id.expOptionsIndicator)
        selectButton = findViewById(R.id.expSelectButton)
        paramsButton = findViewById(R.id.expParamsButton)
        addSelectedButton = findViewById(R.id.expAddSelectedButton)
        modeToggle = findViewById(R.id.expModeToggle)
        optionsExpandIcon = findViewById(R.id.expOptionsExpandIcon)
        optionsContainer = findViewById(R.id.expOptionsContainer)
        optionsHintTextView = findViewById(R.id.expOptionsHint)

        strategyAdapter = StrategyResultAdapter(this,
            onApply = { command ->
                addToHistory(command)
            },
            onOwnChecksChanged = { updateAddSelectedState() },
        )

        strategiesRecyclerView.layoutManager = LinearLayoutManager(this)
        strategiesRecyclerView.adapter = strategyAdapter

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TestService.state.collect { state ->
                    renderState(state)
                    if (!state.isLoaded && !state.isRunning) TestService.loadResults(applicationContext)
                }
            }
        }

        // D-4/2 (план §6): диалог подтверждения скан-бюджета (порог
        // 1500 соединений/час) — экран Экспериментальных тестов участвует
        ScanBudget.observeDialog(this)

        // D-5/3fix1: набор по умолчанию ПУСТ — методика ручного подбора
        // (стратегии выбираются на экране; минимум 1 проверяет Старт).

        buildOptionsControls()
        findViewById<View>(R.id.expOptionsHeader).setOnClickListener { toggleOptionsExpanded() }

        modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (checkedId == R.id.expModeMulti) singleMode = !isChecked
        }
        modeToggle.check(R.id.expModeSingle)

        selectButton.setOnClickListener { showSelectDialog() }
        paramsButton.setOnClickListener { openParams() }
        addSelectedButton.setOnClickListener { addSelectedToOwn() }

        startStopButton.setOnClickListener {
            startStopButton.isClickable = false

            if (isTesting) TestService.stop() else startExperimentalRun()

            startStopButton.postDelayed({ startStopButton.isClickable = true }, 1000)
        }

        startStopButton.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                startStopButton.strokeWidth = 10
                startStopButton.strokeColor = ColorStateList.valueOf(android.graphics.Color.argb(100, 0, 0, 0))
            } else {
                startStopButton.strokeWidth = 0
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isTesting && appStatus.first == AppStatus.Running) {
                    val intent = Intent(this@TestActivity, MainActivity::class.java)
                    intent.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    startActivity(intent)
                }
                finish()
            }
        })

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
    }

    override fun onResume() {
        super.onResume()
        // D-5/3: возврат с «Своего списка»/настроек — счётчик набора,
        // тумблеры и индикатор опций пересинхронизируются (D-5/3fix2:
        // опции — lab-ключи лаборатории; состояние переживает рестарт
        // процесса, но НЕ наследует правки «Настроек» и профилей сетей).
        refreshSelectionSummary()
        refreshOptionsControls()
        refreshOptionsIndicator()
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_test, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_copy_log -> {
                copyLog()
                true
            }
            R.id.action_settings -> {
                openParams()
                true
            }
            android.R.id.home -> {
                onBackPressedDispatcher.onBackPressed()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ---------- набор прогона ----------

    /**
     * Элементы набора на текущем состоянии списков: ВКЛЮЧЕННЫЕ записи
     * Своего списка (код «cN» — конвенция пулов D-5/2; выключенные записи
     * исключены прогоном «Своих стратегий» и здесь) и свои строки экрана.
     * D-5/3fix1: пак «Стандартный список» НЕ входит — не отображается и не
     * задействуется (методика ручного подбора СВОИХ стратегий).
     * Команды — как в OwnList: {sni} подставляет TestService.
     */
    private fun selectionItems(): List<RunItem> {
        val items = mutableListOf<RunItem>()
        OwnList.enabledCommands(prefs).forEachIndexed { index, text ->
            items.add(RunItem(
                key = OWN_KEY_PREFIX + index,
                label = "c${index + 1}",
                detail = text,
                command = text,
            ))
        }
        customItems.forEachIndexed { index, text ->
            items.add(RunItem(
                key = CUSTOM_KEY_PREFIX + text,
                label = getString(R.string.exp_custom_label, index + 1),
                detail = text,
                command = text,
            ))
        }
        return items
    }

    /** Число выбранных элементов набора (для кнопки «Стратегии: N»). */
    private fun selectedCount(): Int = selectionItems().count { it.key in selectedKeys }

    /** Команды выбранного набора; null — ничего не выбрано (минимум 1). */
    private fun selectedCommands(): List<String>? {
        val items = selectionItems()
        val commands = items.filter { it.key in selectedKeys }.map { it.command }
        return commands.takeIf { it.isNotEmpty() }
    }

    /** Кнопка «Стратегии: N» — живой счётчик набора. */
    private fun refreshSelectionSummary() {
        selectButton.text = getString(R.string.exp_select_button, selectedCount())
    }

    /** Старт экспериментального прогона по выбранному набору. */
    private fun startExperimentalRun() {
        val commands = selectedCommands()
        if (commands == null) {
            // Минимум 1 выбранная стратегия (план §5 п.2).
            Toast.makeText(this, R.string.exp_need_selection, Toast.LENGTH_LONG).show()
            return
        }
        // D-5/3fix2 (отчёт пользователя 2026-12-22: все стратегии дают 0):
        // в D-5/3 прогон лаборатории стартовал при работающем движке —
        // ServiceManager.waitStop() молча гасил ЕГО (dry-run, который
        // «не применяет стратегию», выключал пользователю VPN/Прокси и
        // после прогона не возвращал; осиротевший движок — редкий кейс —
        // вообще не останавливался и занимал порт: все стратегии падали
        // в 0 без видимой причины). Теперь — то же правило, что у
        // эталонного «Автоподбора» (AutopilotManager.runFullCycle):
        // движок должен быть остановлен, прогон поднимет его сам.
        if (NativeEngine.running(this) != null) {
            Toast.makeText(this, R.string.diag_stop_engine_first, Toast.LENGTH_LONG).show()
            return
        }
        TestService.start(this, commands)
    }

    // ---------- диалог выбора стратегий ----------

    /**
     * Диалог набора: строки с чекбоксами (одиночный режим — радио-выбор:
     * отметка одной снимает остальные) + панели «Добавить свою строку»/
     * «Удалить…» и режима удаления (D-5/3fix1 — механика D-5/2fix1;
     * валидация добавления как в OwnList.add, дедуп по точному тексту).
     */
    private fun showSelectDialog() {
        selectItems = selectionItems()
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        selectRowsContainer = rows
        val scroll = ScrollView(this).apply { addView(rows) }

        val bars = LayoutInflater.from(this)
            .inflate(R.layout.view_exp_dialog_bars, null, false) as LinearLayout
        selectAddBar = bars.findViewById(R.id.expDialogAddBar)
        selectDeleteBar = bars.findViewById(R.id.expDialogDeleteBar)
        selectDeleteButton = bars.findViewById<MaterialButton>(R.id.expDialogDeleteButton)
            .apply { setOnClickListener { enterSelectDeleteMode() } }
        bars.findViewById<MaterialButton>(R.id.expDialogAddButton)
            .apply { setOnClickListener { showAddCustomDialog() } }
        selectAllMarksButton = bars.findViewById<MaterialButton>(R.id.expDialogSelectAllButton)
            .apply { setOnClickListener { toggleSelectAllMarks() } }
        bars.findViewById<MaterialButton>(R.id.expDialogCancelButton)
            .apply { setOnClickListener { exitSelectDeleteMode() } }
        applyDeleteMarksButton = bars.findViewById<MaterialButton>(R.id.expDialogApplyDeleteButton)
            .apply { setOnClickListener { confirmDeleteMarked() } }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(300)))
        container.addView(bars, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        renderSelectRows()

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.exp_select_title))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                selectRowsContainer = null
                refreshSelectionSummary()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                selectRowsContainer = null
            }
            .setOnDismissListener {
                selectRowsContainer = null
                // Любое закрытие диалога сбрасывает режим удаления
                // (открытие заново начинается с обычного вида).
                selectDeleteMode = false
                deleteMarks.clear()
                refreshSelectionSummary()
            }
            .show()
        // Back в режиме удаления — выход из режима, а не закрытие диалога
        // (механика D-5/2fix1, адаптированная для диалога: свой key-listener,
        // OnBackPressedCallback диалогу недоступен).
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP && selectDeleteMode
            ) {
                exitSelectDeleteMode()
                true
            } else false
        }
    }

    /**
     * Строки диалога: обычный режим — весь набор; режим удаления — ТОЛЬКО
     * свои строки экрана (записи Своего списка не удаляются здесь —
     * ими управляет экран «Свой список», D-5/3fix1).
     */
    private fun renderedItems(): List<RunItem> =
        if (selectDeleteMode) selectItems.filter { it.key.startsWith(CUSTOM_KEY_PREFIX) }
        else selectItems

    /** Пересборка строк диалога по текущим renderedItems/selectedKeys. */
    private fun renderSelectRows() {
        val container = selectRowsContainer ?: return
        container.removeAllViews()
        val items = renderedItems()
        if (selectDeleteMode && items.isNotEmpty()) {
            // Подсказка режима — тот же текст, что подзаголовок режима
            // удаления в «Своём списке» (own_delete_mode_hint).
            container.addView(MaterialTextView(this).apply {
                text = getString(R.string.own_delete_mode_hint)
                setTextSize(13f)
                setPadding(dp(12), dp(8), dp(12), dp(4))
            })
        }
        items.forEach { item -> container.addView(buildSelectRow(item)) }
        if (items.isEmpty()) {
            // Пустой набор — подсказка (D-5/3fix1: по умолчанию набор пуст).
            container.addView(MaterialTextView(this).apply {
                text = getString(R.string.exp_empty_hint)
                setTextSize(13f)
                setPadding(dp(12), dp(16), dp(12), dp(16))
            })
        }
        // Панели: обычная («Добавить» + «Удалить…») ⇄ режима удаления.
        selectAddBar?.isVisible = !selectDeleteMode
        selectDeleteButton?.isVisible = customItems.isNotEmpty()
        selectDeleteBar?.isVisible = selectDeleteMode
        if (selectDeleteMode) updateDeleteMarksBar()
    }

    private fun buildSelectRow(item: RunItem): View {
        val parent = selectRowsContainer ?: return View(this)
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_exp_select, parent, false)
        val check = view.findViewById<MaterialCheckBox>(R.id.expCheck)
        val label = view.findViewById<MaterialTextView>(R.id.expLabel)
        val detail = view.findViewById<MaterialTextView>(R.id.expText)

        label.text = item.label
        detail.text = item.detail

        if (selectDeleteMode) {
            // Режим удаления: чекбокс-отметка, текст развёрнут ПОЛНОСТЬЮ —
            // пользователь видит, ЧТО удаляет (механика D-5/2fix1).
            detail.maxLines = Int.MAX_VALUE
            detail.ellipsize = null
            check.isChecked = item.key in deleteMarks
            val toggleMark = {
                if (item.key in deleteMarks) deleteMarks.remove(item.key)
                else deleteMarks.add(item.key)
                check.isChecked = item.key in deleteMarks
                updateDeleteMarksBar()
            }
            view.setOnClickListener { toggleMark() }
            check.setOnClickListener { toggleMark() }
            return view
        }

        check.isChecked = item.key in selectedKeys

        val toggle = {
            if (singleMode) {
                // Одиночная стратегия — радио-выбор: отметка одной снимает остальные.
                selectedKeys.clear()
                selectedKeys.add(item.key)
            } else if (item.key in selectedKeys) {
                selectedKeys.remove(item.key)
            } else {
                selectedKeys.add(item.key)
            }
            refreshSelectChecks()
        }
        view.setOnClickListener { toggle() }
        check.setOnClickListener { toggle() }
        return view
    }

    /** Синхронизация чекбоксов диалога с selectedKeys (радио-режим). */
    private fun refreshSelectChecks() {
        val container = selectRowsContainer ?: return
        renderedItems().forEachIndexed { index, item ->
            container.getChildAt(index)?.findViewById<MaterialCheckBox>(R.id.expCheck)
                ?.isChecked = item.key in selectedKeys
        }
    }

    /**
     * «Добавить свою строку» в набор: одна строка = одна стратегия
     * (валидация как в OwnList.add); дубликат по точному тексту — тихо
     * пропускается. Строка живёт только в наборе экрана (в OwnList
     * попадает отдельно — через «Добавить отмеченные» по результатам);
     * удаление — явным режимом «Удалить…» (D-5/3fix1).
     */
    private fun showAddCustomDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = getString(R.string.own_add_hint)
            isSingleLine = true
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 20, 50, 20)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.exp_add_hint))
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString().trim()
                when {
                    !OwnList.isValidArgs(text) ->
                        Toast.makeText(this, R.string.own_invalid, Toast.LENGTH_LONG).show()
                    customItems.any { it == text } -> { /* дедуп — тихо */ }
                    else -> {
                        customItems.add(text)
                        selectItems = selectionItems()
                        renderSelectRows()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------- D-5/3fix1: режим удаления своих строк (механика D-5/2fix1) ----------

    /** Вход в режим удаления: пустые отметки, чекбоксы на строках. */
    private fun enterSelectDeleteMode() {
        selectDeleteMode = true
        deleteMarks.clear()
        renderSelectRows()
    }

    /** Выход из режима удаления (также после подтверждённого удаления). */
    private fun exitSelectDeleteMode() {
        selectDeleteMode = false
        deleteMarks.clear()
        renderSelectRows()
    }

    /** Панель режима: «Удалить (N)» и «Выбрать все»/«Снять выделение». */
    private fun updateDeleteMarksBar() {
        val total = customItems.size
        applyDeleteMarksButton?.text = getString(R.string.own_delete_apply, deleteMarks.size)
        applyDeleteMarksButton?.isEnabled = deleteMarks.isNotEmpty()
        selectAllMarksButton?.setText(
            if (total > 0 && deleteMarks.size == total) R.string.own_select_none
            else R.string.own_select_all,
        )
    }

    /** «Выбрать все» ⇄ «Снять выделение» (двойное назначение кнопки). */
    private fun toggleSelectAllMarks() {
        val wasAll = customItems.isNotEmpty() && deleteMarks.size == customItems.size
        deleteMarks.clear()
        if (!wasAll) customItems.forEach { deleteMarks.add(CUSTOM_KEY_PREFIX + it) }
        renderSelectRows()
    }

    /** Подтверждение: отмеченные свои строки удаляются из набора. */
    private fun confirmDeleteMarked() {
        val doomed = deleteMarks.toList()
        if (doomed.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage(R.string.own_delete_selected_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val texts = doomed.map { it.removePrefix(CUSTOM_KEY_PREFIX) }.toSet()
                customItems.removeAll { it in texts }
                // Строка исчезла из набора — её выбор прогона снимается.
                selectedKeys.removeAll(doomed.toSet())
                deleteMarks.clear()
                // Свои строки опустели — тихий выход из режима (как в D-5/2fix1).
                if (customItems.isEmpty()) selectDeleteMode = false
                renderSelectRows()
                refreshSelectionSummary()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------- опции (TestOptionsRegistry) ----------

    /** Тумблеры опций строятся из реестра (новая опция — одна запись). */
    private fun buildOptionsControls() {
        TestOptionsRegistry.ALL.forEach { option ->
            val switch = SwitchMaterial(this).apply {
                text = getString(option.titleRes)
                setPadding(0, dp(8), 0, dp(8))
                setTextSize(14f)
            }
            switch.setOnCheckedChangeListener { _, checked ->
                if (syncingOptions) return@setOnCheckedChangeListener
                TestOptionsRegistry.setEnabled(prefs, option, checked)
                refreshOptionsControls()
                refreshOptionsIndicator()
            }
            optionsContainer.addView(switch)
            optionSwitches[option.id] = switch
        }
        refreshOptionsControls()
    }

    /**
     * Синхронизация тумблеров с pref-ключами (в т.ч. программных
     * «отщёлкиваний» прогона) + зависимость: джиттер недоступен без
     * рандомизации; во время прогона тумблеры заблокированы (значения
     * меняет контур отщёлкивания, экран их отражает).
     */
    private fun refreshOptionsControls() {
        syncingOptions = true
        TestOptionsRegistry.ALL.forEach { option ->
            val switch = optionSwitches[option.id] ?: return@forEach
            val dependencyOk = option.dependsOn == null ||
                TestOptionsRegistry.isEnabled(prefs, TestOptionsRegistry.find(option.dependsOn) ?: return@forEach)
            switch.isEnabled = !isTesting && dependencyOk
            switch.isChecked = TestOptionsRegistry.isEnabled(prefs, option)
            switch.alpha = if (dependencyOk) 1f else 0.5f
        }
        syncingOptions = false
    }

    private fun refreshOptionsIndicator() {
        optionsIndicatorTextView.text = getString(
            R.string.exp_options_state,
            TestOptionsRegistry.activeSummary(this, prefs),
        )
    }

    private fun toggleOptionsExpanded() {
        optionsExpanded = !optionsExpanded
        optionsContainer.isVisible = optionsExpanded
        // D-5/3fix3: подсказка раскрывается вместе с тумблерами — объясняет,
        // ПОЧЕМУ баллы с генерирующими опциями отличаются от эталонного скана.
        optionsHintTextView.isVisible = optionsExpanded
        optionsExpandIcon.rotation = if (optionsExpanded) 180f else 0f
    }

    // ---------- результаты → Свой список ----------

    private fun updateAddSelectedState() {
        addSelectedButton.isEnabled = !isTesting && strategyAdapter.hasOwnChecks()
    }

    /**
     * «Добавить отмеченные в Свой список» (план §5 п.7): OwnList.add для
     * каждой отмеченной команды (дедуп по точному тексту); toast
     * «Добавлено в Свой список: N», где N — число РЕАЛЬНО новых записей
     * (дубликаты не создаются и не считаются — приёмка п.6).
     */
    private fun addSelectedToOwn() {
        val commands = strategyAdapter.getOwnCheckedCommands()
        if (commands.isEmpty() || isTesting) return
        val before = OwnList.entries(prefs).size
        commands.forEach { OwnList.add(prefs, it) }
        val added = OwnList.entries(prefs).size - before
        Toast.makeText(this, getString(R.string.own_added, added), Toast.LENGTH_SHORT).show()
        strategyAdapter.clearOwnChecks()
        refreshSelectionSummary()
    }

    /** «Параметры» — существующий экран настроек теста (Q2). */
    private fun openParams() {
        if (isTesting) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(Intent(this, TestSettingsActivity::class.java))
    }

    // ---------- рендер состояния прогона ----------

    private fun renderState(state: TestState) {
        startStopButton.text = getString(if (state.isRunning) R.string.test_stop else R.string.test_start)
        startStopButton.isEnabled = !state.isStopping
        if (state.isRunning) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // D-5/3: во время прогона набор/режим/опции/параметры заблокированы
        // (менять источник идущего прогона нельзя; значения опций контур
        // может менять сам — отщёлкивание — и экран их отражает).
        selectButton.isEnabled = !state.isRunning && !state.isStopping
        paramsButton.isEnabled = !state.isRunning && !state.isStopping
        modeToggle.isEnabled = !state.isRunning && !state.isStopping
        refreshOptionsControls()
        refreshOptionsIndicator()

        progressTextView.text = when {
            state.isRunning && state.currentStrategy > 0 -> getString(R.string.test_process, state.currentStrategy, state.strategies.size)
            state.isRunning -> ""
            state.failed || state.wasInterrupted -> getString(R.string.test_proxy_error)
            state.strategies.isNotEmpty() -> getString(R.string.test_complete)
            else -> ""
        }
        disclaimerTextView.visibility = if (state.wasInterrupted || (!state.isRunning && state.strategies.isEmpty())) View.VISIBLE else View.GONE
        disclaimerTextView.text = getString(if (state.wasInterrupted) R.string.test_crash else R.string.test_disclaimer)

        strategyAdapter.setTestingState(state.isRunning)
        val replace = renderedRunId != state.runId || strategies.map { it.command } != state.strategies.map { it.command }
        val reorder = replace || strategies.indices.any { strategies[it].isCompleted != state.strategies[it].isCompleted }
        if (replace) {
            strategies.clear()
            strategies.addAll(state.strategies.map { it.copy(siteResults = it.siteResults.toMutableList()) })
            renderedRunId = state.runId
            // Новый прогон — старые отметки «в Свой список» сбрасываются.
            strategyAdapter.clearOwnChecks()
        } else {
            strategies.forEachIndexed { index, strategy ->
                val value = state.strategies[index]
                if (strategy.copy(isExpanded = value.isExpanded) != value) {
                    strategy.successCount = value.successCount
                    strategy.totalRequests = value.totalRequests
                    strategy.currentProgress = value.currentProgress
                    strategy.isCompleted = value.isCompleted
                    strategy.siteResults.clear()
                    strategy.siteResults.addAll(value.siteResults)
                    if (!reorder) strategyAdapter.updateStrategy(strategy)
                }
            }
        }
        if (reorder) strategyAdapter.updateStrategies(strategies)

        // Кнопка «Добавить отмеченные» — есть завершённые строки.
        addSelectedButton.isVisible = !state.isRunning && state.strategies.any { it.isCompleted }
        updateAddSelectedState()
        refreshSelectionSummary()
    }

    // ---------- применение строки из результатов (как в W5) ----------

    private fun addToHistory(command: String) {
        if (isTesting) return

        // D4fix/1: строка принадлежит сети, в которой применена
        // (см. NetworkProfiles.KEY_ARGS_OWNER_NET)
        prefs.edit(commit = true) {
            putString("byedpi_cmd_args", command)
            putString(NetworkProfiles.KEY_ARGS_OWNER_NET, NetworkProfiles.currentNetworkKey(this@TestActivity))
        }
        lifecycleScope.launch(Dispatchers.IO) {
            cmdHistoryUtils.addCommand(command)

            val mode = prefs.mode()
            if (mode == Mode.VPN && VpnService.prepare(this@TestActivity) != null) return@launch

            val toastText = withContext(Dispatchers.Main) {
                if (!isTesting && appStatus.first == AppStatus.Running) {
                    ServiceManager.restart(this@TestActivity, mode)
                    R.string.service_restart
                } else {
                    R.string.cmd_history_applied
                }
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(this@TestActivity, toastText, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun copyLog() {
        val completeStrategies = strategies.filter { it.isCompleted }

        if (completeStrategies.isEmpty()) {
            Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            return
        }

        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val sb = StringBuilder()

        completeStrategies.forEach { strategy ->
            // U2/U5: стратегии пака копируются кодами A1..C10, не сырой строкой
            sb.appendLine((strategy.code ?: StrategyCodes.displayFor(strategy.command, sni)) + "\n")

            strategy.siteResults.forEach { site ->
                sb.appendLine("${site.site} - ${site.successCount}/${site.totalCount}")
            }

            sb.appendLine("\n${strategy.successCount}/${strategy.totalRequests}")
            sb.appendLine("-------------")
        }

        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("proxy_test_log", sb.toString())
        clipboard.setPrimaryClip(clip)

        Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
