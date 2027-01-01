package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.DiagnosticsService
import io.github.romanvht.byedpi.services.GeneratorService
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.NetworkProfiles
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.OwnListActions
import io.github.romanvht.byedpi.utility.OwnListTransfer
import io.github.romanvht.byedpi.utility.SettingsUtils
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import java.io.File

/**
 * D-5/2 (план v7.3 §4): «Свой список» — хранилище собственных стратегий
 * пользователя (закрывает P17/U-редактор). Порядок записей — добавления
 * (стабильный); у каждой — текст (моноширинный) и тумблер вкл/выкл.
 * Кнопка «Добавить стратегию» — диалог с полем ввода: одна строка — одна
 * стратегия (полный синтаксис ciadpi, {sni} сохраняется как есть).
 *
 * D-5/2fix1 — удаление переведено на ЯВНЫЙ режим с чекбоксами
 * (выборочно или «выбрать все» = полностью, с подтверждением).
 * Прежний долгий тап был практически нерабочим: поверхность карточки
 * целиком закрыта кликабельными детьми — текст (weight=1, перехватывает
 * касание ради сворачивания/разворачивания) и тумблер — и долгий тап
 * срабатывал только на полосах отступов карточки ~12 dp на краю строки
 * (подтверждено пользователем: «меню появляется лишь на самом верхнем
 * краю строки, в центре строки ничего не появляется»). Новый контур:
 *  - кнопка «Удалить…» рядом с «Добавить стратегию» — вход в режим;
 *  - в режиме: на каждой строке чекбокс (тумблер скрыт), текст развёрнут
 *    полностью, тап по строке или чекбоксу переключает выбор;
 *  - «Выбрать все»/«Снять выделение», «Удалить (N)» (неактивна при N=0)
 *    и «Отмена»; удаление — после подтверждения, безвозвратно;
 *  - Back/Up в режиме — выход из режима, а не уход с экрана;
 *  - долгий тап убран полностью (сломанный механизм, D-5/2fix1).
 *
 * Список пуст при первом запуске (или содержит мигрированные строки со
 * старого ключа byedpi_proxytest_commands — миграция OwnList).
 * Пополняется вручную и (с D-5/3) выборочно из результатов
 * «Экспериментальных тестов». Полная очистка списка → источник пуст →
 * автоподбор идёт по Стандартным (как при полном выключении, приёмка
 * D-5/2 п.4).
 *
 * Тематика — панк-оверлей BaseActivity (W11).
 */
class OwnListActivity : BaseActivity() {

    private companion object {
        private const val TAG = "OwnListActivity"
    }

    private lateinit var container: LinearLayout
    private lateinit var emptyView: MaterialTextView
    private lateinit var subtitleView: MaterialTextView
    private lateinit var addBar: View
    private lateinit var deleteBar: View
    private lateinit var selectAllButton: MaterialButton
    private lateinit var applyDeleteButton: MaterialButton

    /** Режим удаления: строки показывают чекбоксы, тумблеры скрыты. */
    private var deleteMode = false

    /** Отмеченные к удалению индексы (валидны только внутри режима). */
    private val selected = mutableSetOf<Int>()

    /** Back в режиме удаления — выход из режима, а не уход с экрана. */
    private lateinit var backCallback: OnBackPressedCallback

    /**
     * C (план 2027-01-01 §3.4): SAF-выбор .json для импорта «Своего
     * списка» — слияние ([OwnList.merge]) добавляет только отсутствующие
     * строки с их enabled (пропуск enabled в файле → true).
     */
    private val ownImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importOwnList(uri)
        }

    /**
     * C: результат FileActivity (MODE_CREATE, TYPE_OWN_LIST) — uri
     * системного SAF-пикера или путь внутреннего браузера; сюда пишется
     * готовый json ([OwnListTransfer.exportJson]).
     */
    private val ownExportLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            if (data.getStringExtra(FileActivity.EXTRA_MODE) != FileActivity.MODE_CREATE) {
                return@registerForActivityResult
            }
            // Список мог опустеть между меню и выбором файла
            val json = OwnListTransfer.exportJson(this)
            if (json == null) {
                Toast.makeText(this, R.string.own_export_none, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val uri = data.data
            val path = data.getStringExtra(FileActivity.EXTRA_PATH)
            val written = when {
                uri != null -> writeJson(uri, json)
                path != null -> writeJson(File(path), json)
                else -> false
            }
            if (written) {
                Log.i(TAG, "Own list export saved: ${OwnList.entries(getPreferences()).size} entries")
                Toast.makeText(
                    this,
                    getString(R.string.own_export_done, OwnList.entries(getPreferences()).size),
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                Toast.makeText(this, R.string.own_export_failed, Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_own_list)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.modes_own_title)

        subtitleView = findViewById(R.id.ownSubtitle)
        emptyView = findViewById(R.id.ownEmpty)
        container = findViewById(R.id.ownContainer)
        addBar = findViewById(R.id.ownAddBar)
        deleteBar = findViewById(R.id.ownDeleteBar)

        findViewById<MaterialButton>(R.id.ownAddButton).setOnClickListener { showAddDialog() }
        findViewById<MaterialButton>(R.id.ownDeleteButton).setOnClickListener { enterDeleteMode() }

        selectAllButton = findViewById(R.id.ownSelectAllButton)
        applyDeleteButton = findViewById(R.id.ownApplyDeleteButton)
        findViewById<MaterialButton>(R.id.ownCancelDeleteButton)
            .setOnClickListener { exitDeleteMode() }
        selectAllButton.setOnClickListener { toggleSelectAll() }
        applyDeleteButton.setOnClickListener { confirmDeleteSelected() }

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                exitDeleteMode()
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    // ---------------- C: экспорт / шеринг / импорт (меню) ----------------

    /**
     * C (план 2027-01-01 §3.4): меню переноса «Своего списка». Действия
     * не зависят от выделения — доступны и в режиме удаления (меню
     * остаётся, выделение не используется).
     */
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_own_list, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_own_export -> {
            launchOwnExport()
            true
        }
        R.id.action_own_share -> {
            shareOwnList()
            true
        }
        R.id.action_own_import -> {
            launchOwnImport()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    /** «Экспортировать»: пустой список — own_export_none без пикера. */
    private fun launchOwnExport() {
        if (OwnList.entries(getPreferences()).isEmpty()) {
            Toast.makeText(this, R.string.own_export_none, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(this, FileActivity::class.java)
            intent.putExtra(FileActivity.EXTRA_MODE, FileActivity.MODE_CREATE)
            intent.putExtra(FileActivity.EXTRA_TYPE, FileActivity.TYPE_OWN_LIST)
            ownExportLauncher.launch(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open own list export picker", e)
            Toast.makeText(this, R.string.own_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * «Поделиться…»: json в кеш (cache/export/, папка объявлена в
     * file_paths.xml), uri через FileProvider → системный шеринг.
     * Предыдущие файлы кеша стираются — они уже доставлены или брошены.
     */
    private fun shareOwnList() {
        try {
            val json = OwnListTransfer.exportJson(this)
            if (json == null) {
                Toast.makeText(this, R.string.own_export_none, Toast.LENGTH_SHORT).show()
                return
            }
            val dir = OwnListTransfer.exportCacheDir(this)
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, OwnListTransfer.exportFileName(this))
            file.writeText(json)
            val uri = FileProvider.getUriForFile(
                this, "${packageName}.fileprovider", file,
            )
            // v1 (как у профилей): системный шеринг — приложение само
            // ничего не отправляет и никуда не ходит.
            val send = Intent(Intent.ACTION_SEND)
                .setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.own_menu_share)))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to share own list export", e)
            Toast.makeText(this, R.string.own_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** «Импортировать»: SAF-выбор .json (контейнер с маркером). */
    private fun launchOwnImport() {
        try {
            ownImportLauncher.launch(arrayOf("application/json"))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open own list import picker", e)
            Toast.makeText(this, R.string.import_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Импорт файла: чужой маркер/битый файл — import_failed уже показан
     * [SettingsUtils.readSettings]; файла без секции own_list/пустой —
     * own_import_empty; иначе слияние и сводный тост.
     */
    private fun importOwnList(uri: Uri) {
        // readSettings проверяет маркер; при чужом файле показывает
        // import_failed и возвращает null — выходим без второго тоста.
        val payload = SettingsUtils.readSettings(this, uri) ?: return
        val incoming = OwnListTransfer.toEntries(payload.own_list)
        if (incoming.isEmpty()) {
            Toast.makeText(this, R.string.own_import_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val result = OwnList.merge(getPreferences(), incoming)
        Toast.makeText(
            this,
            getString(R.string.own_import_summary, result.added, result.skipped),
            Toast.LENGTH_SHORT,
        ).show()
        render()
    }

    private fun writeJson(uri: Uri, json: String): Boolean = try {
        contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) } != null
    } catch (e: Exception) {
        Log.w(TAG, "Failed to write own list export to uri", e)
        false
    }

    private fun writeJson(file: File, json: String): Boolean = try {
        file.writeText(json)
        true
    } catch (e: Exception) {
        Log.w(TAG, "Failed to write own list export to file", e)
        false
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /** Вход в режим удаления: список пустых отметок, чекбоксы, подсказка. */
    private fun enterDeleteMode() {
        deleteMode = true
        selected.clear()
        backCallback.isEnabled = true
        render()
    }

    /** Выход из режима удаления (также после подтверждённого удаления). */
    private fun exitDeleteMode() {
        deleteMode = false
        selected.clear()
        backCallback.isEnabled = false
        render()
    }

    /** Пересборка списка + подзаголовок (обычный или режим удаления). */
    private fun render() {
        val entries = OwnList.entries(getPreferences())
        // Список опустел в режиме удаления — тихий выход из режима
        if (deleteMode && entries.isEmpty()) {
            exitDeleteMode()
            return
        }

        if (deleteMode) {
            selected.removeAll { it !in entries.indices }
            subtitleView.text = getString(R.string.own_delete_mode_hint)
        } else {
            subtitleView.text = getString(
                R.string.own_subtitle, entries.size, entries.count { it.enabled },
            )
        }

        // D1 (план 2027-01-01 §4.1): баллы записей по профилям сетей —
        // один расчёт на всю отрисовку; ключ — точный текст записи
        val scoresByText = NetworkProfiles.ownListScores(this)

        container.removeAllViews()
        emptyView.isVisible = entries.isEmpty()
        entries.forEachIndexed { index, entry ->
            container.addView(buildRow(index, entry, scoresByText[entry.text].orEmpty()))
        }

        addBar.isVisible = !deleteMode
        findViewById<MaterialButton>(R.id.ownDeleteButton).isVisible = entries.isNotEmpty()
        deleteBar.isVisible = deleteMode
        if (deleteMode) updateDeleteBar()
    }

    private fun buildRow(
        index: Int,
        entry: OwnList.Entry,
        scores: List<NetworkProfiles.StrategyNetworkScore>,
    ): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_own_strategy, container, false)
        val text = view.findViewById<MaterialTextView>(R.id.ownText)
        val switch = view.findViewById<SwitchMaterial>(R.id.ownSwitch)
        val check = view.findViewById<MaterialCheckBox>(R.id.ownCheck)
        val scoresView = view.findViewById<MaterialTextView>(R.id.ownScores)
        val applyButton = view.findViewById<MaterialButton>(R.id.ownApplyButton)

        // D1: баллы по профилям сетей («Сеть: X/Y», построчно, в порядке
        // профилей ownListScores). Не зависят от enabled записи.
        if (scores.isEmpty()) {
            scoresView.isVisible = false
        } else {
            scoresView.text = scores.joinToString("\n") {
                getString(R.string.own_score_line, it.netName, it.score, it.total)
            }
            scoresView.isVisible = true
        }

        text.text = entry.text
        text.isSingleLine = false

        if (deleteMode) {
            // Выбор к удалению: чекбокс вместо тумблера, текст развёрнут
            // полностью (пользователь видит, ЧТО удаляет), тап по строке
            // или чекбоксу переключает отметку.
            check.isVisible = true
            switch.isVisible = false
            applyButton.isVisible = false
            check.isChecked = index in selected
            view.setOnClickListener { toggleRowSelection(index) }
            check.setOnClickListener { toggleRowSelection(index) }
        } else {
            check.isVisible = false
            switch.isVisible = true

            // Моноширинный текст; длинные строки сворачиваются, перенос — по тапу.
            text.tag = false // развёрнут ли текст
            collapseText(text)
            text.setOnClickListener {
                val expanded = text.tag as? Boolean ?: false
                text.tag = !expanded
                if (expanded) collapseText(text) else expandText(text)
            }

            switch.isChecked = entry.enabled
            switch.setOnCheckedChangeListener { _, checked ->
                OwnList.setEnabled(getPreferences(), index, checked)
                updateSubtitle()
            }

            // D2 (план 2027-01-01 §4.2): «Применить» доступен любой записи,
            // включая выключенную (тумблер управляет только прогонами).
            applyButton.isVisible = true
            applyButton.setOnClickListener { confirmApply(entry) }
        }
        return view
    }

    // ---------------- D2: применение записи ----------------

    /**
     * D2 (план 2027-01-01 §4.2): подтверждение применения записи
     * «Своего списка» (любой, включая выключенную).
     */
    private fun confirmApply(entry: OwnList.Entry) {
        AlertDialog.Builder(this)
            .setMessage(R.string.own_apply_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ -> applyEntry(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * D2: применение — настройки (byedpi_cmd_args + владелец сети,
     * карточка «обновить профиль?» — [OwnListActions.applyToSettings],
     * тот же контур, что у пикера главного окна), затем перезапуск
     * работающего движка. Активная фоновая задача (тест/диагностика/
     * генерация) перезапуск блокирует — prefs и карточка уже сделаны,
     * стратегия вступит в силу при следующем запуске (тост
     * main_launcher_task_running). Движок не работал — own_applied
     * (сохранена, применится при следующем запуске).
     */
    private fun applyEntry(entry: OwnList.Entry) {
        OwnListActions.applyToSettings(this, entry)

        if (appStatus.first == AppStatus.Running) {
            if (TestService.isRunning || DiagnosticsService.isRunning ||
                GeneratorService.isSessionActive
            ) {
                Toast.makeText(
                    this, R.string.main_launcher_task_running, Toast.LENGTH_SHORT,
                ).show()
            } else {
                val mode = getPreferences().mode()
                if (!(mode == Mode.VPN && VpnService.prepare(this) != null)) {
                    ServiceManager.restart(this, mode)
                    Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            Toast.makeText(this, R.string.own_applied, Toast.LENGTH_SHORT).show()
        }
        render()
    }

    /** Отметка/снятие строки в режиме удаления + пересчёт панели. */
    private fun toggleRowSelection(index: Int) {
        if (index in selected) selected.remove(index) else selected.add(index)
        container.getChildAt(index)?.findViewById<MaterialCheckBox>(R.id.ownCheck)
            ?.isChecked = index in selected
        updateDeleteBar()
    }

    /** Панель режима: «Удалить (N)» и «Выбрать все»/«Снять выделение». */
    private fun updateDeleteBar() {
        val total = container.childCount
        applyDeleteButton.text = getString(R.string.own_delete_apply, selected.size)
        applyDeleteButton.isEnabled = selected.isNotEmpty()
        selectAllButton.setText(
            if (total > 0 && selected.size == total) R.string.own_select_none
            else R.string.own_select_all,
        )
    }

    /** «Выбрать все» ⇄ «Снять выделение» (двойное назначение кнопки). */
    private fun toggleSelectAll() {
        val total = container.childCount
        val wasAll = total > 0 && selected.size == total
        selected.clear()
        if (!wasAll) for (i in 0 until total) selected.add(i)
        for (i in 0 until total) {
            container.getChildAt(i)?.findViewById<MaterialCheckBox>(R.id.ownCheck)
                ?.isChecked = i in selected
        }
        updateDeleteBar()
    }

    /** Подтверждение: выбранные записи удаляются безвозвратно. */
    private fun confirmDeleteSelected() {
        val doomed = selected.toList()
        if (doomed.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage(R.string.own_delete_selected_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                OwnList.removeAll(getPreferences(), doomed)
                exitDeleteMode() // выход из режима + пересборка списка
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun collapseText(text: MaterialTextView) {
        text.maxLines = 1
        text.ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun expandText(text: MaterialTextView) {
        text.maxLines = Int.MAX_VALUE
        text.ellipsize = null
    }

    /** Диалог добавления: одна строка = одна стратегия (синтаксис ciadpi). */
    private fun showAddDialog() {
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
            .setTitle(getString(R.string.own_add))
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val added = OwnList.add(getPreferences(), input.text.toString())
                if (!added) {
                    Toast.makeText(this, R.string.own_invalid, Toast.LENGTH_LONG).show()
                }
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateSubtitle() {
        val entries = OwnList.entries(getPreferences())
        subtitleView.text = getString(
            R.string.own_subtitle, entries.size, entries.count { it.enabled },
        )
    }
}
