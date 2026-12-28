package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.StringRes
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.LegacyStrategyPack

/**
 * D-5/1 (план v7.3 §2.2/§3): хаб «Режимы» — единая точка входа в раздел
 * подбора. Открытие — кнопка главного окна «Режимы» (вместо «Редактор»).
 *
 * Порядок пунктов задан пользователем (грилинг Q12, §2.2): «Стандартный
 * список», «Свой список», «Экспериментальные тесты», «Диагностический
 * список», «Редактор командной строки». В D-5/1 — первые доступные пункты;
 * D-5/2 добавил «Свой список»; D-5/3 добавил «Экспериментальные тесты»
 * (никаких заглушек «coming soon» не оставляем).
 *
 * Карточки показывают заголовок, описание и мету пака (версия + число
 * стратегий) — само содержимое паков не показывается (Q11).
 *
 * Тематика — панк-оверлей BaseActivity (W11): экран наследует гамму без
 * собственных правок цветов.
 */
class ModesActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_modes)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.modes_title)

        val container = findViewById<LinearLayout>(R.id.modesContainer)

        // Пункты этапа D-5 (порядок §2.2 сохранён); D-5/2: «Свой список»;
        // D-5/3: «Экспериментальные тесты» (позиция 3, план §5 п.1).
        addEntry(
            container,
            R.string.modes_standard_title,
            R.string.modes_standard_desc,
            meta = getString(
                R.string.modes_pack_meta,
                DefaultStrategyPack.VERSION, DefaultStrategyPack.PACK.size,
            ),
        ) { startActivity(Intent(this, StandardListActivity::class.java)) }

        addEntry(
            container,
            R.string.modes_own_title,
            R.string.modes_own_desc,
            meta = null,
        ) { startActivity(Intent(this, OwnListActivity::class.java)) }

        addEntry(
            container,
            R.string.modes_exp_title,
            R.string.modes_exp_desc,
            meta = null,
        ) { startActivity(Intent(this, TestActivity::class.java)) }

        addEntry(
            container,
            R.string.modes_diag_title,
            R.string.modes_diag_desc,
            meta = getString(
                R.string.modes_pack_meta,
                LegacyStrategyPack.VERSION, LegacyStrategyPack.PACK.size,
            ),
        ) { startActivity(Intent(this, DiagnosticListActivity::class.java)) }

        addEntry(
            container,
            R.string.modes_cmd_title,
            R.string.modes_cmd_desc,
            meta = null,
        ) {
            // Тот же маршрут, что у прежней кнопки главного окна при
            // включённом командном режиме (Q12: сам редактор не меняется).
            val intent = Intent(this, SettingsActivity::class.java)
            intent.putExtra("open_fragment", "cmd")
            startActivity(intent)
        }

        // Шаг 7 (master-promt_v2 §8): «Умный генератор» — новый пункт хаба,
        // ПОСЛЕДНИМ: заданный пользователем порядок Q12 не пересматривается;
        // генератор не занимает главный экран (§8).
        addEntry(
            container,
            R.string.modes_gen_title,
            R.string.modes_gen_desc,
            meta = null,
        ) { startActivity(Intent(this, GeneratorActivity::class.java)) }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /** Карточка одного пункта хаба: inflate item_mode_entry + обработчик. */
    private fun addEntry(
        container: LinearLayout,
        @StringRes titleRes: Int,
        @StringRes descRes: Int,
        meta: String?,
        onClick: () -> Unit,
    ) {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_mode_entry, container, false)
        view.findViewById<MaterialTextView>(R.id.modeTitle).setText(titleRes)
        view.findViewById<MaterialTextView>(R.id.modeDesc).setText(descRes)
        val metaView = view.findViewById<MaterialTextView>(R.id.modeMeta)
        if (meta.isNullOrBlank()) {
            metaView.visibility = View.GONE
        } else {
            metaView.text = meta
            metaView.visibility = View.VISIBLE
        }
        view.setOnClickListener { onClick() }
        container.addView(view)
    }
}
