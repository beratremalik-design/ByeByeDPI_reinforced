package io.github.romanvht.byedpi.activities

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.google.android.material.appbar.MaterialToolbar
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.FAILED_BROADCAST
import io.github.romanvht.byedpi.data.STARTED_BROADCAST
import io.github.romanvht.byedpi.data.STOPPED_BROADCAST
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.SettingsUtils
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull

/**
 * W11 (п.6 продолжение): панк-палитра W10 — во ВСЕХ окнах приложения,
 * динамически по состоянию движка (решение пользователя 02.12: остальные
 * экраны — динамика, как главное окно). Включено — зелёная гамма
 * (#002009 фон / #8CD09F элементы), выключено — красная (#171112 / #FBACBC),
 * текст белый; карточка = фон + 10% акцента (блок W10 в colors.xml).
 *
 * Механика:
 * 1) палитра-оверлей темы (ThemeOverlay.ByeDPI.PunkOn/PunkOff) применяется
 *    в onCreate ДО inflate контента — атрибуты color-семейства и textColor
 *    у всех экранов, preference-фрагментов, item-layout'ов и диалогов
 *    разрешаются уже в панк-гамме;
 * 2) хром окна (статус-/навбары, тулбар с титулом/overflow/стрелкой «назад»)
 *    красится программно — тем же способом, что и главное окно в W10
 *    (образец — MainActivity.applyPunkState);
 * 3) смена состояния движка при открытом экране (broadcast'ы
 *    STARTED/STOPPED/FAILED или возврат на экран после паузы) — полный
 *    recreate: view, отрисованные по прежней палитре, пересобираются.
 *
 * Material3 DynamicColors на Android 12+ нейтрализованы: вызов
 * DynamicColors.applyToActivityIfAvailable убран, темы v31 переведены
 * на нединамический родитель — иначе палитра поплывёт на части устройств.
 *
 * MainActivity — исключение (punkAutoThemed = false): он ведёт свою
 * панк-логику (applyPunkState/swapPunk: оптимистичная отрисовка, вспышка,
 * пульс, честный откат). Оверлей применяется и ему — диалоги главного окна
 * («О программе», пикер стратегий, редактор) наследуют гамму.
 */
abstract class BaseActivity : AppCompatActivity() {

    /** Экраны с перекраской хрома и слежением состояния (см. документацию класса). */
    protected open val punkAutoThemed: Boolean = true

    private var punkShownRunning: Boolean? = null

    private val punkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                STARTED_BROADCAST, STOPPED_BROADCAST, FAILED_BROADCAST -> syncPunkState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = getPreferences()

        val lang = prefs.getStringNotNull("language", "system")
        SettingsUtils.setLang(lang)

        val theme = prefs.getStringNotNull("app_theme", "system")
        SettingsUtils.setTheme(theme)

        // W11: DynamicColors (Android 12+) больше не применяются — палитра
        // приложения задаётся панк-оверлеем, а не цветами устройства.
        super.onCreate(savedInstanceState)

        // Оверлей ДО inflate контента: диалоги и все экраны наследуют гамму.
        applyPunkOverlay(engineRunning())
    }

    protected fun setupToolbar() {
        val toolbar: MaterialToolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
    }

    override fun onContentChanged() {
        super.onContentChanged()
        if (punkAutoThemed) applyPunkTheme()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onResume() {
        super.onResume()
        if (punkAutoThemed) {
            val filter = IntentFilter().apply {
                addAction(STARTED_BROADCAST)
                addAction(STOPPED_BROADCAST)
                addAction(FAILED_BROADCAST)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(punkReceiver, filter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(punkReceiver, filter)
            }
            syncPunkState()
        }
    }

    override fun onPause() {
        super.onPause()
        if (punkAutoThemed) unregisterReceiver(punkReceiver)
    }

    private fun engineRunning(): Boolean = appStatus.first == AppStatus.Running

    /** Оверлей панк-палитры (см. values/themes.xml, блок W11). */
    private fun applyPunkOverlay(running: Boolean) {
        punkShownRunning = running
        theme.applyStyle(
            if (running) R.style.ThemeOverlay_ByeDPI_PunkOn
            else R.style.ThemeOverlay_ByeDPI_PunkOff,
            true,
        )
    }

    /** Хром окна в панк-гамме (образец — applyPunkState в MainActivity). */
    private fun applyPunkTheme() {
        val running = engineRunning()
        punkShownRunning = running

        val bg = punkColor(if (running) R.color.punk_on_bg else R.color.punk_off_bg)
        val text = punkColor(if (running) R.color.punk_on_text else R.color.punk_off_text)

        window.statusBarColor = bg
        window.navigationBarColor = bg
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        findViewById<MaterialToolbar>(R.id.toolbar)?.let { toolbar ->
            toolbar.setBackgroundColor(bg)
            toolbar.setTitleTextColor(text)
            toolbar.overflowIcon?.mutate()?.setTint(text)
            toolbar.navigationIcon?.mutate()?.setTint(text)
        }
    }

    /** Смена состояния движка при открытом экране — пересборка окна. */
    private fun syncPunkState() {
        val shown = punkShownRunning
        if (shown != null && shown != engineRunning()) recreate()
    }

    /** Цвет из палитры панк-темы (см. values/colors.xml, блок W10). */
    private fun punkColor(id: Int): Int = ContextCompat.getColor(this, id)
}
