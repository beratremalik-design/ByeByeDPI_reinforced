package io.github.romanvht.byedpi.activities

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.getPreferences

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

        container.removeAllViews()
        emptyView.isVisible = entries.isEmpty()
        entries.forEachIndexed { index, entry -> container.addView(buildRow(index, entry)) }

        addBar.isVisible = !deleteMode
        findViewById<MaterialButton>(R.id.ownDeleteButton).isVisible = entries.isNotEmpty()
        deleteBar.isVisible = deleteMode
        if (deleteMode) updateDeleteBar()
    }

    private fun buildRow(index: Int, entry: OwnList.Entry): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_own_strategy, container, false)
        val text = view.findViewById<MaterialTextView>(R.id.ownText)
        val switch = view.findViewById<SwitchMaterial>(R.id.ownSwitch)
        val check = view.findViewById<MaterialCheckBox>(R.id.ownCheck)

        text.text = entry.text
        text.isSingleLine = false

        if (deleteMode) {
            // Выбор к удалению: чекбокс вместо тумблера, текст развёрнут
            // полностью (пользователь видит, ЧТО удаляет), тап по строке
            // или чекбоксу переключает отметку.
            check.isVisible = true
            switch.isVisible = false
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
        }
        return view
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
