package io.github.romanvht.byedpi.activities

import android.net.VpnService
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.isVisible
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.DomainListUtils
import io.github.romanvht.byedpi.utility.NetworkProfiles
import io.github.romanvht.byedpi.utility.ProfilePrompts
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.mode

/**
 * D-5/1 (план v7.3 §3): «Стандартный список» — оценки 22 стратегий пака S
 * из профиля ТЕКУЩЕЙ сети. Строки формата «№N_ X/27»: балл =
 * scores_by_strategy профиля, знаменатель — totalRequests того же прогона
 * (Profile.total_requests; у профилей старых версий — размер текущего
 * чек-листа). Сортировка по убыванию балла, лучшая сверху; текущая
 * применённая стратегия помечается. Стратегии без оценки (−1, не
 * тестировались) — серые и недоступны для выбора.
 *
 * Тап по тестированной → подтверждение → применить (аналог пикера
 * закреплённых стратегий главного окна: byedpi_cmd_args + владелец-сеть
 * D4fix/1, карточка «обновить профиль?» D4fix/2, перезапуск движка, если
 * работает). Пустое состояние (профиля сети нет) — подсказка про
 * автоподбор.
 *
 * Тематика — панк-оверлей BaseActivity (W11).
 */
class StandardListActivity : BaseActivity() {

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
        setContentView(R.layout.activity_standard_list)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.modes_standard_title)

        packMeta = findViewById(R.id.stdPackMeta)
        packMeta.text = getString(
            R.string.modes_pack_meta,
            DefaultStrategyPack.VERSION, DefaultStrategyPack.PACK.size,
        )
        emptyView = findViewById(R.id.stdEmpty)
        container = findViewById(R.id.stdContainer)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /** Пересборка списка по профилю текущей сети (смена сети учтётся). */
    private fun render() {
        container.removeAllViews()

        val netKey = NetworkProfiles.currentNetworkKey(this)
        val profile = NetworkProfiles.loadAll(this)[netKey]
        val scores = profile?.scores_by_strategy ?: emptyMap()
        // Пустое состояние — пока у сети НЕТ ни одной оценки пака S:
        // профиля нет вовсе (пустые scores_by_strategy) или в нём только
        // оценки своего списка (c1..cN) / старых кодов A1..C10.
        val hasPackScores = scores.keys.any { StrategyCodes.indexOrNull(it) != null }

        if (profile == null || !hasPackScores) {
            emptyView.isVisible = true
            return
        }
        emptyView.isVisible = false

        // Знаменатель оценок — totalRequests того же прогона (D-5/1);
        // у профилей старых версий поля нет — размер текущего чек-листа.
        val total = profile.total_requests.takeIf { it > 0 }
            ?: DomainListUtils.getActiveDomains(this).size

        val sni = getPreferences().getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val currentIndex = StrategyCodes.indexForCommand(
            getPreferences().getCmdArgs(), sni,
        )

        // Тестированные — по убыванию балла (при равных — порядок пака,
        // стелс-порядок §4.6); нетестированные — серые в конце, в порядке пака.
        val rows = (0 until DefaultStrategyPack.PACK.size).map { index ->
            Row(index, StrategyCodes.codeFor(index), scores[StrategyCodes.codeFor(index)] ?: -1)
        }.sortedWith(
            compareBy<Row> { it.score < 0 }.thenByDescending { it.score }.thenBy { it.index }
        )

        rows.forEach { row -> container.addView(buildRow(row, currentIndex, total)) }
    }

    private fun buildRow(row: Row, currentIndex: Int?, total: Int): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_strategy_score, container, false)
        val scoreText = view.findViewById<MaterialTextView>(R.id.scoreText)
        val tested = row.score >= 0
        scoreText.text = if (tested) {
            getString(R.string.modes_score_pack, row.index + 1, row.score, total)
        } else {
            getString(R.string.modes_score_untested, row.index + 1)
        }
        view.findViewById<MaterialTextView>(R.id.currentMark).isVisible =
            row.index == currentIndex

        if (!tested) {
            // Нетестированная: серая, клик недоступен (план §3 п.2).
            view.isClickable = false
            view.isFocusable = false
            view.alpha = 0.45f
            return view
        }

        view.setOnClickListener { confirmApply(row) }
        return view
    }

    /** Подтверждение применения (план §3 п.2: тап → подтверждение → применить). */
    private fun confirmApply(row: Row) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.modes_apply_confirm, row.code))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                applyStrategy(DefaultStrategyPack.PACK[row.index], row.code)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Применение тестированной стратегии пака — тот же контур, что у
     * пикера главного окна (applyStrategy, D4fix/1 + D4fix/2): строка
     * помечается владельцем-сетью; в сети с профилем — карточка «обновить
     * профиль?»; работающий движок перезапускается.
     */
    private fun applyStrategy(commandText: String, label: String) {
        val ownerKey = NetworkProfiles.currentNetworkKey(this)
        getPreferences().edit {
            putString("byedpi_cmd_args", commandText)
            putString(NetworkProfiles.KEY_ARGS_OWNER_NET, ownerKey)
        }

        if (NetworkProfiles.hasProfile(this, ownerKey)) {
            ProfilePrompts.offer(
                this,
                ProfilePrompts.Pending(
                    kind = ProfilePrompts.KIND_MANUAL,
                    netKey = ownerKey,
                    netName = NetworkProfiles.displayName(this, ownerKey),
                    strategyLabel = label,
                    createdAt = System.currentTimeMillis(),
                    command = commandText,
                ),
            )
        }

        if (appStatus.first == AppStatus.Running) {
            val mode = getPreferences().mode()
            if (mode == Mode.VPN && VpnService.prepare(this) != null) {
                return
            }
            ServiceManager.restart(this, mode)
            Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
        }

        render()
    }
}
