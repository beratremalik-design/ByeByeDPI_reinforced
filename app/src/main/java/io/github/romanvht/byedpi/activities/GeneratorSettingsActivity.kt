package io.github.romanvht.byedpi.activities

import android.os.Bundle
import android.view.MenuItem
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.fragments.GeneratorSettingsFragment

/**
 * Хост экрана «Настройки генератора» (P5, этап 14) — паттерн
 * [TestSettingsActivity]: тулбар + контейнер фрагмента.
 * Вход — кнопка «Настройки» на экране генератора ([GeneratorActivity]).
 */
class GeneratorSettingsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_generator_settings)
        setupToolbar()
        supportActionBar?.title = getString(R.string.gen_settings_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.generator_settings_container, GeneratorSettingsFragment())
                .commit()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        android.R.id.home -> {
            onBackPressedDispatcher.onBackPressed()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }
}
