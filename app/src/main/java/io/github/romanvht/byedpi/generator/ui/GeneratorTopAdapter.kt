package io.github.romanvht.byedpi.generator.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import java.util.Locale

/**
 * RecyclerView-адаптер таблицы «Топ-5» генератора (Шаг 7, §8): позиция,
 * fitness, CLI моноширинно, кнопки «Закрепить» (→ ViewModel.pin →
 * OwnList.add, дедуп готов — грилинг A5) и «Отбросить» (локальное
 * удаление); этап 14 (P5) — «Копировать CLI» (буфер обмена) и
 * «Проверить в X2» ([DiagnosticsActivity] с предзаполнением своей
 * стратегии). Паттерн — StrategyResultAdapter (mutableList +
 * notifyDataSetChanged), без DiffUtil — таблица короткая (≤ 5 строк).
 *
 * Кнопки активны только у завершённой сессии ([actionsEnabled] —
 * GeneratorUiState.canPinTop; во время сессии таблица пересобирается);
 * копирование/проверка доступны ВСЕГДА (безопасные операции без
 * записи в OwnList — CLI виден и во время сессии).
 */
class GeneratorTopAdapter(
    private val onPin: (cli: String) -> Unit,
    private val onDiscard: (cli: String) -> Unit,
    private val onCopy: (cli: String) -> Unit,
    private val onCheckX2: (cli: String) -> Unit,
) : RecyclerView.Adapter<GeneratorTopAdapter.TopViewHolder>() {

    private val rows = mutableListOf<UiStrategyRow>()
    private var actionsEnabled: Boolean = false

    class TopViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val positionText: TextView = view.findViewById(R.id.topPosition)
        val fitnessText: TextView = view.findViewById(R.id.topFitness)
        val pinnedMark: TextView = view.findViewById(R.id.topPinnedMark)
        val commandText: TextView = view.findViewById(R.id.topCommand)
        val pinButton: MaterialButton = view.findViewById(R.id.topPin)
        val discardButton: MaterialButton = view.findViewById(R.id.topDiscard)
        val copyButton: MaterialButton = view.findViewById(R.id.topCopy)
        val checkX2Button: MaterialButton = view.findViewById(R.id.topCheckX2)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TopViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_generator_top, parent, false)
        return TopViewHolder(view)
    }

    override fun onBindViewHolder(holder: TopViewHolder, position: Int) {
        val row = rows[position]
        holder.positionText.text =
            holder.itemView.context.getString(R.string.gen_top_position_fmt, row.position)
        holder.fitnessText.text =
            holder.itemView.context.getString(R.string.gen_fitness_fmt, formatFitness(row.fitness))
        holder.commandText.text = row.cli
        holder.pinnedMark.isVisible = row.pinned
        holder.pinButton.isEnabled = actionsEnabled && !row.pinned
        holder.discardButton.isEnabled = actionsEnabled
        holder.pinButton.setOnClickListener { onPin(row.cli) }
        holder.discardButton.setOnClickListener { onDiscard(row.cli) }
        holder.copyButton.setOnClickListener { onCopy(row.cli) }
        holder.checkX2Button.setOnClickListener { onCheckX2(row.cli) }
    }

    override fun getItemCount(): Int = rows.size

    /** Обновление таблицы целиком (UiState.topStrategies; ≤ 5 строк). */
    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun submit(rows: List<UiStrategyRow>, actionsEnabled: Boolean) {
        this.rows.clear()
        this.rows.addAll(rows)
        this.actionsEnabled = actionsEnabled
        notifyDataSetChanged()
    }

    /** fitness — две значащие цифры (0.42); отрицательный — прочерк. */
    private fun formatFitness(fitness: Float): String =
        if (fitness < 0f) "—" else String.format(Locale.US, "%.2f", fitness)
}
