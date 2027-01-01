package io.github.romanvht.byedpi.activities

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.databinding.ActivityMainBinding
import io.github.romanvht.byedpi.services.DiagnosticsService
import io.github.romanvht.byedpi.services.GeneratorService
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import kotlin.system.exitProcess

class MainActivity : BaseActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var historyUtils: HistoryUtils

    /**
     * W11: главный экран ведёт свою панк-логику (applyPunkState/swapPunk —
     * оптимистичная отрисовка, вспышка, пульс, честный откат), поэтому
     * перекраска хрома из BaseActivity и его recreate при смене состояния
     * не нужны. Оверлей палитры BaseActivity применяет и здесь — диалоги
     * главного окна («О программе», пикер стратегий, редактор) в гамме.
     */
    override val punkAutoThemed: Boolean = false

    /**
     * W10 (п.6): показанное состояние панк-кнопки. null — первая отрисовка
     * (без анимации), иначе переключение идёт с кроссфейдом и пульсом.
     */
    private var punkRunningShown: Boolean? = null

    /**
     * A (план 2027-01-01 §1.3): лончерный клик уже запустил/перезапустил
     * движок — отложенный автоподбор (maybeRunStartup) в этом onCreate
     * не планируется (гонка старта движка и автоподбора).
     */
    private var launcherEngineHandled = false

    companion object {
        private val TAG: String = MainActivity::class.java.simpleName
        private const val BATTERY_OPTIMIZATION_REQUESTED = "battery_optimization_requested"

        /** D-2 §3.1: сети, которым уже предлагали ручное имя (один раз на сеть). */
        private const val NET_NAMING_OFFERED = "byedpi_net_naming_offered"

        private fun collectLogs(): String? {
            return try {
                val process = Runtime.getRuntime().exec("logcat *:D -d")
                process.inputStream.bufferedReader().use { reader ->
                    reader.readText()
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Failed to collect logs", exception)
                null
            }
        }
    }

    private val vpnRegister =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) {
                // A (план 2027-01-01 §1.3): за время системного диалога
                // разрешения могла стартовать фоновая задача — движок не
                // поднимаем (guard лончерного клика, тот же тост)
                if (backgroundTaskRunning()) {
                    Toast.makeText(this, R.string.main_launcher_task_running, Toast.LENGTH_SHORT).show()
                    updateStatus()
                    return@registerForActivityResult
                }
                // W10-flash: разрешение получено — движок стартует; красим
                // кнопку сразу, не дожидаясь broadcast от сервиса.
                applyPunkState(true)
                ServiceManager.start(this, Mode.VPN)
            } else {
                Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }

    /** D4fix/3: отложенная перерисовка баннера в конце минутного окна. */
    private var bannerWindowRunnable: Runnable? = null

    private val logsRegister = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
        ::handleLogsFileResult
    )

    /**
     * D-5/4 (план §6 п.3): SAF-выбор .json для импорта профиля сети из
     * диалога новой сети. Диалог остаётся открытым до успеха/отказа,
     * как и при ручном именовании.
     */
    private val profileImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importProfileForCurrentNetwork(uri)
        }

    /** Диалог именования, из которого запущен импорт (закрывается при успехе). */
    private var namingDialogRef: AlertDialog? = null

    private fun handleLogsFileResult(result: ActivityResult) {
        if (result.resultCode != RESULT_OK) return
        val data = result.data ?: return
        val uri = data.data
        val path = data.getStringExtra(FileActivity.EXTRA_PATH)
        val file = if (path == null) null else File(path)
        if (uri == null && file == null) return

        lifecycleScope.launch(Dispatchers.IO) {
            val logs = collectLogs()
            if (logs == null) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, R.string.logs_failed, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                val outputStream = when {
                    uri != null -> contentResolver.openOutputStream(uri)
                    file != null -> file.outputStream()
                    else -> null
                }
                if (outputStream == null) {
                    Log.e(TAG, "Failed to open output stream")
                } else {
                    outputStream.use { stream ->
                        stream.write(logs.toByteArray())
                    }
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Failed to save logs", exception)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.d(TAG, "Received intent: ${intent?.action}")

            if (intent == null) {
                Log.w(TAG, "Received null intent")
                return
            }

            val senderOrd = intent.getIntExtra(SENDER, -1)
            val sender = Sender.entries.getOrNull(senderOrd)
            if (sender == null) {
                Log.w(TAG, "Received intent with unknown sender: $senderOrd")
                return
            }

            when (val action = intent.action) {
                STARTED_BROADCAST,
                STOPPED_BROADCAST -> updateStatus()

                FAILED_BROADCAST -> {
                    Toast.makeText(
                        context,
                        getString(R.string.failed_to_start, sender.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                    updateStatus()
                }

                else -> Log.w(TAG, "Unknown action: $action")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupToolbar()
        // W12: заголовок главного окна — «BBDPI - REINFORCED» (одними
        // заглавными, единая высота букв); надпись лаунчера не менялась.
        supportActionBar?.title = getString(R.string.main_title)

        historyUtils = HistoryUtils(this)

        val intentFilter = IntentFilter().apply {
            addAction(STARTED_BROADCAST)
            addAction(STOPPED_BROADCAST)
            addAction(FAILED_BROADCAST)
        }

        @SuppressLint("UnspecifiedRegisterReceiverFlag")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, intentFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, intentFilter)
        }

        binding.statusButtonCard.setOnClickListener {
            binding.statusButtonCard.isClickable = false

            val (status, _) = appStatus
            when (status) {
                AppStatus.Halted -> start()
                AppStatus.Running -> stop()
            }

            binding.statusButtonCard.postDelayed({
                binding.statusButtonCard.isClickable = true
            }, 1000)
        }

        binding.statusButtonCard.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                binding.statusButtonCard.strokeWidth = 10
                binding.statusButtonCard.strokeColor = android.graphics.Color.argb(100, 0, 0, 0)
            } else {
                binding.statusButtonCard.strokeWidth = 0
            }
        }

        binding.settingsButton.setOnClickListener {
            if (TestService.isRunning) {
                Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (appStatus.first == AppStatus.Running) {
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val intent = Intent(this, SettingsActivity::class.java)
            startActivity(intent)
        }

        binding.modesButton.setOnClickListener {
            // D-5/1 (план v7.3 §3): «Режимы» вместо «Редактор» — единая точка
            // входа в раздел подбора (хаб). «Редактор командной строки»
            // доступен из хаба и из настроек, как и прежде.
            startActivity(Intent(this, ModesActivity::class.java))
        }

        binding.testProxyButton.setOnClickListener {
            // W5 (п.4): кнопка «Автоподбор» — прогон пака 30 → лучшая →
            // включение VPN. Ручной режим (свой список, конкретная
            // стратегия) остаётся на экране подбора — долгий тап
            if (TestService.isRunning || DiagnosticsService.isRunning) {
                Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AutopilotManager.runFullCycle(this)
        }

        binding.testProxyButton.setOnLongClickListener {
            // W5: ручной режим подбора — свой список / конкретная стратегия
            startActivity(Intent(this, TestActivity::class.java))
            true
        }

        binding.domainListsButton.setOnClickListener {
            val intent = Intent(this, TestSettingsActivity::class.java)
            intent.putExtra("open_fragment", "domain_lists")
            startActivity(intent)
        }

        binding.strategyButton.setOnClickListener {
            showStrategyPicker()
        }

        if (!PermissionUtils.hasNotificationPermission(this)) {
            PermissionUtils.requestNotificationPermission(this, 1)
        } else {
            requestBatteryOptimization()
        }

        migrateDefaults()
        migrateFakeSni()
        migratePackCodes()
        migrateWhitelistOnly()

        // W1: баннер «Идёт тестирование» на главном экране (п.3) —
        // общий признак любого теста (диагностика X2 / прогон пака)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DiagnosticsService.state.collect { updateTestBanner() }
                }
                launch {
                    TestService.state.collect {
                        updateTestBanner()
                        // D4fix/2: скан завершился — могла появиться карточка
                        // «обновить профиль?» (показывается и в живом окне)
                        updateProfilePrompt()
                    }
                }
                launch {
                    // D4fix/4: баннер событий пассивного монитора трафика
                    // (DROP/STALL); молчание = всё в порядке (баннер скрыт)
                    TrafficMonitor.state.collect { updateHealthBanner() }
                }
            }
        }

        // D-4/2 (план §6): диалог подтверждения скан-бюджета (порог 1500
        // соединений/час) — показывается и в главном окне (баннер теста)
        ScanBudget.observeDialog(this)

        // A (план 2027-01-01 §1.3): клик по иконке лончера имеет приоритет
        // над auto_connect и «дожатием» W5 — запускает (остановленный
        // движок) или перезапускает (работающий) движок с учётом режима и
        // VPN-разрешения; активная фоновая задача движок не трогает (тост).
        // Поворот/пересоздание Activity (savedInstanceState != null) и
        // не-лончерные интенты обрабатываются прежней цепочкой.
        val handledByLauncherClick =
            savedInstanceState == null && LauncherClick.isLauncherIntent(intent)
        if (handledByLauncherClick) {
            handleLauncherClick()
        } else if (!TestService.isRunning && getPreferences().getBoolean("auto_connect", false) &&
            appStatus.first != AppStatus.Running) {
            this.start()
        } else if (getPreferences().getBoolean(AutopilotManager.KEY_PENDING_CONNECT, false)) {
            // W5 (п.4): автоподбор закончился, но согласие на VPN не было
            // выдано — показываем системный диалог и дожимаем подключение
            getPreferences().edit { putBoolean(AutopilotManager.KEY_PENDING_CONNECT, false) }
            if (appStatus.first != AppStatus.Running) this.start()
        }

        // D2: тихий автоподбор стратегии из встроенного пака при запуске.
        // Небольшая задержка — дать ServiceManager.refresh восстановить статус.
        // A: после лончерного запуска/перезапуска движка автоподбор не
        // планируем вовсе — исключаем гонку «автоподбор стартует
        // одновременно с запуском движка» (maybeRunStartup и сам выходит
        // при живом движке, гейт закрывает окно старта).
        if (!launcherEngineHandled) {
            lifecycleScope.launch {
                kotlinx.coroutines.delay(1200)
                try {
                    AutopilotManager.maybeRunStartup(this@MainActivity)
                } catch (e: Exception) {
                    Log.e(TAG, "Autopilot startup failed", e)
                }
            }
        }

        // P15/D4fix/5: тап по баннеру здоровья — пассивная медиана скорости
        // (тот же диалог, что и у пункта меню «Проверить здоровье сети»)
        binding.healthBannerCard.setOnClickListener { showTrafficHealth() }

        // D4fix/2: карточка «обновить профиль сети?» — кнопки Да/Нет.
        // «Да» — перезаписать профиль (победитель скана / ручной выбор);
        // «Нет» — профиль остаётся прежним, карточка исчезает.
        binding.profilePromptYes.setOnClickListener { confirmProfilePrompt() }
        binding.profilePromptNo.setOnClickListener { declineProfilePrompt() }

        // D-2 (§3.3): тап по строке статуса/профиля — экран «Профили сетей»
        binding.statusText.setOnClickListener {
            startActivity(Intent(this, NetworkProfilesActivity::class.java))
        }

        // D-2 (§3.4): самопроверка записи в filesDir при старте приложения
        // (mkdir + write + delete); при неудаче — тост с причиной,
        // результат печатается строкой окружения в X2-отчёте.
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = StorageSelfCheck.run(this@MainActivity)
            if (!ok) {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.main_filesdir_check_failed, StorageSelfCheck.lastError(this@MainActivity)),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }

        ShortcutUtils.update(this)
    }

    /**
     * A (план 2027-01-01 §1.3): возврат в существующую задачу с лончера
     * (launchMode="singleTask" доставляет интент сюда, не создавая второй
     * экземпляр). Лончерный интент — тот же выбор, что при холодном старте
     * (handleLauncherClick); не-лончерные (уведомление, возврат из
     * TestActivity, QS-настройки) движок не трогают — только setIntent.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!LauncherClick.isLauncherIntent(intent)) return
        // Статус мог протухнуть, пока окно было в фоне, — обновляем ДО
        // решения о запуске/перезапуске (isEngineActive смотрит сессию
        // менеджера и осиротевший native-процесс)
        ServiceManager.refresh(this)
        handleLauncherClick()
        updateStatus()
        updateTestBanner()
        updateProfilePrompt()
    }

    /**
     * A (план 2027-01-01 §1.3): идёт фоновая задача — тест (TestService),
     * диагностика X2 (DiagnosticsService) или генерация (GeneratorService).
     */
    private fun backgroundTaskRunning(): Boolean =
        TestService.isRunning || DiagnosticsService.isRunning || GeneratorService.isSessionActive

    /**
     * A (план 2027-01-01 §1.3): клик по иконке лончера. Фоновая задача —
     * движок не трогаем (тост main_launcher_task_running; приложение уже
     * открыто/поднято). Работающий движок — перезапуск (ServiceManager
     * .restart, режим из prefs; для VPN без действующего разрешения —
     * перезапуск пропускается, как в applyStrategy). Остановленный —
     * запуск через существующий start() (режим + разрешение VPN +
     * оптимистичная отрисовка панк-кнопки); флаг «дожатия» W5
     * (KEY_PENDING_CONNECT) снимается — запуск идёт по лончеру.
     */
    private fun handleLauncherClick() {
        when (LauncherClick.resolveLauncherAction(backgroundTaskRunning(), engineActiveNow())) {
            LauncherClick.Action.SHOW_TASK_TOAST ->
                Toast.makeText(this, R.string.main_launcher_task_running, Toast.LENGTH_SHORT).show()

            LauncherClick.Action.RESTART -> {
                val mode = getPreferences().mode()
                // Разрешение VPN для работающего VPN-движка обычно уже есть;
                // без него перезапуск не выполняем (как в applyStrategy)
                if (mode == Mode.VPN && VpnService.prepare(this) != null) return
                ServiceManager.restart(this, mode)
                Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
                launcherEngineHandled = true
            }

            LauncherClick.Action.START -> {
                // Запуск идёт по лончеру — «дожатие» W5 больше не нужно,
                // иначе на следующем onCreate возможен повторный start()
                getPreferences().edit {
                    putBoolean(AutopilotManager.KEY_PENDING_CONNECT, false)
                }
                start()
                launcherEngineHandled = true
            }
        }
    }

    /**
     * A (план 2027-01-01 §1.3): движок активен прямо сейчас — статус окна
     * или сессия менеджера (ServiceManager.refresh уже выполнен в onCreate
     * ДО этого вызова; в onNewIntent — перед handleLauncherClick),
     * включая тест/диагностику и осиротевший native-процесс.
     */
    private fun engineActiveNow(): Boolean =
        appStatus.first == AppStatus.Running || ServiceManager.isEngineActive(this)

    /** D-2 (§3.2): колбэки Wi-Fi для обновления идентификатора/строки профиля. */
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            onWifiChanged()
        }

        override fun onLost(network: Network) {
            onWifiChanged()
        }

        private fun onWifiChanged() {
            runOnUiThread {
                try {
                    val currentKey = NetworkProfiles.currentNetworkId(this@MainActivity)?.key
                        ?: NetworkProfiles.DEFAULT_SSID
                    if (currentKey != NetworkProfiles.lastRecordedKey(this@MainActivity)) {
                        NetworkProfiles.recordCurrentNetwork(this@MainActivity)
                    }
                    updateStatus()
                } catch (e: Exception) {
                    Log.w(TAG, "Wi-Fi change handling failed", e)
                }
            }
        }
    }

    private fun registerWifiNetworkCallback() {
        try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            manager.registerNetworkCallback(request, wifiCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register Wi-Fi network callback", e)
        }
    }

    private fun unregisterWifiNetworkCallback() {
        try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            manager.unregisterNetworkCallback(wifiCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister Wi-Fi network callback", e)
        }
    }

    override fun onStart() {
        super.onStart()
        registerWifiNetworkCallback()
    }

    override fun onStop() {
        super.onStop()
        unregisterWifiNetworkCallback()
    }

    override fun onResume() {
        super.onResume()
        ServiceManager.refresh(this)
        updateStatus()
        updateStrategyButton()
        updateTestBanner()
        updateHealthBanner()
        updateProfilePrompt()
        maybeOfferNetworkNaming()
    }

    /**
     * D-2 (§3.1): раз на сеть — предложение назвать сеть-отпечаток.
     * Сеть определена без геолокации, профиля ещё нет и имя не задано:
     * одно диалоговое окно (сетям, которым отказали/отложили — больше не
     * предлагаем; имя можно задать позже на экране «Профили сетей»).
     *
     * D-5/4 (план §6 п.3): кнопки — слева «Импортировать» (открывает
     * SAF-выбор .json; диалог остаётся открытым), в центре «Не сейчас»,
     * справа Ok. «Импортировать» → строгая сверка отпечатка (Q10):
     * в файле ищется ТОЛЬКО профиль, чей key совпадает с ключом текущей
     * сети; совпал → (конфликт-диалог Q9, если профиль уже есть) →
     * запись → «Профиль сети успешно загружен» и закрытие диалога;
     * НЕ совпал → «Отпечатки сетей не совпадают. Создайте профиль заново.»
     */
    private fun maybeOfferNetworkNaming() {
        try {
            val net = NetworkProfiles.currentNetworkId(this) ?: return
            if (net.method != NetworkProfiles.METHOD_FINGERPRINT) return
            if (NetworkProfiles.hasProfile(this, net.key)) return
            if (!NetworkProfiles.networkName(this, net.key).isNullOrBlank()) return
            val prefs = getPreferences()
            val offered = prefs.getStringSet(NET_NAMING_OFFERED, emptySet()) ?: emptySet()
            if (net.key in offered) return
            prefs.edit { putStringSet(NET_NAMING_OFFERED, offered + net.key) }

            val input = EditText(this).apply {
                hint = getString(R.string.np_name_hint)
                setSingleLine()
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
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.np_name_offer_title)
                .setMessage(R.string.np_name_offer_message)
                .setView(wrap)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isNotBlank()) {
                        NetworkProfiles.setNetworkName(this@MainActivity, net.key, name)
                        updateStatus()
                    }
                }
                .setNeutralButton(R.string.np_later, null)
                .setNegativeButton(R.string.np_import_button, null)
                .create()
            // D-5/4: «Импортировать» НЕ закрывает диалог — после SAF-выбора
            // пользователь возвращается к именованию (успех закрывает сам).
            dialog.setOnShowListener {
                namingDialogRef = dialog
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                    try {
                        profileImportLauncher.launch(arrayOf("application/json"))
                    } catch (e: Exception) {
                        Log.w(TAG, "Profile import picker failed", e)
                    }
                }
            }
            dialog.setOnDismissListener { if (namingDialogRef === dialog) namingDialogRef = null }
            dialog.show()
        } catch (e: Exception) {
            Log.w(TAG, "Network naming offer failed", e)
        }
    }

    /**
     * D-5/4 (план §6 п.3): результат SAF-выбора — чтение файла, поиск
     * профиля текущей сети (строгая сверка Q10) и запись с сообщениями
     * плана (np_import_success / np_import_mismatch).
     */
    private fun importProfileForCurrentNetwork(uri: Uri) {
        try {
            val payloads = SettingsUtils.readSettings(this, uri)?.profiles.orEmpty()
            if (payloads.isEmpty()) {
                Toast.makeText(this, R.string.np_import_empty, Toast.LENGTH_SHORT).show()
                return
            }
            when (val match = ProfilesTransfer.findForCurrentNetwork(this, payloads)) {
                is ProfilesTransfer.CurrentNetworkMatch.Matched -> {
                    ProfilesTransfer.importCurrent(this, match) {
                        Toast.makeText(
                            this, R.string.np_import_success, Toast.LENGTH_LONG).show()
                        // План §6 п.3: после записи — закрыть диалог именования
                        namingDialogRef?.dismiss()
                        namingDialogRef = null
                        updateStatus()
                    }
                }
                ProfilesTransfer.CurrentNetworkMatch.Mismatch -> {
                    AlertDialog.Builder(this)
                        .setMessage(R.string.np_import_mismatch)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
                ProfilesTransfer.CurrentNetworkMatch.NoProfiles -> {
                    Toast.makeText(this, R.string.np_import_empty, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Network profile import failed", e)
        }
    }

    /**
     * W1/п.3: баннер «Идёт тестирование» — общий признак «идёт тест»
     * на главном экране: диагностика X2 (DiagnosticsService) или прогон
     * пака (TestService, в т.ч. автоподбор). В покое скрыт.
     */
    private fun updateTestBanner() {
        val diag = DiagnosticsService.state.value
        val test = TestService.state.value
        when {
            diag.isRunning -> {
                binding.testBannerCard.visibility = View.VISIBLE
                binding.testBannerStage.text = diag.progressText(this)
                bindBannerProgress(
                    diag.kind == DiagnosticsService.Kind.FULLPACK && diag.runsTotal > 0,
                    diag.runsTotal,
                    diag.runsDone,
                )
            }
            test.isRunning -> {
                binding.testBannerCard.visibility = View.VISIBLE
                val total = test.strategies.size
                binding.testBannerStage.text = getString(R.string.test_process, test.currentStrategy, total)
                bindBannerProgress(total > 0, total, test.strategies.count { it.isCompleted })
            }
            else -> binding.testBannerCard.visibility = View.GONE
        }
    }

    private fun bindBannerProgress(determinate: Boolean, max: Int, value: Int) {
        binding.testBannerProgress.isIndeterminate = !determinate
        if (determinate) {
            binding.testBannerProgress.max = max
            binding.testBannerProgress.setProgressCompat(value, true)
        }
    }

    /**
     * D4fix/5 (решение пользователя 2026-12-19): пункт меню «Проверить
     * здоровье сети» и тап по баннеру здоровья — ПАССИВНОЕ измерение
     * входящей скорости [TrafficMonitor]: медиана за последние 10
     * активных минут потока (та же метрика, что у тихой сводки шторки;
     * окно живёт независимо от границ порций сводки) + текущая скорость
     * rolling10. Прежняя проверка доступности доменов
     * (NetworkHealth.run) удалена: она отправляла пакеты в сеть
     * (potential ТСПУ-маяк) и мерила не то, что чувствует пользователь.
     * Данных меньше активной минуты ([TrafficMonitor.FLOW_MEDIAN_MIN_S]) —
     * подсказка; монитор не работает — объяснение, что он живёт вместе
     * с движком.
     */
    private fun showTrafficHealth() {
        val traffic = TrafficMonitor.state.value
        val flow = DateUtils.formatElapsedTime(traffic.flowWindowSeconds.toLong())
        val message = when {
            !traffic.monitoring -> getString(R.string.health_speed_no_engine)
            traffic.flowWindowSeconds < TrafficMonitor.FLOW_MEDIAN_MIN_S ->
                getString(R.string.health_speed_flow_partial, flow) +
                    "\n\n" + getString(R.string.health_speed_progress_hint)
            else ->
                getString(R.string.health_speed_flow, flow) +
                    "\n" + getString(R.string.health_speed_median, traffic.flowMedianKbps) +
                    "\n" + getString(R.string.health_speed_current, traffic.currentKbps)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_check_health)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * P15/D4fix/4: баннер главного окна. Решение пользователя
     * 2026-12-18: уведомления должны быть видны НА ГЛАВНОМ ОКНЕ, а не
     * только в свёрнутой шторке. Авто-RTT-проба удалена (D4fix/4);
     * баннер показывает события пассивного монитора трафика
     * ([TrafficMonitor]): DROP — устойчивое падение скорости
     * относительно базы, STALL — остановка трафика при живом спросе
     * (нейтральная формулировка: пауза видео пассивно неотличима от
     * блокировки). Баннер живёт [TrafficMonitor.EVENT_BANNER_MS] и
     * исчезает сам; в [TrafficMonitor] максимум 1 событие на эпизод
     * потока. Ниже приоритетом — короткое уведомление P15 «профиль
     * применён». Молчание — баннер скрыт.
     */
    private fun updateHealthBanner() {
        val traffic = TrafficMonitor.state.value
        val engineRunning = appStatus.first == AppStatus.Running
        val notice = NetworkProfiles.freshNotice(this)
        val eventFresh = engineRunning && traffic.event != TrafficMonitor.Event.NONE &&
            System.currentTimeMillis() - traffic.eventAt <= TrafficMonitor.EVENT_BANNER_MS

        when {
            eventFresh && traffic.event == TrafficMonitor.Event.DROP -> {
                binding.healthBannerCard.visibility = View.VISIBLE
                binding.healthBannerText.text = getString(
                    R.string.traffic_banner_drop,
                    traffic.eventWasKbps, traffic.eventNowKbps,
                )
            }
            eventFresh && traffic.event == TrafficMonitor.Event.STALL -> {
                binding.healthBannerCard.visibility = View.VISIBLE
                binding.healthBannerText.text = getString(R.string.traffic_banner_stall)
            }
            notice != null -> {
                binding.healthBannerCard.visibility = View.VISIBLE
                binding.healthBannerText.text = getString(R.string.np_banner_applied, notice)
            }
            else -> binding.healthBannerCard.visibility = View.GONE
        }

        // D4fix/4: баннер-событие исчезает сам по истечении 30 с
        bannerWindowRunnable?.let { binding.healthBannerCard.removeCallbacks(it) }
        if (eventFresh) {
            val rerun = Runnable { updateHealthBanner() }
            bannerWindowRunnable = rerun
            val remaining = traffic.eventAt + TrafficMonitor.EVENT_BANNER_MS + 500 -
                System.currentTimeMillis()
            if (remaining > 0) binding.healthBannerCard.postDelayed(rerun, remaining)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(receiver)
        bannerWindowRunnable?.let { binding.healthBannerCard.removeCallbacks(it) }
        bannerWindowRunnable = null
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 1) {
            requestBatteryOptimization()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_check_health -> {
                // D4fix/5: пассивная медиана скорости вместо пробы доменов
                showTrafficHealth()
                true
            }

            R.id.action_save_logs -> {
                val intent = Intent(this, FileActivity::class.java)
                intent.putExtra(FileActivity.EXTRA_MODE, FileActivity.MODE_CREATE)
                intent.putExtra(FileActivity.EXTRA_TYPE, FileActivity.TYPE_LOGS)
                logsRegister.launch(intent)
                true
            }

            R.id.action_close_app -> {
                TestService.stop()
                lifecycleScope.launch {
                    try {
                        TestService.awaitStopped()
                        ServiceManager.waitStop()
                    } catch (exception: Exception) {
                        Log.e(TAG, "Failed to stop service before closing", exception)
                        return@launch
                    }
                    finishAffinity()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    exitProcess(0)
                }
                true
            }

            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun start() {
        if (TestService.isRunning) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        when (getPreferences().mode()) {
            Mode.VPN -> {
                val intentPrepare = VpnService.prepare(this)
                if (intentPrepare != null) {
                    vpnRegister.launch(intentPrepare)
                } else {
                    // W10-flash: оптимистичная отрисовка — вспышка и зелёный
                    // арт в тот же кадр, что и нажатие; broadcast от сервиса
                    // лишь подтвердит уже показанное состояние. Если движок
                    // не запустится, FAILED_BROADCAST вернёт красную гамму
                    // (applyPunkState сам отанимирует откат).
                    applyPunkState(true)
                    ServiceManager.start(this, Mode.VPN)
                }
            }

            Mode.Proxy -> {
                applyPunkState(true)
                ServiceManager.start(this, Mode.Proxy)
            }
        }
    }

    private fun stop() {
        // W10-flash: см. комментарий в start() — отклик мгновенный,
        // без ожидания остановки движка.
        applyPunkState(false)
        ServiceManager.stop()
    }

    private fun updateStatus() {
        val (status, _) = appStatus

        Log.i(TAG, "Updating status: $status")

        val preferences = getPreferences()
        val (ip, port) = preferences.getProxyIpAndPort()

        binding.proxyAddress.text = getString(R.string.proxy_address, ip, port)

        // W10 (п.6): панк-тема главного окна — красная гамма, когда движок
        // остановлен, зелёная — когда запущен; сама кнопка (два слоя
        // панк-артов) переключается кроссфейдом с вспышкой и пульсом
        applyPunkState(status == AppStatus.Running)

        // W12: единая подпись без уточнения режима; D-2 (§3.3): при
        // запущенном движке — «Подключено - профиль X» / «Подключено -
        // профиль не создан»; тап по строке — «Профили сетей».
        binding.statusText.text = when (status) {
            AppStatus.Running -> NetworkProfiles.mainWindowLine(this)
            else -> getString(R.string.status_disconnected)
        }

        // P15: при старте движка профиль мог примениться — обновить баннер
        updateHealthBanner()
    }

    /** Цвет из палитры панк-темы (см. values/colors.xml, блок W10). */
    private fun punkColor(id: Int): Int = ContextCompat.getColor(this, id)

    /**
     * W10 (п.6): перекраска главного окна по состоянию движка.
     * Выключено — красная гамма (#171112 фон, #FBACBC элементы),
     * включено — зелёная (#002009 фон, #8CD09F элементы), текст белый
     * (цвета пользователя). Окно красится мгновенно, панк-кнопка —
     * с анимацией (см. swapPunk); первая отрисовка — без анимации.
     * W10-flash: вызывается и оптимистично, прямо из обработчика
     * нажатия (см. start/stop), чтобы вспышка не ждала сервис.
     * W10-flash2: повтор уже показанного состояния (broadcast после
     * оптимистичной отрисовки) не трогает панк-кнопку вовсе.
     */
    private fun applyPunkState(running: Boolean) {
        val firstDraw = punkRunningShown == null
        val animate = !firstDraw && punkRunningShown != running
        punkRunningShown = running

        val bg = punkColor(if (running) R.color.punk_on_bg else R.color.punk_off_bg)
        val accent = punkColor(if (running) R.color.punk_on_accent else R.color.punk_off_accent)
        val text = punkColor(if (running) R.color.punk_on_text else R.color.punk_off_text)
        val card = punkColor(if (running) R.color.punk_on_card else R.color.punk_off_card)

        binding.root.setBackgroundColor(bg)
        findViewById<MaterialToolbar>(R.id.toolbar).let { toolbar ->
            toolbar.setBackgroundColor(bg)
            toolbar.setTitleTextColor(text)
            toolbar.overflowIcon?.mutate()?.setTint(text)
        }
        window.statusBarColor = bg
        window.navigationBarColor = bg
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        binding.statusText.setTextColor(text)
        binding.proxyAddress.setTextColor(punkColor(R.color.punk_text_soft))
        binding.strategyButton.setCardBackgroundColor(card)
        binding.strategyButtonName.setTextColor(text)
        binding.strategyButtonText.setTextColor(text)

        listOf(
            binding.modesButton,
            binding.settingsButton,
            binding.testProxyButton,
            binding.domainListsButton,
        ).forEach { tintPunkCard(it, card, accent, text) }

        binding.statusButtonCard.contentDescription =
            getString(if (running) R.string.vpn_disconnect else R.string.vpn_connect)
        swapPunk(running, animate, firstDraw)
    }

    /**
     * W10: перекраска нижней карточки (фон + иконка + подпись). Дети
     * в разметке без id — обходим один уровень вложенности; структура
     * card > LinearLayout > (ImageView, TextView) одинакова в обоих layout.
     */
    private fun tintPunkCard(card: MaterialCardView, bg: Int, accent: Int, text: Int) {
        card.setCardBackgroundColor(bg)
        for (i in 0 until card.childCount) {
            val group = card.getChildAt(i)
            if (group !is ViewGroup) continue
            for (j in 0 until group.childCount) {
                when (val child = group.getChildAt(j)) {
                    is ImageView -> child.setColorFilter(accent)
                    is TextView -> child.setTextColor(text)
                }
            }
        }
    }

    /**
     * W10 (п.6): смена панк-иконки. W10-flash: арт переключается
     * мгновенно под белой вспышкой (пик альфы 0.9, спад ~170 мс) —
     * «эффект фотоспышки»; scale-pulse сокращён до ~220 мс суммарно.
     * Только view.animate() — без внешних ресурсов и без утечек
     * (аниматоры привязаны к view и отменяются перед стартом).
     * W10-flash2: повтор уже показанного состояния (STARTED/STOPPED
     * broadcast после оптимистичной отрисовки) — ранний выход БЕЗ
     * cancel(): раньше подтверждение обрывало вспышку на пике, и при
     * быстром старте движка она исчезала за несколько кадров («вспышки
     * нет»), а в паре с ripple читалась как вторая слабая вспышка.
     */
    private fun swapPunk(running: Boolean, animate: Boolean, firstDraw: Boolean) {
        val on = binding.punkIconOn
        val off = binding.punkIconOff
        val flash = binding.punkFlash

        if (!animate && !firstDraw) return

        on.animate().cancel()
        off.animate().cancel()
        flash.animate().cancel()
        binding.statusButtonCard.animate().cancel()

        if (firstDraw) {
            // Первая отрисовка окна — мгновенно, без анимаций.
            on.alpha = if (running) 1f else 0f
            off.alpha = if (running) 0f else 1f
            flash.alpha = 0f
            binding.statusButtonCard.scaleX = 1f
            binding.statusButtonCard.scaleY = 1f
            return
        }

        val incoming = if (running) on else off
        val outgoing = if (running) off else on

        incoming.animate().cancel()
        outgoing.animate().cancel()
        flash.animate().cancel()
        binding.statusButtonCard.animate().cancel()

        // Мгновенная смена арта — белый пик вспышки прикрывает «склейку»,
        // поэтому переключение состояния читается в тот же кадр.
        incoming.alpha = 1f
        outgoing.alpha = 0f
        flash.alpha = 0.9f
        flash.animate()
            .alpha(0f)
            .setDuration(170)
            .setInterpolator(DecelerateInterpolator())
            .start()

        binding.statusButtonCard.animate()
            .scaleX(0.88f).scaleY(0.88f)
            .setDuration(90)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                binding.statusButtonCard.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(130)
                    .setInterpolator(OvershootInterpolator(1.6f))
                    .start()
            }
            .start()
    }

    private fun updateStrategyButton() {
        val useCmdSettings = getPreferences().getCmdEnable()

        if (!useCmdSettings) {
            binding.cmdButtonsRow.visibility = View.GONE
            binding.strategyButton.visibility = View.GONE
            return
        }

        binding.cmdButtonsRow.visibility = View.VISIBLE

        val pinned = historyUtils.getPinnedHistory()
        val currentCmdArgs = getPreferences().getCmdArgs()

        val matched = pinned.find { it.text == currentCmdArgs }
        val name = matched?.name?.takeIf { it.isNotBlank() }

        if (name != null) {
            binding.strategyButtonName.text = name
            binding.strategyButtonName.visibility = View.VISIBLE
            binding.strategyButtonText.maxLines = 1
        } else {
            binding.strategyButtonName.visibility = View.GONE
            binding.strategyButtonText.maxLines = 2
        }

        // D-3: единая метка активной стратегии (StrategyDisplay) —
        // «Стандартный список: №N» / код A1..C10 старого пака / «Свой
        // список: …». Та же метка, что в настройках и профиле сети.
        binding.strategyButtonText.text = StrategyDisplay
            .labelFor(this, currentCmdArgs, testSni())
            .ifBlank { getString(R.string.main_strategy_picker) }
        binding.strategyButton.visibility = View.VISIBLE
    }

    /** SNI автотеста — нужен для сопоставления строк пака с {sni}. */
    private fun testSni(): String =
        getPreferences().getStringNotNull("byedpi_proxytest_sni", "ya.ru")

    private fun showStrategyPicker() {
        val pinned = historyUtils.getPinnedHistory()

        if (pinned.isEmpty()) {
            Toast.makeText(this, R.string.main_strategy_no_pinned, Toast.LENGTH_SHORT).show()
            return
        }

        val adapter = object : ArrayAdapter<Command>(
            this,
            R.layout.item_main_strategy,
            pinned
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: layoutInflater.inflate(
                    R.layout.item_main_strategy,
                    parent,
                    false
                )

                val command = getItem(position)!!

                val nameView = view.findViewById<TextView>(R.id.strategyName)
                val textView = view.findViewById<TextView>(R.id.strategyText)
                val dividerView = view.findViewById<View>(R.id.strategyDivider)

                val name = command.name?.takeIf { it.isNotBlank() }

                if (name != null) {
                    nameView.visibility = View.VISIBLE
                    nameView.text = name
                    textView.maxLines = 2
                } else {
                    nameView.visibility = View.GONE
                    textView.maxLines = 3
                }

                // U2: стратегии пака — только коды A1..C10, не сырая строка
                textView.text = StrategyCodes.displayFor(command.text, testSni())
                dividerView.visibility = if (position == count - 1) View.GONE else View.VISIBLE

                return view
            }
        }

        val listView = ListView(this).apply {
            divider = null
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
            this.adapter = adapter
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.main_strategy_picker))
            .setView(listView)
            .setNegativeButton(getString(android.R.string.cancel), null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            applyStrategy(pinned[position].text)
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun applyStrategy(commandText: String) {
        // D4fix/1: строка принадлежит сети, в которой пользователь выбрал её,
        // — при смене Wi-Fi профиль новой сети её заменит, в этой сети она
        // не затрагивается ни профилем, ни ротацией
        val ownerKey = NetworkProfiles.currentNetworkKey(this)
        getPreferences().edit {
            putString("byedpi_cmd_args", commandText)
            putString(NetworkProfiles.KEY_ARGS_OWNER_NET, ownerKey)
        }

        updateStrategyButton()

        // D4fix/2 (решение пользователя): ручной выбор стратегии в сети,
        // у которой есть профиль, — карточка в ГЛАВНОМ ОКНЕ «стратегия
        // профиля сети изменена: обновить настройки профиля?»
        if (NetworkProfiles.hasProfile(this, ownerKey)) {
            ProfilePrompts.offer(
                this,
                ProfilePrompts.Pending(
                    kind = ProfilePrompts.KIND_MANUAL,
                    netKey = ownerKey,
                    netName = NetworkProfiles.displayName(this, ownerKey),
                    strategyLabel = StrategyCodes.displayFor(commandText, testSni()),
                    createdAt = System.currentTimeMillis(),
                    command = commandText,
                ),
            )
        }
        updateProfilePrompt()

        if (appStatus.first == AppStatus.Running) {
            val mode = getPreferences().mode()
            if (mode == Mode.VPN && VpnService.prepare(this) != null) {
                return
            }

            ServiceManager.restart(this, mode)
            Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * D4fix/2: карточка «обновить профиль сети?» в главном окне —
     * появляется при запросе ([ProfilePrompts.pendingFor] текущей сети)
     * и исчезает после ответа или смене сети. Читается при каждом
     * обновлении состояния окна (resumed/скан/ручной выбор).
     */
    private fun updateProfilePrompt() {
        val netKey = NetworkProfiles.currentNetworkKey(this)
        val pending = ProfilePrompts.pendingFor(this, netKey)
        if (pending == null) {
            binding.profilePromptCard.visibility = View.GONE
            return
        }
        binding.profilePromptText.text = when (pending.kind) {
            ProfilePrompts.KIND_RESCAN -> getString(
                R.string.profile_prompt_rescan, pending.strategyLabel, pending.netName,
            )
            else -> getString(
                R.string.profile_prompt_manual, pending.netName, pending.strategyLabel,
            )
        }
        binding.profilePromptCard.visibility = View.VISIBLE
    }

    /** D4fix/2: «Да» — перезаписать профиль подтверждённым результатом. */
    private fun confirmProfilePrompt() {
        val netKey = NetworkProfiles.currentNetworkKey(this)
        val pending = ProfilePrompts.pendingFor(this, netKey) ?: return
        ProfilePrompts.confirm(this, pending)
        Toast.makeText(this, R.string.profile_prompt_updated, Toast.LENGTH_SHORT).show()
        updateProfilePrompt()
        updateStrategyButton()
        // RTT-база победителя (D-4 §4.2) — пробой на ВРЕМЕННОМ движке,
        // только пока основной движок полностью выключен (D-5/1fix: гейт
        // внутри runBaselineProbe — при работающем/стартующем движке проба
        // не запускается, база остаётся прежней, движок не затрагивается)
        lifecycleScope.launch {
            try {
                NetworkProfiles.updateRttBaseline(
                    this@MainActivity, NetworkHealth.runBaselineProbe(this@MainActivity),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Baseline probe after confirmation failed", e)
            }
        }
    }

    /** D4fix/2: «Нет» — профиль остаётся прежним, карточка исчезает. */
    private fun declineProfilePrompt() {
        ProfilePrompts.clear(this)
        updateProfilePrompt()
    }

    private fun requestBatteryOptimization() {
        val preferences = getPreferences()
        val alreadyRequested = preferences.getBoolean(BATTERY_OPTIMIZATION_REQUESTED, false)

        if (!alreadyRequested && !PermissionUtils.isBatteryOptimizationDisabled(this)) {
            PermissionUtils.requestBatteryOptimization(this)
            preferences.edit { putBoolean(BATTERY_OPTIMIZATION_REQUESTED, true) }
        }
    }

    /**
     * U3: дефолты свежей установки (принцип D1/D4 — существующие
     * установки не трогаем). Признак существующей установки — флаг
     * миграции SNI (D4): он пишется при первом запуске уже работавшей
     * версии. Нет флага — свежая установка: применяем белый список
     * (YouTube + YouTube Music) и автоподключение при открытии.
     * Явно заданные пользователем значения не перезаписываются.
     */
    private fun migrateDefaults() {
        val preferences = getPreferences()
        if (preferences.getBoolean("defaults_v3_applied", false)) return

        val isFreshInstall = !preferences.getBoolean("byedpi_sni_migrated_v1", false)
        if (isFreshInstall) {
            if (!preferences.contains("applist_type") && !preferences.contains("selected_apps")) {
                preferences.edit {
                    putString("applist_type", "whitelist")
                    putStringSet(
                        "selected_apps",
                        setOf(
                            "com.google.android.youtube",
                            "com.google.android.apps.youtube.music"
                        )
                    )
                }
            }
            if (!preferences.contains("auto_connect")) {
                preferences.edit { putBoolean("auto_connect", true) }
            }
        }
        preferences.edit { putBoolean("defaults_v3_applied", true) }
    }

    /**
     * D4: замена дефолтного SNI автотеста/фейков с google.com на ya.ru
     * (см. patches_D1_D2_spec.md §4: ya.ru дал 3 прохода из 6 на youtubei,
     * google.com — 0 из 2; цена замены нулевая, SNI белый для ядра).
     * Явно изменённое пользователем значение (не null и не google.com) не трогаем.
     */
    private fun migrateFakeSni() {
        val preferences = getPreferences()
        if (preferences.getBoolean("byedpi_sni_migrated_v1", false)) return

        val current = preferences.getString("byedpi_proxytest_sni", null)
        if (current == null || current == "google.com") {
            preferences.edit { putString("byedpi_proxytest_sni", "ya.ru") }
        }
        val uiSni = preferences.getString("byedpi_fake_sni", null)
        if (uiSni == null || uiSni == "www.iana.org") {
            preferences.edit { putString("byedpi_fake_sni", "ya.ru") }
        }
        preferences.edit { putBoolean("byedpi_sni_migrated_v1", true) }
    }

    /**
     * W6 (п.9): режим приложения — ТОЛЬКО белый список. У существующих
     * установок не-whitelist переводится в whitelist С СОХРАНЕНИЕМ
     * выбранных приложений (решение пользователя), кроме приложений
     * из запрет-листа — они снимаются автоматически. Свежие установки
     * получают whitelist через migrateDefaults (U3).
     */
    private fun migrateWhitelistOnly() {
        val preferences = getPreferences()
        if (preferences.getBoolean("whitelist_only_migrated_v1", false)) return

        if (preferences.getStringNotNull("applist_type", "") != "whitelist") {
            preferences.edit { putString("applist_type", "whitelist") }
            Log.i(TAG, "Whitelist-only migration: applist_type -> whitelist")
        }

        val selected = preferences.getSelectedApps().toSet()
        if (selected.isNotEmpty()) {
            val forbidden = ForbiddenPackages.filterForbidden(this, selected)
            if (forbidden.isNotEmpty()) {
                preferences.edit { putStringSet("selected_apps", selected - forbidden) }
                Log.i(TAG, "Whitelist-only migration removed forbidden apps: $forbidden")
            }
        }
        preferences.edit { putBoolean("whitelist_only_migrated_v1", true) }
    }

    /**
     * W2/п.11: разовая миграция legacy-истории — записи, совпавшие с
     * паком улучшенным матчером (обратная замена {sni} только в -n),
     * нормализуются к канонической строке пака и дальше показываются
     * кодом; несопоставимые (свои строки пользователя) остаются как есть.
     */
    private fun migratePackCodes() {
        val preferences = getPreferences()
        if (preferences.getBoolean("byedpi_cmd_codes_migrated_v1", false)) return
        try {
            val sni = preferences.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
            val rewritten = HistoryUtils(this).migratePackCodes(sni)
            if (rewritten > 0) {
                Log.i(TAG, "Pack codes migration rewrote $rewritten history entries")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Pack codes migration failed", e)
        }
        preferences.edit { putBoolean("byedpi_cmd_codes_migrated_v1", true) }
    }
}
