package io.github.romanvht.byedpi.activities

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.utility.NetworkProfiles
import io.github.romanvht.byedpi.utility.ProfilesTransfer
import io.github.romanvht.byedpi.utility.SettingsUtils
import java.io.File

/**
 * P15/D-2 (план v7.2 §3): экран «Профили сетей».
 *
 * Список профилей per-идентификатор сети (+ профиль «по умолчанию» для
 * неопределённых сетей): дата/балл последнего автоподбора, стратегия и
 * тумблеры; действия «Применить сейчас», «Переименовать» (ручное имя
 * сети, §3.1), «Перезаписать из текущих настроек», «Экспортировать»
 * (D-5/4fix1), «Удалить» (в двух рядах — один ряд из 4–5 кнопок
 * переполняется на узких экранах, тест пользователя 2026-12-23).
 * Внизу — «Сохранить текущие настройки как профиль» (текущая сеть, а при
 * неопределённой — профиль «по умолчанию»). Меню (⋮) — «Экспортировать
 * профили» (выбор галочками) и «Импортировать профили» (ОВ-3).
 *
 * Экспорт (D-5/4fix1: тест пользователя — «экспортировать свой профиль,
 * сохранить где-нибудь на устройстве или загрузить сразу в Телеграм в
 * избранное»): один профиль — кнопкой карточки; произвольный набор —
 * через меню (мульти-выбор, все отмечены). Файл — общий json-контейнер
 * AppSettings (только секция profiles): все три пути импорта читают его
 * без изменений. Назначения: «Сохранить в файл…» (FileActivity — тот же
 * браузер, что у экспорта настроек) и «Поделиться…» (ACTION_SEND с файлом
 * из кеша через FileProvider — Telegram «Избранное», почта и др.;
 * приложение само ничего не отправляет и никуда не ходит). Маскирование
 * ОВ-5 то же: строки Стандартного списка — enc1:, свои строки и пак 30 —
 * открытым текстом.
 *
 * Разрешения (D-2, решение грилинга Q1 «Nearby 13+»): геолокация убрана
 * из приложения и не запрашивается НИКОГДА.
 * - Android 13+: имя Wi-Fi доступно по разрешению «Рядом с
 *   устройствами» (NEARBY_WIFI_DEVICES с neverForLocation) — запрос
 *   живёт ТОЛЬКО здесь, с объяснением;
 * - Android 9–12: SSID недоступен принципиально — сеть определяется
 *   отпечатком (шлюз/подсеть/DNS) БЕЗ каких-либо разрешений, экран
 *   ничего не запрашивает; для различения одинаково настроенных
 *   роутеров — «Переименовать» (риск документируется подсказкой).
 *
 * Тематика — панк-оверлей BaseActivity (W11): экран наследует гамму
 * без собственных правок цветов.
 */
class NetworkProfilesActivity : BaseActivity() {

    private companion object {
        private const val TAG = "NetworkProfiles"
    }

    private lateinit var container: LinearLayout
    private lateinit var currentNetwork: MaterialTextView
    private lateinit var fingerprintHint: MaterialTextView
    private lateinit var nearbyText: MaterialTextView
    private lateinit var nearbyButton: MaterialButton

    private val nearbyPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                render()
            } else {
                currentNetwork.text = getString(R.string.np_current_network_unknown)
            }
        }

    /**
     * D-5/4 (ОВ-3, решение пользователя: оставить): SAF-выбор .json для
     * массового импорта профилей — ВСЕ профили файла переносятся, конфликты
     * решаются диалогом Q9 по каждому. Полезно сразу после переустановки.
     */
    private val profilesImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importProfiles(uri)
        }

    /**
     * D-5/4fix1: результат FileActivity (MODE_CREATE, TYPE_PROFILES) —
     * uri системного SAF-пикера или путь внутреннего браузера; сюда
     * пишется готовый json экспорта ([pendingExportKeys] — подмножество,
     * выбранное перед запуском; null после смерти процесса — экспорт
     * отменяется, данные заново не угадываются).
     */
    private var pendingExportKeys: Set<String>? = null

    private val profilesExportLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val keys = pendingExportKeys
            pendingExportKeys = null
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            if (data.getStringExtra(FileActivity.EXTRA_MODE) != FileActivity.MODE_CREATE) {
                return@registerForActivityResult
            }
            if (keys == null) {
                Toast.makeText(this, R.string.np_export_failed, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val json = ProfilesTransfer.exportJson(this, keys)
            if (json == null) {
                Toast.makeText(this, R.string.np_export_failed, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val uri = data.data
            val path = data.getStringExtra(FileActivity.EXTRA_PATH)
            val written = when {
                uri != null -> writeJson(uri, json)
                path != null -> writeJson(File(path), json)
                else -> false
            }
            if (written) {
                Log.i(TAG, "Profiles export saved: ${keys.size} profile(s)")
                Toast.makeText(
                    this,
                    getString(R.string.np_export_done, keys.size),
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                Toast.makeText(this, R.string.np_export_failed, Toast.LENGTH_SHORT).show()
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
        fingerprintHint = findViewById(R.id.npFingerprintHint)
        nearbyText = findViewById(R.id.npNearbyText)
        nearbyButton = findViewById(R.id.npRequestNearby)
        findViewById<MaterialButton>(R.id.npSaveCurrent).setOnClickListener {
            // D-2: ключ текущей сети — SSID (13+) или отпечаток «net:…»;
            // сеть не определена — профиль «по умолчанию».
            val key = NetworkProfiles.currentNetworkKey(this)
            NetworkProfiles.overwriteFromCurrent(this, key)
            render()
        }
        nearbyButton.setOnClickListener {
            nearbyPermissionLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_network_profiles, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_export_profiles -> {
            showExportSelectionDialog()
            true
        }
        R.id.action_import_profiles -> {
            openProfilesImport()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun openProfilesImport() {
        try {
            profilesImportLauncher.launch(arrayOf("application/json"))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.import_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * D-5/4 (ОВ-3): массовый импорт всех профилей файла — конфликты
     * решаются тем же диалогом Q9 по каждому ключу; итог — сводный toast.
     */
    private fun importProfiles(uri: Uri) {
        val payloads = SettingsUtils.readSettings(this, uri)?.profiles.orEmpty()
        if (payloads.isEmpty()) {
            Toast.makeText(this, R.string.np_import_empty, Toast.LENGTH_SHORT).show()
            return
        }
        ProfilesTransfer.importWithConflicts(this, payloads) { counts ->
            ProfilesTransfer.summaryToast(this, counts)
            render()
        }
    }

    // ---------------- экспорт (D-5/4fix1) ----------------

    /**
     * Порядок карточек: профиль «по умолчанию» первым, остальные по ключу.
     * Общий для списка (render) и диалога экспорта.
     */
    private fun orderedProfileKeys(
        profiles: Map<String, NetworkProfiles.Profile>,
    ): List<String> = buildList {
        if (profiles.containsKey(NetworkProfiles.DEFAULT_SSID)) {
            add(NetworkProfiles.DEFAULT_SSID)
        }
        addAll(profiles.keys.filter { it != NetworkProfiles.DEFAULT_SSID })
    }

    /**
     * Экспорт из меню: выбор профилей галочками (все отмечены; кнопка ОК
     * отключена, пока не выбран ни один) → диалог назначения.
     * Экспорт ОДНОГО профиля идёт мимо этого диалога — прямо из кнопки
     * карточки в [showExportDestinationDialog].
     */
    private fun showExportSelectionDialog() {
        val profiles = NetworkProfiles.loadAll(this)
        if (profiles.isEmpty()) {
            Toast.makeText(this, R.string.np_export_none, Toast.LENGTH_SHORT).show()
            return
        }
        val keys = orderedProfileKeys(profiles)
        val labels = keys.map { NetworkProfiles.displayName(this, it) }.toTypedArray()
        val checked = BooleanArray(keys.size) { true }

        lateinit var dialog: AlertDialog
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.np_export_all)
            .setMultiChoiceItems(labels, checked) { _, _, _ ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked.any { it }
            }
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            val positiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positiveButton.setOnClickListener {
                val selected = keys.filterIndexed { index, _ -> checked[index] }.toSet()
                if (selected.isNotEmpty()) {
                    dialog.dismiss()
                    showExportDestinationDialog(selected)
                }
            }
            positiveButton.isEnabled = checked.any { it }
        }
        dialog.show()
    }

    /**
     * Назначение экспорта выбранного подмножества ([keys]):
     * «Сохранить в файл…» — FileActivity (тот же браузер, что у экспорта
     * настроек: внутренняя память / SAF), «Поделиться…» — ACTION_SEND с
     * файлом из кеша через FileProvider (Telegram «Избранное», почта, …).
     */
    private fun showExportDestinationDialog(keys: Set<String>) {
        val items = arrayOf(
            getString(R.string.np_export_save),
            getString(R.string.np_export_share),
        )
        AlertDialog.Builder(this)
            .setTitle(
                if (keys.size == 1) {
                    NetworkProfiles.displayName(this, keys.first())
                } else {
                    getString(R.string.np_export_title_count, keys.size)
                }
            )
            .setItems(items) { _, which ->
                when (which) {
                    0 -> launchExportSave(keys)
                    1 -> shareProfiles(keys)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * «Сохранить в файл…»: FileActivity MODE_CREATE + TYPE_PROFILES.
     * D-5/4fix2: имя по умолчанию — имена выбранных профилей (без
     * префиксов, кап по байтам UTF-8, санитизация ФС) вместо «bbd_profiles_<штамп>».
     */
    private fun launchExportSave(keys: Set<String>) {
        try {
            pendingExportKeys = keys
            val intent = Intent(this, FileActivity::class.java)
            intent.putExtra(FileActivity.EXTRA_MODE, FileActivity.MODE_CREATE)
            intent.putExtra(FileActivity.EXTRA_TYPE, FileActivity.TYPE_PROFILES)
            intent.putExtra(
                FileActivity.EXTRA_SUGGESTED_NAME,
                ProfilesTransfer.exportFileName(this, keys),
            )
            profilesExportLauncher.launch(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open export picker", e)
            pendingExportKeys = null
            Toast.makeText(this, R.string.np_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * «Поделиться…»: json в кеш (cache/export/, файловая папка объявлена
     * в file_paths.xml), uri через FileProvider → системный шеринг.
     * Предыдущие файлы кеша стираются — они уже доставлены или брошены.
     */
    private fun shareProfiles(keys: Set<String>) {
        try {
            val json = ProfilesTransfer.exportJson(this, keys)
            if (json == null) {
                Toast.makeText(this, R.string.np_export_failed, Toast.LENGTH_SHORT).show()
                return
            }
            val dir = ProfilesTransfer.exportCacheDir(this)
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, ProfilesTransfer.exportFileName(this, keys))
            file.writeText(json)
            val uri = FileProvider.getUriForFile(
                this, "${packageName}.fileprovider", file,
            )
            // v1 (как у диагностики): системный шеринг — приложение само
            // ничего не отправляет и никуда не ходит.
            val send = Intent(Intent.ACTION_SEND)
                .setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.np_export_share)))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to share profiles export", e)
            Toast.makeText(this, R.string.np_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun writeJson(uri: Uri, json: String): Boolean = try {
        contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) } != null
    } catch (e: Exception) {
        Log.w(TAG, "Failed to write export to uri", e)
        false
    }

    private fun writeJson(file: File, json: String): Boolean = try {
        file.writeText(json)
        true
    } catch (e: Exception) {
        Log.w(TAG, "Failed to write export to file", e)
        false
    }

    override fun onResume() {
        super.onResume()
        maybeRequestNearby()
        render()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    /**
     * Правило п.8 смоука + D-2 §3: запрос «Рядом с устройствами» — один
     * раз, осознанно, из этого экрана. На Android 9–12 запроса нет
     * вовсе: сеть определяется отпечатком без разрешений.
     */
    private fun maybeRequestNearby() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            nearbyText.isVisible = false
            nearbyButton.isVisible = false
            return
        }
        val granted = NetworkProfiles.hasNearbyPermission(this)
        nearbyText.isVisible = !granted
        nearbyButton.isVisible = !granted
    }

    private fun render() {
        val net = NetworkProfiles.currentNetworkId(this)
        val profiles = NetworkProfiles.loadAll(this).toSortedMap()

        currentNetwork.text = when (net?.method) {
            NetworkProfiles.METHOD_NEARBY ->
                getString(R.string.np_current_network, net.key)
            NetworkProfiles.METHOD_FINGERPRINT -> getString(
                R.string.np_current_network_method,
                net.name ?: net.key,
                getString(R.string.np_method_fingerprint),
            )
            else -> getString(R.string.np_current_network_unknown)
        }
        // Риск одинаковых роутеров документируется только там, где он есть.
        fingerprintHint.isVisible = net?.method == NetworkProfiles.METHOD_FINGERPRINT

        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val orderedKeys = orderedProfileKeys(profiles)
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

    private fun methodLabel(method: String): String = when (method) {
        NetworkProfiles.METHOD_NEARBY -> getString(R.string.np_method_nearby)
        NetworkProfiles.METHOD_FINGERPRINT -> getString(R.string.np_method_fingerprint)
        else -> getString(R.string.np_method_default)
    }

    private fun makeProfileRow(
        inflater: LayoutInflater,
        key: String,
        profile: NetworkProfiles.Profile,
    ): View {
        val view = inflater.inflate(R.layout.item_network_profile, container, false)

        view.findViewById<MaterialTextView>(R.id.npSsid).text =
            NetworkProfiles.displayName(this, key)

        // D-2: метод идентификации + DNS-метка профиля (§5 лёгкая часть);
        // для профилей прежних версий (без v2-полей) строка скрыта.
        val methodView = view.findViewById<MaterialTextView>(R.id.npMethod)
        val methodLine = buildString {
            if (profile.id_method.isNotBlank()) append(methodLabel(profile.id_method))
            if (profile.dns_system.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(profile.dns_system)
            }
            // D-4/3 (план §5): фейк-SNI стратегии профиля — в строке метода
            if (profile.fake_sni.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(getString(R.string.np_profile_sni, profile.fake_sni))
            }
        }
        methodView.text = methodLine
        methodView.isVisible = methodLine.isNotBlank()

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
            if (NetworkProfiles.applyNow(this, key)) {
                toast(getString(R.string.np_applied_toast, NetworkProfiles.displayName(this, key)))
                render()
            }
        }

        view.findViewById<MaterialButton>(R.id.npRename).setOnClickListener {
            showRenameDialog(key, profile)
        }

        view.findViewById<MaterialButton>(R.id.npOverwrite).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.np_overwrite)
                .setMessage(getString(R.string.np_overwrite_confirm,
                    NetworkProfiles.displayName(this, key)))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    NetworkProfiles.overwriteFromCurrent(this, key)
                    render()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        // D-5/4fix1: экспорт ОДНОГО профиля — выбор назначения напрямую
        // (сохранить в файл / шеринг), без диалога выбора профилей.
        view.findViewById<MaterialButton>(R.id.npExport).setOnClickListener {
            showExportDestinationDialog(setOf(key))
        }

        view.findViewById<MaterialButton>(R.id.npDelete).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.np_delete)
                .setMessage(getString(R.string.np_delete_confirm,
                    NetworkProfiles.displayName(this, key)))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    NetworkProfiles.delete(this, key)
                    render()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        return view
    }

    /**
     * D-2 (§3.1): ручное имя сети — главный способ различать одинаково
     * настроенные роутеры на Android 9–12; имя отображается везде
     * (главное окно, список профилей, логи). Пустой ввод снимает имя.
     */
    private fun showRenameDialog(key: String, profile: NetworkProfiles.Profile) {
        val prefill = NetworkProfiles.networkName(this, key)
            ?: profile.net_name.takeIf { it.isNotBlank() }
            ?: key.takeIf { !it.startsWith("net:") }
            ?: ""
        val input = EditText(this).apply {
            hint = getString(R.string.np_name_hint)
            setSingleLine()
            setText(prefill)
        }
        val density = resources.displayMetrics.density
        val wrap = FrameLayout(this).apply {
            setPadding(
                (24 * density).toInt(),
                (8 * density).toInt(),
                (24 * density).toInt(),
                0,
            )
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.np_name_dialog_title)
            .setView(wrap)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                NetworkProfiles.setNetworkName(this, key, name)
                toast(
                    getString(
                        R.string.np_name_saved,
                        NetworkProfiles.displayName(this, key),
                    )
                )
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
    }
}
