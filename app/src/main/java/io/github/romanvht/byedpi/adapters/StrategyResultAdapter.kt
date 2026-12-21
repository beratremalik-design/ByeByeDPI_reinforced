package io.github.romanvht.byedpi.adapters

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.data.StrategyResult
import androidx.core.view.isGone
import androidx.core.view.isVisible
import io.github.romanvht.byedpi.utility.ClipboardUtils
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.getPreferences

class StrategyResultAdapter(
    private val context: Context,
    private val onApply: (String) -> Unit,
    /**
     * D-5/3: колбэк изменения отметок «в Свой список» — экран обновляет
     * доступность кнопки «Добавить отмеченные в Свой список».
     */
    private val onOwnChecksChanged: (() -> Unit)? = null,
) : RecyclerView.Adapter<StrategyResultAdapter.StrategyViewHolder>() {

    private var isTesting = false
    private val strategies = mutableListOf<StrategyResult>()

    /**
     * D-5/3 (план v7.3 §5 п.7): команды, отмеченные чекбоксом
     * «в Свой список». Ключ — СТРОКА команды (уникальна в таблице:
     * пак не содержит дубликатов, OwnList и набор экрана дедупируют);
     * переживает переупорядочивание таблицы.
     */
    private val ownChecked = mutableSetOf<String>()

    // U2: стратегии пака показываются кодами A1..C10, не сырыми строками.
    private val testSni: String =
        context.getPreferences().getStringNotNull("byedpi_proxytest_sni", "ya.ru")

    class StrategyViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val resultCard: MaterialCardView = view.findViewById(R.id.resultCard)
        val commandTextView: TextView = view.findViewById(R.id.commandTextView)
        val ownCheck: MaterialCheckBox = view.findViewById(R.id.addToOwnCheck)
        val progressLayout: LinearLayout = view.findViewById(R.id.progressLayout)
        val progressBar: ProgressBar = view.findViewById(R.id.progressBar)
        val progressTextView: TextView = view.findViewById(R.id.progressTextView)
        val expandButton: LinearLayout = view.findViewById(R.id.expandButton)
        val expandTextView: TextView = view.findViewById(R.id.expandTextView)
        val expandIcon: ImageView = view.findViewById(R.id.expandIcon)
        val sitesRecyclerView: RecyclerView = view.findViewById(R.id.sitesRecyclerView)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StrategyViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_strategy_result, parent, false)
        val holder = StrategyViewHolder(view)

        holder.commandTextView.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) {
                showCommandMenu(strategies[position].command)
            }
        }

        holder.expandButton.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) {
                strategies[position].isExpanded = !strategies[position].isExpanded
                notifyItemChanged(position)
            }
        }

        return holder
    }

    /** D-5/3: лучший результат — максимум баллов среди завершённых строк. */
    private fun bestCommand(): String? = strategies
        .filter { it.isCompleted && it.totalRequests > 0 }
        .maxByOrNull { it.successCount }
        ?.command

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: StrategyViewHolder, position: Int) {
        val strategy = strategies[position]

        // U2/U5: стратегия пака — только код (A1..C10), не сырая строка;
        // код берётся из прогона (по индексу пака), строковое сопоставление — запасной путь
        holder.commandTextView.text = strategy.code
            ?: StrategyCodes.displayFor(strategy.command, testSni)

        // D-5/3: чекбокс «в Свой список» — у ЗАВЕРШЁННЫХ строк.
        holder.ownCheck.setOnCheckedChangeListener(null)
        holder.ownCheck.isVisible = strategy.isCompleted
        holder.ownCheck.isChecked = strategy.command in ownChecked
        holder.ownCheck.setOnCheckedChangeListener { _, checked ->
            if (checked) ownChecked.add(strategy.command) else ownChecked.remove(strategy.command)
            onOwnChecksChanged?.invoke()
        }

        // D-5/3: лучший результат подсвечен обводкой карточки.
        if (strategy.isCompleted && strategy.command == bestCommand()) {
            holder.resultCard.strokeWidth = (2 * holder.resultCard.resources.displayMetrics.density).toInt()
            holder.resultCard.strokeColor = MaterialColors.getColor(
                holder.resultCard, androidx.appcompat.R.attr.colorPrimary,
            )
        } else {
            holder.resultCard.strokeWidth = 0
        }

        if (strategy.totalRequests > 0) {
            holder.progressLayout.visibility = View.VISIBLE
            holder.progressTextView.visibility = View.VISIBLE

            val isProgress = isTesting && !strategy.isCompleted

            if (isProgress) {
                holder.progressBar.isIndeterminate = true
                holder.progressTextView.text = "${strategy.successCount}/${strategy.totalRequests}"
            } else {
                holder.progressBar.isIndeterminate = false
                holder.progressBar.max = strategy.totalRequests
                holder.progressBar.progress = strategy.successCount
                holder.progressTextView.text = "${strategy.successCount}/${strategy.totalRequests}"
            }
        } else {
            holder.progressLayout.visibility = View.GONE
        }

        if (strategy.siteResults.isNotEmpty()) {
            holder.expandButton.visibility = View.VISIBLE

            if (strategy.isExpanded) {
                holder.expandTextView.text = context.getString(R.string.test_hide_details)
                holder.expandIcon.rotation = 180f
                holder.sitesRecyclerView.visibility = View.VISIBLE

                val siteAdapter = SiteResultAdapter()
                holder.sitesRecyclerView.layoutManager = LinearLayoutManager(context)
                holder.sitesRecyclerView.adapter = siteAdapter
                siteAdapter.updateSites(strategy.siteResults)
            } else {
                holder.expandTextView.text = context.getString(R.string.test_show_details)
                holder.expandIcon.rotation = 0f
                holder.sitesRecyclerView.visibility = View.GONE
            }
        } else {
            holder.expandButton.visibility = View.GONE
            holder.sitesRecyclerView.visibility = View.GONE
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: StrategyViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
        } else {
            val strategy = strategies[position]

            if (strategy.totalRequests > 0) {
                holder.progressLayout.visibility = View.VISIBLE
                holder.progressTextView.visibility = View.VISIBLE

                val isProgress = isTesting && !strategy.isCompleted

                if (isProgress) {
                    holder.progressBar.isIndeterminate = true
                    holder.progressTextView.text = "${strategy.successCount}/${strategy.totalRequests}"
                } else {
                    holder.progressBar.isIndeterminate = false
                    holder.progressBar.max = strategy.totalRequests
                    holder.progressBar.progress = strategy.successCount
                    holder.progressTextView.text = "${strategy.successCount}/${strategy.totalRequests}"
                }
            }

            if (strategy.siteResults.isNotEmpty() && holder.expandButton.isGone) {
                holder.expandButton.visibility = View.VISIBLE
            }

            if (strategy.isExpanded && holder.sitesRecyclerView.isVisible) {
                val adapter = holder.sitesRecyclerView.adapter
                if (adapter is SiteResultAdapter) {
                    adapter.updateSites(strategy.siteResults)
                }
            }
        }
    }

    override fun getItemCount(): Int {
        return strategies.size
    }

    fun updateStrategy(strategy: StrategyResult) {
        val position = strategies.indexOfFirst { it === strategy }
        if (position != -1) notifyItemChanged(position, "progress")
    }

    @SuppressLint("NotifyDataSetChanged")
    fun setTestingState(testing: Boolean) {
        if (isTesting == testing) return
        isTesting = testing
        notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateStrategies(newStrategies: List<StrategyResult>) {
        strategies.clear()

        val sorted = newStrategies.sortedWith(compareByDescending<StrategyResult> { it.isCompleted }
            .thenByDescending { it.successPercentage }
            .thenByDescending { it.successCount })

        strategies.addAll(sorted)
        notifyDataSetChanged()
    }

    /**
     * D-5/3: отмеченные команды в ПОРЯДКЕ ТАБЛИЦЫ (лучшая — выше).
     * Порядок сохраняется в OwnList (порядок добавления).
     */
    fun getOwnCheckedCommands(): List<String> =
        strategies.filter { it.command in ownChecked }.map { it.command }

    fun hasOwnChecks(): Boolean = ownChecked.isNotEmpty()

    /** Сброс отметок (новый прогон на экране / после добавления). */
    @SuppressLint("NotifyDataSetChanged")
    fun clearOwnChecks() {
        if (ownChecked.isEmpty()) return
        ownChecked.clear()
        notifyDataSetChanged()
        onOwnChecksChanged?.invoke()
    }

    private fun showCommandMenu(command: String) {
        val menuItems = arrayOf(
            context.getString(R.string.cmd_history_apply),
            context.getString(R.string.cmd_history_copy)
        )

        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.cmd_history_menu))
            .setItems(menuItems) { _, which ->
                when (which) {
                    0 -> onApply(command)
                    // U2: копируется код пака (A1..C10), не сырая строка
                    1 -> ClipboardUtils.copy(context, StrategyCodes.displayFor(command, testSni), "command")
                }
            }
            .show()
    }
}
