package io.github.romanvht.byedpi.utility

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.DefaultStrategyPack
import io.github.romanvht.byedpi.data.StrategyCodes
import io.github.romanvht.byedpi.data.StrategyResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P15 (план развития v7.1 §2.1): профили сетей.
 *
 * Знание о сети хранится ПРИ СЕТИ: сети несравнимы (Спирмен ≈ 0 между
 * сетями, 02.12), правила ТСПУ меняются per-узел и per-день — база
 * автоподбора обязана жить при сети.
 *
 * Хранение: filesDir/network_profiles.json — ключ профиля = SSID Wi-Fi
 * (или [DEFAULT_SSID] — профиль «по умолчанию» для сетей, где SSID
 * недоступен: нет геолокации/разрешения, скрытая сеть). Профиль =
 * стратегия (код A1..C10 или своя строка), пул ротации, тумблеры
 * (Рандомизация, Джиттер ядра, DoH + эндпоинт, DNS приложения),
 * дата/баллы последнего автоподбора, threshold_avg.
 *
 * Запись: по завершении автоподбора пака ([AutopilotManager.onPackTestCompleted])
 * результат автоматически сохраняется в профиль текущей сети; повторный
 * подбор перезаписывает. Одиночный X2-эталон — контроль здоровья, НЕ
 * подбор: профиль не пишет (данные §4 плана — протокол эксперимента).
 *
 * Чтение: на старте движка ([AutopilotManager.beforeEngineStart]) — профиль
 * текущего SSID (или дефолт, если SSID недоступен) подставляет сохранённую
 * стратегию и тумблеры. Приоритеты (правило W4/спека §2.1):
 * 1) «своя» стратегия пользователя — НЕ заменяется ни профилем, ни ротацией;
 * 2) профиль сети — приоритет над ротацией (W-R7: профиль — единственный
 *    источник рабочего пака); при применённом профиле ротация пропускается;
 * 3) ротация W4 — прежнее поведение (сетей без профиля это не касается).
 *
 * Android 9+ отдаёт SSID только при ACCESS_FINE_LOCATION и включённой
 * геолокации — permission добавлен в манифест, runtime-запрос живёт в
 * [io.github.romanvht.byedpi.activities.NetworkProfilesActivity]; без него
 * работает fallback: профиль «по умолчанию» + ручной выбор в UI.
 *
 * Пак 30 / эталонный X2 / applicationId / версия не трогаются: профили
 * пишут и читают только обычные пользовательские prefs (byedpi_cmd_args
 * и тумблеры), диагностические прогоны идут мимо профилей (эталонные).
 */
object NetworkProfiles {
    private const val TAG = "NetworkProfiles"
    private const val FILE_NAME = "network_profiles.json"

    /** Маркер «стратегия применена профилем сети» (аналог KEY_APPLIED ротации). */
    const val KEY_APPLIED = "byedpi_profile_applied_args"

    /** Момент последнего применения профиля (epoch ms) — баннер в главном окне. */
    const val KEY_NOTICE_AT = "byedpi_profile_notice_at"
    const val KEY_NOTICE_SSID = "byedpi_profile_notice_ssid"

    /** Сколько секунд показывать баннер «Профиль сети применён». */
    const val NOTICE_TTL_MS = 8_000L

    /** Ключ профиля «по умолчанию» — SSID недоступен (нет геолокации). */
    const val DEFAULT_SSID = ""

    /**
     * Порог «профиль устарел» (P16): проба 4 доменов пересчитывается к
     * шкале 27 и сравнивается с threshold_avg − 1 (план §2.2).
     */
    const val STALE_MARGIN = 1.0

    data class Profile(
        /** Код пака (A1..C10) или своя строка пользователя. */
        val strategy: String = "",
        /** true — в [strategy] своя строка пользователя, не код пака. */
        val strategy_custom: Boolean = false,
        /** Пул ротации W4 на момент записи — коды пака. */
        val pool: List<String> = emptyList(),
        val chaos: Boolean = false,
        val kernel_jitter: Boolean = false,
        val doh: Boolean = false,
        val doh_endpoint: String = DnsOverHttps.ENDPOINT_DEFAULT,
        val dns: String = "1.1.1.1",
        /** ISO-дата последнего автоподбора (yyyy-MM-dd'T'HH:mm). */
        val last_autotune: String = "",
        /** Средний балл последнего автоподбора (шкала чек-листа, напр. 25.63). */
        val last_avg: Double = 0.0,
        /** Проходы youtubei последнего автоподбора, «N/M». */
        val last_youtubei: String = "",
        /** Баллы последнего автоподбора: код → балл. */
        val scores_by_strategy: Map<String, Int> = emptyMap(),
        /** Порог P16 «профиль устарел»: last_avg − 0.5. */
        val threshold_avg: Double = 0.0,
        /** ISO-дата последней записи профиля (любой источник). */
        val saved_at: String = "",
    )

    private val gson = Gson()
    private val mapType = object : TypeToken<MutableMap<String, Profile>>() {}.type

    // ---------------- SSID ----------------

    fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Текущий SSID (без кавычек) или null — недоступен (нет разрешения,
     * выключена геолокация, сеть скрыта). Падений не бросает.
     */
    fun currentSsid(context: Context): String? {
        if (!hasLocationPermission(context)) return null
        return try {
            @Suppress("DEPRECATION")
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val raw = wifi?.connectionInfo?.ssid ?: return null
            val cleaned = raw.trim().removeSurrounding("\"")
            if (cleaned.isEmpty() || cleaned == "<unknown ssid>" ||
                cleaned.startsWith("<") || cleaned == "0x"
            ) null else cleaned
        } catch (e: Exception) {
            Log.w(TAG, "SSID unavailable", e)
            null
        }
    }

    // ---------------- хранение ----------------

    fun loadAll(context: Context): MutableMap<String, Profile> {
        return try {
            AtomicFile(File(context.filesDir, FILE_NAME)).openRead().bufferedReader().use {
                gson.fromJson<MutableMap<String, Profile>>(it.readText(), mapType)
            } ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun saveAll(context: Context, profiles: Map<String, Profile>) {
        try {
            val file = AtomicFile(File(context.filesDir, FILE_NAME))
            val out = file.startWrite()
            try {
                out.write(gson.toJson(profiles).toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save network profiles", e)
        }
    }

    /** Имя профиля для UI: SSID или «профиль по умолчанию». */
    fun displayName(context: Context, ssid: String): String =
        if (ssid == DEFAULT_SSID) context.getString(R.string.np_default_profile) else ssid

    /**
     * Краткое описание текущего состояния для строки настроек
     * («Профили сетей»): сеть + профиль, если есть.
     */
    fun describeCurrent(context: Context): String {
        val ssid = currentSsid(context)
        val profiles = loadAll(context)
        val key = ssid ?: DEFAULT_SSID
        val profile = profiles[key]
        val network = ssid?.let { context.getString(R.string.np_current_network, it) }
            ?: context.getString(R.string.np_current_network_unknown)
        return if (profile != null && profile.strategy.isNotBlank()) {
            val whenSaved = profile.last_autotune.ifBlank { profile.saved_at }
            context.getString(
                R.string.np_settings_summary_with, network,
                profile.strategy, whenSaved,
            )
        } else {
            context.getString(R.string.np_settings_summary_without, network)
        }
    }

    // ---------------- запись ----------------

    /**
     * Снимок ТЕКУЩИХ настроек в профиль (кнопка «Перезаписать из текущих
     * настроек» / «Сохранить текущие настройки как профиль»). Стратегия
     * пака сохраняется кодом, своя строка — дословно (осознанный ввод,
     * U2). Метаданные автоподбора (дата/баллы) сохраняются прежние.
     */
    fun overwriteFromCurrent(context: Context, ssid: String) {
        val prefs = context.getPreferences()
        val profiles = loadAll(context)
        val keep = profiles[ssid]
        val cmd = prefs.getCmdArgs()
        val packIndex = StrategyCodes.indexForCommand(
            cmd, prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru"),
        )
        val now = nowIso()
        val pool = keep?.pool ?: emptyList()
        val state = AutopilotManager.getState(prefs)
        val poolFromState = AutopilotManager.rotationPool(state)
            .map { StrategyCodes.codeFor(it) }
        profiles[ssid] = Profile(
            strategy = packIndex?.let { StrategyCodes.codeFor(it) } ?: cmd,
            strategy_custom = packIndex == null,
            pool = if (packIndex != null && poolFromState.isNotEmpty()) poolFromState else pool,
            chaos = StrategyChaos.isEnabled(prefs),
            kernel_jitter = StrategyChaos.isKernelEnabled(prefs),
            doh = DnsOverHttps.isEnabled(prefs),
            doh_endpoint = DnsOverHttps.endpoint(prefs),
            dns = prefs.getStringNotNull("dns_ip", "1.1.1.1"),
            last_autotune = keep?.last_autotune ?: "",
            last_avg = keep?.last_avg ?: 0.0,
            last_youtubei = keep?.last_youtubei ?: "",
            scores_by_strategy = keep?.scores_by_strategy ?: emptyMap(),
            threshold_avg = keep?.threshold_avg ?: 0.0,
            saved_at = now,
        )
        saveAll(context, profiles)
        Log.i(TAG, "Profile overwritten from current settings: ssid='${displayName(context, ssid)}'")
    }

    /**
     * Запись профиля по завершении автоподбора пака (результат
     * сохраняется при сети; повторный подбор перезаписывает).
     *
     * @param bestIndex индекс лучшей стратегии пака (выбор сделан,
     * unresolved-прогоны профиль не пишут — прежний профиль остаётся)
     * @param poolIndices пул ротации W4 (индексы пака)
     * @param scores баллы всех стратегий последнего прогона
     * @param youtubeiPasses/Attempts проходы youtubei суммарно по прогону
     */
    fun writeFromAutotune(
        context: Context,
        bestIndex: Int,
        poolIndices: List<Int>,
        scores: List<Int>,
        youtubeiPasses: Int,
        youtubeiAttempts: Int,
    ) {
        if (bestIndex < 0 || bestIndex >= DefaultStrategyPack.PACK.size) return
        val prefs = context.getPreferences()
        val ssid = currentSsid(context) ?: DEFAULT_SSID
        val profiles = loadAll(context)
        val validScores = scores.filter { it >= 0 }
        val avg = if (validScores.isEmpty()) 0.0
        else Math.round(validScores.average() * 100.0) / 100.0
        val now = nowIso()
        val existing = profiles[ssid]
        profiles[ssid] = Profile(
            strategy = StrategyCodes.codeFor(bestIndex),
            strategy_custom = false,
            pool = poolIndices.map { StrategyCodes.codeFor(it) },
            chaos = StrategyChaos.isEnabled(prefs),
            kernel_jitter = StrategyChaos.isKernelEnabled(prefs),
            doh = DnsOverHttps.isEnabled(prefs),
            doh_endpoint = DnsOverHttps.endpoint(prefs),
            dns = prefs.getStringNotNull("dns_ip", "1.1.1.1"),
            last_autotune = now,
            last_avg = avg,
            last_youtubei = "$youtubeiPasses/$youtubeiAttempts",
            scores_by_strategy = scores.withIndex()
                .filter { it.value >= 0 }
                .associate { StrategyCodes.codeFor(it.index) to it.value },
            threshold_avg = if (avg > 0) Math.max(0.0, avg - 0.5) else 0.0,
            saved_at = now,
        )
        saveAll(context, profiles)
        Log.i(TAG, "Autotune profile saved: ssid='${displayName(context, ssid)}', " +
            "strategy=${StrategyCodes.codeFor(bestIndex)}, avg=$avg")
    }

    fun delete(context: Context, ssid: String) {
        val profiles = loadAll(context)
        if (profiles.remove(ssid) != null) {
            saveAll(context, profiles)
            Log.i(TAG, "Profile deleted: ssid='$ssid'")
        }
    }

    /**
     * D-2 (план v7.2 §1.1): запись профиля по завершении прогона по СВОЕМУ
     * списку стратегий. Победившая СТРОКА пользователя сохраняется дословно
     * (strategy_custom = true), пул — временные ключи c1..cN строк (в D-3
     * заменяются на U-коды), баллы — c1..cN. Повторный прогон перезаписывает.
     *
     * @param results результаты прогона (строки в [StrategyResult.command])
     * @param scores баллы строк (−1 — не тестировалась)
     * @param bestRow индекс лучшей строки (>0 — вызов только при найденном
     *   кандидате; прогон без кандидата пишет снимок —
     *   [writeSnapshotFromCurrent])
     */
    fun writeFromUserRun(
        context: Context,
        results: List<StrategyResult>,
        scores: List<Int>,
        bestRow: Int,
        youtubeiPasses: Int,
        youtubeiAttempts: Int,
    ) {
        val winningCommand = results.getOrNull(bestRow)?.command ?: return
        if (winningCommand.isBlank()) return
        val prefs = context.getPreferences()
        val ssid = currentSsid(context) ?: DEFAULT_SSID
        val profiles = loadAll(context)
        val validScores = scores.filter { it >= 0 }
        val avg = if (validScores.isEmpty()) 0.0
        else Math.round(validScores.average() * 100.0) / 100.0
        val now = nowIso()
        val poolThreshold = validScores.maxOrNull()?.minus(1)
        profiles[ssid] = Profile(
            strategy = winningCommand,
            strategy_custom = true,
            pool = scores.indices
                .filter { poolThreshold != null && scores[it] >= poolThreshold }
                .map { "c${it + 1}" },
            chaos = StrategyChaos.isEnabled(prefs),
            kernel_jitter = StrategyChaos.isKernelEnabled(prefs),
            doh = DnsOverHttps.isEnabled(prefs),
            doh_endpoint = DnsOverHttps.endpoint(prefs),
            dns = prefs.getStringNotNull("dns_ip", "1.1.1.1"),
            last_autotune = now,
            last_avg = avg,
            last_youtubei = "$youtubeiPasses/$youtubeiAttempts",
            scores_by_strategy = scores.withIndex()
                .filter { it.value >= 0 }
                .associate { "c${it.index + 1}" to it.value },
            threshold_avg = if (avg > 0) Math.max(0.0, avg - 0.5) else 0.0,
            saved_at = now,
        )
        saveAll(context, profiles)
        Log.i(TAG, "User-run profile saved: ssid='${displayName(context, ssid)}', " +
            "row=${bestRow + 1}, avg=$avg")
    }

    /**
     * D-2 (план v7.2 §3.2): «молчаливых отказов нет» — прогон завершился
     * БЕЗ уверенного кандидата: текущие настройки снимком пишутся в
     * профиль текущей сети (метаданные автоподбора сохраняются прежние,
     * если профиль уже был). Сеть определена — под своим ключом,
     * не определена — под ключом «по умолчанию».
     */
    fun writeSnapshotFromCurrent(context: Context) {
        overwriteFromCurrent(context, currentSsid(context) ?: DEFAULT_SSID)
    }

    // ---------------- применение ----------------

    /**
     * Запись настроек профиля в prefs (стратегия + тумблеры).
     * @return применённая строка аргументов (для маркера/лога) или null.
     */
    private fun applyToPrefs(context: Context, profile: Profile): String? {
        val cmd = profile.resolveCommand()
        if (cmd.isNullOrBlank()) return null
        val prefs = context.getPreferences()
        prefs.edit {
            putString("byedpi_cmd_args", cmd)
            putBoolean(StrategyChaos.KEY_ENABLED, profile.chaos)
            putBoolean(StrategyChaos.KEY_KERNEL_FLAGS, profile.kernel_jitter)
            putBoolean(DnsOverHttps.KEY_ENABLED, profile.doh)
            putString(DnsOverHttps.KEY_ENDPOINT, profile.doh_endpoint)
            putString("dns_ip", profile.dns)
        }
        return cmd
    }

    /** Код → строка пака; своя строка — как есть. */
    private fun Profile.resolveCommand(): String? {
        if (strategy.isBlank()) return null
        if (strategy_custom) return strategy
        val index = StrategyCodes.indexOrNull(strategy) ?: return null
        return DefaultStrategyPack.PACK.getOrNull(index)
    }

    /**
     * Хук рабочего старта движка (вызывается из
     * [AutopilotManager.beforeEngineStart] ДО ротации):
     * профиль текущего SSID (или дефолт) подменяет автоподбор-строку
     * и тумблеры. «Своя» стратегия пользователя и режим без командных
     * настроек — профиль не применяется (false). Применённый профиль
     * вытесняет ротацию на этом старте (W-R7).
     */
    fun applyForEngineStart(context: Context): Boolean {
        val prefs = context.getPreferences()
        if (!prefs.getCmdEnable()) return false
        val current = prefs.getCmdArgs()
        val autopilotApplied = prefs.getStringNotNull(AutopilotManager.KEY_APPLIED, "")
        val profileApplied = prefs.getStringNotNull(KEY_APPLIED, "")
        val ownsCurrent = current == DEFAULT_CMD_ARGS ||
            current == autopilotApplied || current == profileApplied
        // «Своя» стратегия пользователя имеет приоритет над профилем (§2.1)
        if (!ownsCurrent) return false

        val ssid = currentSsid(context)
        val profiles = loadAll(context)
        val key = ssid ?: DEFAULT_SSID
        val profile = profiles[key] ?: return false

        val cmd = applyToPrefs(context, profile) ?: return false
        prefs.edit {
            putString(KEY_APPLIED, cmd)
            putLong(KEY_NOTICE_AT, System.currentTimeMillis())
            putString(KEY_NOTICE_SSID, key)
        }
        Log.i(TAG, "Network profile applied on engine start: " +
            "ssid='${displayName(context, key)}', strategy=${profile.strategy}")
        return true
    }

    /** Ручное «применить сейчас» (радиокнопка списка) — явное согласие пользователя. */
    fun applyNow(context: Context, ssid: String): Boolean {
        val profile = loadAll(context)[ssid] ?: return false
        val cmd = applyToPrefs(context, profile) ?: return false
        val prefs = context.getPreferences()
        prefs.edit {
            putString(KEY_APPLIED, cmd)
            putLong(KEY_NOTICE_AT, System.currentTimeMillis())
            putString(KEY_NOTICE_SSID, ssid)
        }
        Log.i(TAG, "Profile applied manually: ssid='$ssid'")
        return true
    }

    /**
     * Свежий баннер «Сеть X: профиль применён» (P15) — читается
     * главным окном при старте движка; TTL [NOTICE_TTL_MS].
     */
    fun freshNotice(context: Context): String? {
        val prefs = context.getPreferences()
        val at = prefs.getLong(KEY_NOTICE_AT, 0)
        if (at <= 0 || System.currentTimeMillis() - at > NOTICE_TTL_MS) return null
        val ssid = prefs.getStringNotNull(KEY_NOTICE_SSID, DEFAULT_SSID)
        return displayName(context, ssid)
    }

    private fun nowIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT).format(Date())
}
