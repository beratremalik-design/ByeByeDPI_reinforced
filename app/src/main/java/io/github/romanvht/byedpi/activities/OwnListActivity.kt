package io.github.romanvht.byedpi.activities

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.OwnList
import io.github.romanvht.byedpi.utility.getPreferences

/**
 * D-5/2 (план v7.3 §4): «Свой список» — хранилище собственных стратегий
 * пользователя (закрывает P17/U-редактор). Порядок записей — добавления
 * (стабильный); у каждой — текст (моноширинный, перенос по тапу), тумблер
 * вкл/выкл и удаление (долгий тап → меню «Удалить», с подтверждением).
 * Кнопка «Добавить стратегию» — диалог с полем ввода: одна строка — одна
 * стратегия (полный синтаксис ciadpi, {sni} сохраняется как есть).
 *
 * Список пуст при первом запуске (или содержит мигрированные строки со
 * старого ключа byedpi_proxytest_commands — миграция OwnList).
 * Пополняется вручную и (с D-5/3) выборочно из результатов
 * «Экспериментальных тестов».
 *
 * Тематика — панк-оверлей BaseActivity (W11).
 */
class OwnListActivity : BaseActivity() {

    private lateinit var container: LinearLayout
    private lateinit var emptyView: MaterialTextView
    private lateinit var subtitleView: MaterialTextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_own_list)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.modes_own_title)

        subtitleView = findViewById(R.id.ownSubtitle)
        emptyView = findViewById(R.id.ownEmpty)
        container = findViewById(R.id.ownContainer)
        findViewById<MaterialButton>(R.id.ownAddButton).setOnClickListener { showAddDialog() }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /** Пересборка списка + подзаголовок «N стратегий, M включено». */
    private fun render() {
        val entries = OwnList.entries(getPreferences())
        val enabledCount = entries.count { it.enabled }
        subtitleView.text = getString(R.string.own_subtitle, entries.size, enabledCount)

        container.removeAllViews()
        emptyView.isVisible = entries.isEmpty()
        entries.forEachIndexed { index, entry -> container.addView(buildRow(index, entry)) }
    }

    private fun buildRow(index: Int, entry: OwnList.Entry): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_own_strategy, container, false)
        val text = view.findViewById<MaterialTextView>(R.id.ownText)
        val switch = view.findViewById<SwitchMaterial>(R.id.ownSwitch)

        // Моноширинный текст; длинные строки сворачиваются, перенос — по тапу.
        text.text = entry.text
        text.isSingleLine = false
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

        view.setOnLongClickListener {
            showDeleteMenu(index)
            true
        }
        return view
    }

    private fun collapseText(text: MaterialTextView) {
        text.maxLines = 1
        text.ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun expandText(text: MaterialTextView) {
        text.maxLines = Int.MAX_VALUE
        text.ellipsize = null
    }

    /** Долгий тап → меню «Удалить» → подтверждение. */
    private fun showDeleteMenu(index: Int) {
        AlertDialog.Builder(this)
            .setItems(arrayOf(getString(R.string.cmd_history_delete))) { _, which ->
                if (which == 0) confirmDelete(index)
            }
            .show()
    }

    private fun confirmDelete(index: Int) {
        AlertDialog.Builder(this)
            .setMessage(R.string.own_delete_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                OwnList.remove(getPreferences(), index)
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
