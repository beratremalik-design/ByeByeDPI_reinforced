package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AppSettings
import io.github.romanvht.byedpi.data.ProfileExport
import io.github.romanvht.byedpi.data.StrategyCodes
import com.google.gson.Gson
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * D-5/4 (план v7.3 §6): перенос профилей сетей — экспорт/импорт секции
 * `profiles` (цель: переустановка/перенос без повторного сканирования).
 *
 * Экспорт ([exportProfiles]): все профили [NetworkProfiles.Profile] →
 * [ProfileExport] ({key, net_name, …поля профиля}) с маскированием
 * strategy-строк СТАНДАРТНОГО списка (решение пользователя по ОВ-5:
 * «шифровать при экспорте только стратегии из Стандартного списка,
 * остальное оставить как есть»). Коды «№N» и сырые строки, совпадающие
 * со стратегиями пака S, кодируются StrategyMask (префикс «enc1:»);
 * свои строки пользователя, коды прежнего пака 30 (A1..C10 — открытый
 * эталон) и ключи «c1..cN» остаются как есть. Импорт понимает оба
 * формата ([StrategyMask.unmaskOrRaw] — как остальные strategy-строки).
 *
 * Экспорт подмножества ([exportJson] / [exportFileName], D-5/4fix1:
 * тест пользователя 2026-12-23 — «экспортировать свой профиль… сохранить
 * где-нибудь на устройстве или загрузить сразу в Телеграм в избранное»):
 * экран «Профили сетей» получил «Экспортировать профили» (меню, выбор
 * профилей галочками) и кнопку карточки; сохранение — через FileActivity
 * (тот же файловый браузер, что у экспорта настроек), шеринг — ACTION_SEND
 * с файлом из кеша через FileProvider (Telegram «Избранное», почта и
 * любой целевой канал), без сетевых отправок со стороны приложения.
 *
 * Импорт:
 * - из настроек ([importWithConflicts]) и массовый импорт экрана
 *   «Профили сетей» (ОВ-3, решение пользователя: оставить): каждый
 *   НОВЫЙ ключ добавляется сразу; ключ, уже существующий на устройстве,
 *   решается диалогом «Запись уже существует. Перезаписать?»
 *   (Перезаписать / Пропустить) — решение Q9 (диалог по каждому);
 * - из диалога новой сети ([findForCurrentNetwork] + [importCurrent]):
 *   строгая сверка отпечатка (решение Q10) — берётся ТОЛЬКО профиль,
 *   чей key совпадает с ключом текущей сети (SSID на Android 13+ /
 *   «net:шлюз/префикс:dns» на 9–12, [NetworkProfiles.currentNetworkKey]);
 *   чужой профиль не предлагается. Совпало → (конфликт-диалог, если
 *   профиль уже есть) → запись → «Профиль сети успешно загружен».
 *   Файл экспорта профилей D-5/4fix1 читается всеми тремя путями —
 *   формат контейнера общий.
 *
 * Имя сети ([ProfileExport.net_name]) импортируется вместе с профилем:
 * [NetworkProfiles.displayName] подхватывает его, если ручного имени на
 * устройстве нет (риск §10 п.6 — сети без имени).
 */
object ProfilesTransfer {
    private const val TAG = "ProfilesTransfer"

    /** Итоги импорта — для сводного toast. */
    data class ImportCounts(val added: Int, val updated: Int, val skipped: Int)

    // ---------------- экспорт ----------------

    /**
     * Секция `profiles` экспорта; null — профилей нет (галочка секции не
     * показывается, как у остальных пустых секций).
     *
     * D-5/4fix1: экспорт ПОДМНОЖЕСТВА профилей (экран «Профили сетей»,
     * кнопка карточки и меню с выбором) — [keys] = null экспортирует все
     * профили (штатный путь секции настроек), непустое множество — только
     * перечисленные ключи. Маскирование ОВ-5 то же (Стандартный список).
     */
    fun exportProfiles(context: Context, keys: Set<String>? = null): List<ProfileExport>? {
        val profiles = NetworkProfiles.loadAll(context)
        val selected = if (keys == null) profiles else profiles.filterKeys { it in keys }
        if (selected.isEmpty()) return null
        val sni = context.getPreferences().getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        return selected.map { (key, profile) ->
            maskPackStrategy(NetworkProfiles.payloadFor(context, key, profile), sni)
        }
    }

    /**
     * D-5/4fix1: готовый JSON файла экспорта ПРОФИЛЕЙ — тот же контейнер
     * AppSettings, что у экспорта настроек (маркер [SettingsUtils.APP_MARKER],
     * version = versionName), но секция `profiles` в нём — единственная.
     * Все три пути импорта (импорт настроек, массовый импорт экрана
     * «Профили сетей», диалог новой сети Q10) читают такой файл БЕЗ
     * изменений: формат общий, маскирование ОВ-5 сохранено.
     *
     * null — подмножество пусто (нечего экспортировать).
     */
    fun exportJson(context: Context, keys: Set<String>? = null): String? {
        val payloads = exportProfiles(context, keys) ?: return null
        val export = AppSettings(
            app = SettingsUtils.APP_MARKER,
            version = BuildConfig.VERSION_NAME,
            history = null,
            apps = null,
            domainLists = null,
            settings = null,
            // top-level dns_system/fake_sni — информационные метки экспорта
            // НАСТРОЕК; у профиля свои поля dns_system/fake_sni — они едут
            // внутри каждой записи секции profiles.
            dns_system = null,
            fake_sni = null,
            profiles = payloads,
        )
        return Gson().toJson(export)
    }

    /**
     * D-5/4fix1: имя файла экспорта. Один профиль — осмысленное имя с
     * именем сети (Telegram «Избранное» показывает имя файла); несколько
     * или все — bbd_profiles_со_штампом времени (как у экспорта настроек).
     * Имя сети чистится до букв/цифр/дефисов/подчёркиваний (любой алфавит,
     * включая кириллицу) и ограничивается 40 знаками.
     */
    fun exportFileName(context: Context, keys: Set<String>): String {
        if (keys.size == 1) {
            val raw = NetworkProfiles.displayName(context, keys.first())
            val safe = raw
                .replace(Regex("[^\\p{L}\\p{Nd}_-]+"), "_")
                .trim('_', '.')
                .take(40)
            if (safe.isNotBlank()) return "bbd_profile_$safe.json"
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        return "bbd_profiles_$stamp.json"
    }

    /** Папка кеша для файлов, уходящих в шеринг (ACTION_SEND). */
    fun exportCacheDir(context: Context): File {
        val dir = File(context.cacheDir, "export")
        dir.mkdirs()
        return dir
    }

    /**
     * Маскирование strategy-строк профиля: ТОЛЬКО Стандартный список
     * (решение пользователя по ОВ-5). Код «№N» — маскируется; сырая
     * строка, совпадающая со стратегией пака S (с учётом подстановки
     * SNI автотеста в -n), — маскируется; свои строки, коды A1..C10
     * (открытый эталон) и ключи «c1..cN» — как есть.
     */
    private fun maskPackStrategy(payload: ProfileExport, sni: String?): ProfileExport {
        val strategy = payload.strategy?.takeIf { it.isNotBlank() } ?: return payload
        return payload.copy(
            strategy = maskPackValue(strategy, sni),
            pool = payload.pool?.map { maskPackValue(it, sni) },
        )
    }

    private fun maskPackValue(value: String, sni: String?): String {
        if (value.isBlank()) return value
        val isPackS = StrategyCodes.indexOrNull(value) != null ||
            StrategyCodes.indexForCommand(value, sni) != null
        return if (isPackS) StrategyMask.mask(value) ?: value else value
    }

    /**
     * Развернуть маску strategy-строк профиля при импорте (понимает оба
     * формата: «enc1:» и сырые строки — экспорты этой и прежних версий).
     */
    private fun unmaskPayload(payload: ProfileExport): ProfileExport {
        return payload.copy(
            strategy = payload.strategy?.let { StrategyMask.unmaskOrRaw(it) },
            pool = payload.pool?.map { StrategyMask.unmaskOrRaw(it) },
        )
    }

    /**
     * Нормализованные входящие записи (стратегия развернута и не пуста),
     * в порядке следования в файле. Записи без ключа или без стратегии
     * пропускаются (ключ «» — профиль «по умолчанию», валиден).
     */
    private fun resolvedIncoming(payloads: List<ProfileExport>): List<Pair<String, NetworkProfiles.Profile>> {
        return payloads.mapNotNull { payload ->
            val key = payload.key ?: return@mapNotNull null
            val profile = NetworkProfiles.profileFromPayload(unmaskPayload(payload))
            if (profile == null) null else key to profile
        }
    }

    // ---------------- импорт: настройки + массовый (Q9) ----------------

    /**
     * Импорт списка профилей с решением конфликтов (решение Q9): каждый
     * ключ, уже существующий на устройстве, получает диалог «Запись уже
     * существует. Перезаписать?» (Перезаписать / Пропустить); новые ключи
     * добавляются сразу. Диалоги — по одному, последовательно (в порядке
     * файла); запись выполняется после последнего решения.
     *
     * @param onDone вызывается на главном потоке после записи всех решений
     */
    fun importWithConflicts(
        activity: AppCompatActivity,
        payloads: List<ProfileExport>,
        onDone: (ImportCounts) -> Unit,
    ) {
        val incoming = resolvedIncoming(payloads)
        if (incoming.isEmpty()) {
            onDone(ImportCounts(0, 0, 0))
            return
        }

        val existing = NetworkProfiles.loadAll(activity)
        val fresh = incoming.filter { (key, _) -> key !in existing }
        val conflicts = incoming.filter { (key, _) -> key in existing }

        val decisions = LinkedHashMap<String, NetworkProfiles.Profile>()
        fresh.forEach { (key, profile) -> decisions[key] = profile }

        val counts = ImportCounts(
            added = fresh.size,
            updated = 0,
            skipped = 0,
        )

        resolveConflictsOneByOne(activity, conflicts, counts) { finalCounts ->
            decisions.forEach { (key, profile) ->
                NetworkProfiles.putProfile(activity, key, profile)
            }
            onDone(finalCounts)
        }
    }

    /**
     * Цепочка конфликт-диалогов (Q9). Решение «Перезаписать» помечает
     * профиль к записи; «Пропустить» оставляет существующий. Диалоги
     * неотменяемые — ровно два решения, третьего нет (план §6 п.2).
     */
    private fun resolveConflictsOneByOne(
        activity: AppCompatActivity,
        conflicts: List<Pair<String, NetworkProfiles.Profile>>,
        base: ImportCounts,
        onFinished: (ImportCounts) -> Unit,
    ) {
        var updated = base.updated
        var skipped = base.skipped

        fun step(index: Int) {
            if (index >= conflicts.size) {
                onFinished(ImportCounts(base.added, updated, skipped))
                return
            }
            val (key, profile) = conflicts[index]
            val name = NetworkProfiles.displayName(activity, key)
            AlertDialog.Builder(activity)
                .setTitle(name)
                .setMessage(R.string.np_import_conflict)
                .setCancelable(false)
                .setPositiveButton(R.string.np_import_overwrite) { _, _ ->
                    NetworkProfiles.putProfile(activity, key, profile)
                    updated++
                    step(index + 1)
                }
                .setNegativeButton(R.string.np_import_skip) { _, _ ->
                    skipped++
                    step(index + 1)
                }
                .show()
        }

        step(0)
    }

    /**
     * Импорт без диалогов (резервный путь для не-Activity контекста):
     * только НОВЫЕ ключи добавляются, конфликты пропускаются. Штатные
     * пути (настройки/массовый импорт/диалог новой сети) идут через
     * Activity — попадают в [importWithConflicts]/[importCurrent].
     */
    fun importFreshOnly(context: Context, payloads: List<ProfileExport>) {
        val incoming = resolvedIncoming(payloads)
        val existing = NetworkProfiles.loadAll(context)
        incoming.forEach { (key, profile) ->
            if (key !in existing) {
                NetworkProfiles.putProfile(context, key, profile)
            }
        }
    }

    // ---------------- импорт: диалог новой сети (Q10) ----------------

    /** Результат поиска профиля под текущую сеть (строгая сверка Q10). */
    sealed class CurrentNetworkMatch {
        /** Профиль с точным совпадением ключа найден. */
        data class Matched(val payload: ProfileExport) : CurrentNetworkMatch()
        /** В файле есть профили, но ключа текущей сети среди них нет. */
        object Mismatch : CurrentNetworkMatch()
        /** Секции profiles нет или она пуста. */
        object NoProfiles : CurrentNetworkMatch()
    }

    /**
     * Поиск в файле профиля, чей key совпадает с отпечатком ТЕКУЩЕЙ сети
     * ([NetworkProfiles.currentNetworkKey]: SSID на Android 13+ /
     * «net:шлюз/префикс:dns» на 9–12). Чужой профиль не выбирается —
     * строгое решение Q10 (риск §10 п.1: ручная смена DNS на втором
     * устройстве даёт корректный отказ).
     */
    fun findForCurrentNetwork(context: Context, payloads: List<ProfileExport>): CurrentNetworkMatch {
        if (payloads.isEmpty()) return CurrentNetworkMatch.NoProfiles
        val currentKey = NetworkProfiles.currentNetworkKey(context)
        val match = payloads.firstOrNull { it.key == currentKey }
            ?: return CurrentNetworkMatch.Mismatch
        return CurrentNetworkMatch.Matched(match)
    }

    /**
     * Запись найденного профиля в текущую сеть (диалог новой сети).
     * Конфликт (профиль уже есть) решается тем же диалогом Q9; после
     * записи — «Профиль сети успешно загружен» (и при «Пропустить»
     * запись не выполняется — об успешной загрузке речи нет).
     *
     * @return true — профиль записан; false — пропущен/совпадений нет.
     */
    fun importCurrent(
        activity: AppCompatActivity,
        match: CurrentNetworkMatch.Matched,
        onWritten: () -> Unit,
    ): Boolean {
        val key = NetworkProfiles.currentNetworkKey(activity)
        val profile = NetworkProfiles.profileFromPayload(unmaskPayload(match.payload))
        if (profile == null) {
            Log.w(TAG, "Import (current network): payload has no strategy")
            return false
        }

        val existed = NetworkProfiles.loadAll(activity).containsKey(key)
        fun write() {
            NetworkProfiles.putProfile(activity, key, profile)
            onWritten()
        }

        if (!existed) {
            write()
            return true
        }

        AlertDialog.Builder(activity)
            .setTitle(NetworkProfiles.displayName(activity, key))
            .setMessage(R.string.np_import_conflict)
            .setCancelable(false)
            .setPositiveButton(R.string.np_import_overwrite) { _, _ -> write() }
            .setNegativeButton(R.string.np_import_skip, null)
            .show()
        return false
    }

    /** Сводный toast итогов (настройки + массовый импорт). */
    fun summaryToast(activity: AppCompatActivity, counts: ImportCounts) {
        Log.i(TAG, "Profiles import done: +${counts.added}, ~${counts.updated}, skip ${counts.skipped}")
        android.widget.Toast.makeText(
            activity,
            activity.getString(
                R.string.np_import_summary, counts.added, counts.updated, counts.skipped),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
}
