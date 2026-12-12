package io.github.romanvht.byedpi.activities

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.utility.NetworkProfiles

/**
 * P15 (план развития v7.1 §2.1): экран «Профили сетей».
 *
 * Список профилей per-SSID (+ профиль «по умолчанию» для сетей без
 * доступного SSID): дата/балл последнего автоподбора, стратегия и
 * тумблеры; действия «Применить сейчас» (радиокнопка-фоллбек спеки),
 * «Перезаписать из текущих настроек», «Удалить». Внизу — «Сохранить
 * текущие настройки как профиль» (текущая сеть, а при недоступном
 * SSID — профиль «по умолчанию»).
 *
 * Геолокация: Android 9+ отдаёт SSID только при ACCESS_FINE_LOCATION
 * и включённой геолокации — экран объясняет это и запрашивает
 * разрешение; без него работает fallback (профиль «по умолчанию» +
 * ручной выбор). Координаты не читаются и не сохраняются — только
 * имя Wi-Fi.
 *
 * Тематика — панк-оверлей BaseActivity (W11): экран наследует гамму
 * без собственных правок цветов.
 */
class NetworkProfilesActivity : BaseActivity() {

    private lateinit var container: LinearLayout
    private lateinit var currentNetwork: MaterialTextView
    private lateinit var locationText: MaterialTextView
    private lateinit var locationButton: MaterialButton

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                render()
            } else {
                currentNetwork.text = getString(R.string.np_current_network_unknown)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_network_profiles)
        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.network_profiles)

        container = findViewById(R.id.npContainer)
        currentNetwork = findViewById(R.id.npCurrentNetwork)
        locationText = findViewById(R.id.npLocationText)
        locationButton = findViewById(R.id.npRequestLocation)
        findViewById<MaterialButton>(R.id.npSaveCurrent).setOnClickListener {
            // D-2: ключ текущей сети — SSID (13+) или отпечаток «net:…»;
            // сеть не определена — профиль «по умолчанию».
            val ssid = NetworkProfiles.currentNetworkKey(this)
            NetworkProfiles.overwriteFromCurrent(this, ssid)
            render()
        }
        locationButton.setOnClickListener {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    override fun onResume() {
        super.onResume()
        maybeRequestLocation()
        render()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /** Правило п.8 смоука: запрос геолокации — один раз, осознанно, из этого экрана. */
    private fun maybeRequestLocation() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        locationText.isVisible = !granted
        locationButton.isVisible = !granted
    }

    private fun render() {
        val ssid = NetworkProfiles.currentSsid(this)
        val profiles = NetworkProfiles.loadAll(this).toSortedMap()

        currentNetwork.text = if (ssid != null) {
            getString(R.string.np_current_network, ssid)
        } else {
            getString(R.string.np_current_network_unknown)
        }

        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val orderedKeys = buildList {
            if (profiles.containsKey(NetworkProfiles.DEFAULT_SSID)) {
                add(NetworkProfiles.DEFAULT_SSID)
            }
            addAll(profiles.keys.filter { it != NetworkProfiles.DEFAULT_SSID })
        }
        for (key in orderedKeys) {
            val profile = profiles[key] ?: continue
            container.addView(makeProfileRow(inflater, key, profile))
        }
        if (orderedKeys.isEmpty()) {
            val empty = MaterialTextView(this).apply {
                text = getString(R.string.np_empty)
                setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            container.addView(empty)
        }
    }

    private fun makeProfileRow(
        inflater: LayoutInflater,
        ssid: String,
        profile: NetworkProfiles.Profile,
    ): View {
        val view = inflater.inflate(R.layout.item_network_profile, container, false)

        view.findViewById<MaterialTextView>(R.id.npSsid).text =
            NetworkProfiles.displayName(this, ssid)

        val strategyText = if (profile.strategy_custom) profile.strategy
        else StrategyCodes.indexOrNull(profile.strategy)
            ?.let { StrategyCodes.codeFor(it) } ?: profile.strategy
        val whenSaved = (profile.last_autotune.ifBlank { profile.saved_at })
            .replace("T", " ")
        view.findViewById<MaterialTextView>(R.id.npMeta).text = getString(
            R.string.np_profile_meta,
            strategyText, whenSaved,
        )

        val toggles = buildList {
            if (profile.chaos) add(getString(R.string.np_toggle_chaos))
            if (profile.kernel_jitter) add(getString(R.string.np_toggle_kernel))
            if (profile.doh) add(getString(R.string.np_toggle_doh))
        }.joinToString(", ")
        view.findViewById<MaterialTextView>(R.id.npScores).text = buildString {
            if (profile.last_avg > 0) append(getString(R.string.np_profile_avg, profile.last_avg))
            if (profile.last_youtubei.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(getString(R.string.np_profile_youtubei, profile.last_youtubei))
            }
            if (toggles.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(toggles)
            }
            if (isEmpty()) append(getString(R.string.np_profile_settings_only))
        }

        view.findViewById<MaterialButton>(R.id.npApply).setOnClickListener {
            if (NetworkProfiles.applyNow(this, ssid)) {
                toast(getString(R.string.np_applied_toast, NetworkProfiles.displayName(this, ssid)))
                render()
            }
        }

        view.findViewById<MaterialButton>(R.id.npOverwrite).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.np_overwrite)
                .setMessage(getString(R.string.np_overwrite_confirm,
                    NetworkProfiles.displayName(this, ssid)))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    NetworkProfiles.overwriteFromCurrent(this, ssid)
                    render()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        view.findViewById<MaterialButton>(R.id.npDelete).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.np_delete)
                .setMessage(getString(R.string.np_delete_confirm,
                    NetworkProfiles.displayName(this, ssid)))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    NetworkProfiles.delete(this, ssid)
                    render()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        return view
    }

    private fun toast(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
    }
}
