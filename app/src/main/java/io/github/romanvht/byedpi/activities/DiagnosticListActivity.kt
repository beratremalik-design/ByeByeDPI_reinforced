package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.LegacyStrategyPack
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.utility.DiagnosticStorage

/**
 * D-5/1 (план v7.3 §3): «Диагностический список» — оценки 30 стратегий
 * пака 30 (коды A1..C10) из последнего ПОЛНОГО прогона X2
 * (DiagnosticStorage.LastFullPackRun — ОВ-4: компактный снимок баллов
 * пишется при нормальном завершении полного пака). Формат строки
 * «A1_ X/27»; лучший из двух прогонов X2; сортировка как в Стандартном
 * списке — лучшая сверху.
 *
 * Выбрать/применить НЕЛЬЗЯ (только диагностика, решение Q11) — строки
 * без клика; кнопка «Открыть диагностику» ведёт в DiagnosticsActivity;
 * отчёты сохраняются как прежде. Пустое состояние: «Полная диагностика
 * ещё не выполнялась».
 *
 * Тематика — панк-оверлей BaseActivity (W11).
 */
class DiagnosticListActivity : BaseActivity() {

    private data class Row(
        val index: Int,
        val code: String,
        val score: Int,
    )

    private lateinit var container: LinearLayout
    private lateinit var packMeta: MaterialTextView
    private lateinit var emptyView: MaterialTextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostic_list)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.modes_diag_title)

        packMeta = findViewById(R.id.diagPackMeta)
        packMeta.text = getString(
            R.string.modes_pack_meta,
            LegacyStrategyPack.VERSION, LegacyStrategyPack.PACK.size,
        )
        emptyView = findViewById(R.id.diagEmpty)
        container = findViewById(R.id.diagContainer)
        findViewById<MaterialButton>(R.id.diagOpen).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /** Пересборка списка по снимку последнего полного прогона X2. */
    private fun render() {
        container.removeAllViews()

        val run = DiagnosticStorage.lastFullPackRun(this)
        if (run == null) {
            emptyView.isVisible = true
            return
        }
        emptyView.isVisible = false

        // Тестированные — по убыванию балла (при равных — порядок пака);
        // стратегии с ошибкой в обоих прогонах — серые в конце.
        val rows = (0 until LegacyStrategyPack.PACK.size).map { index ->
            val code = StrategyCodes.legacyCodeFor(index)
            Row(index, code, run.scores[code] ?: -1)
        }.sortedWith(
            compareBy<Row> { it.score < 0 }.thenByDescending { it.score }.thenBy { it.index }
        )

        rows.forEach { row -> container.addView(buildRow(row, run.total)) }
    }

    private fun buildRow(row: Row, total: Int): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_strategy_score, container, false)
        val scoreText = view.findViewById<MaterialTextView>(R.id.scoreText)
        scoreText.text = if (row.score >= 0) {
            getString(R.string.modes_score_diag, row.code, row.score, total)
        } else {
            getString(R.string.modes_score_diag_untested, row.code)
        }
        // Q11: применить нельзя — строка без клика; «текущая» не помечается.
        view.findViewById<MaterialTextView>(R.id.currentMark).isVisible = false
        view.isClickable = false
        view.isFocusable = false
        if (row.score < 0) view.alpha = 0.45f
        return view
    }
}
