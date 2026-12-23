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
     * D-5/4fix2 (тест пользователя 2026-12-23: «при экспорте профиля по
     * умолчанию должно быть указано имя экспортируемой сети… пользователь
     * выбирает один или несколько профилей и сохраняет их под теми же
     * названиями»): имя файла экспорта собирается из ИМЁН ПРОФИЛЕЙ, как их
     * задал пользователь, БЕЗ префиксов bbd_profile_/bbd_profiles_:
     * - один профиль → «Asus-12.json» (имя профиля = имя файла);
     * - несколько/все → имена через «_» в порядке итерации [keys]
     *   (вызывающий код передаёт LinkedHashSet в порядке списка профилей):
     *   «Asus-12_Tp-Link_45.json»; дубликаты имён схлопываются;
     * - имя файла делается совместимым с файловыми системами устройства
     *   и ПК (файл уезжает через Telegram на Windows/macOS): недопустимые
     *   символы «\ / : * ? " < > |» и управляющие (0x00-0x1F, 0x7F)
     *   заменяются на «_», точки/пробелы на концах срезаются, зарезервированные
     *   имена Windows (con, nul, com1…) получают «_» на конце — правила
     *   [sanitizeFileNamePart]. Ключ безымянной сети Android 9–12 вида
     *   «net:шлюз/префикс:dns» превращается в «net_шлюз_префикс_dns» —
     *   читаемость сохраняется, путь не ломается.
     * - кап по БАЙТАМ UTF-8 ([MAX_BASE_BYTES] на базу имени; лимит
     *   ext4/FAT — 255 байт на компонент, кириллица — 2 байта/символ):
     *   не влезающие хвостовые имена отбрасываются ЦЕЛИКОМ (по границе
     *   целого имени), переполнившее первое имя режется по границе
     *   символа ([capUtf8Bytes] — суррогатные пары не рвутся);
     * - ни одного пригодного имени (пустые, безымянные, целиком из
     *   недопустимых символов) → фолбэк «bbd_profiles_<штамп>.json»
     *   (штамп оставляет префикс: файл из одного штампа неопознаваем).
     *
     * Имя — РЕКОМЕНДАЦИЯ по умолчанию: пользователь правит его в диалоге
     * сохранения (FileActivity, extra EXTRA_SUGGESTED_NAME) или
     * при получении в Telegram. Имена пробегаются в порядке [keys];
     * используется и «Поделиться…», и «Сохранить в файл…». Экспорт НАСТРОЕК
     * (SettingsUtils) не тронут — там по-прежнему «bbd_<штамп>.json».
     */
    fun exportFileName(context: Context, keys: Set<String>): String {
        val parts = LinkedHashSet<String>()
        for (key in keys) {
            val part = sanitizeFileNamePart(NetworkProfiles.displayName(context, key))
            // Часть без единого содержательного символа (пустая или из одних
            // подчёркиваний — имя было целиком из недопустимых символов)
            // не попадает в имя файла.
            if (part.isNotEmpty() && part.any { it != '_' }) parts.add(part)
        }
        val base = joinedName(parts.toList())
        if (base != null) return "${reservedNameGuard(base)}.json"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        return "bbd_profiles_$stamp.json"
    }

    /**
     * Лимит БАЗЫ имени файла в байтах UTF-8. Лимит компонента пути у
     * ext4/f2fs — 255 байт; у FAT32/exFAT (SD-карты) — 255 UTF-16 символов,
     * что для кириллицы/CJK даёт те же 255 байт UTF-8. «.json» занимает
     * 5 байт, остальное — запас SAF-провайдеров.
     */
    private const val MAX_BASE_BYTES = 250

    /** UTF-8 длина строки в байтах. */
    private fun utf8Bytes(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /**
     * Собрать базу имени из частей через «_», уложившись в [MAX_BASE_BYTES]
     * байт UTF-8: переполнившие хвостовые части отбрасываются целиком (рез
     * по границе целого имени, не по границе байта/символа); если не
     * влезает даже первая часть — она режется по границе символа
     * ([capUtf8Bytes]). null — ни одной пригодной части.
     */
    private fun joinedName(parts: List<String>): String? {
        var acc = ""
        var accBytes = 0
        for (part in parts) {
            val sepBytes = if (acc.isEmpty()) 0 else 1
            val partBytes = utf8Bytes(part)
            if (accBytes + sepBytes + partBytes <= MAX_BASE_BYTES) {
                if (acc.isNotEmpty()) acc += "_"
                acc += part
                accBytes += sepBytes + partBytes
            } else if (acc.isEmpty()) {
                return capUtf8Bytes(part, MAX_BASE_BYTES).ifEmpty { null }
            } else {
                break
            }
        }
        return acc.ifEmpty { null }
    }

    /**
     * Обрезать строку до [maxBytes] байт UTF-8, не рвя многобайтовые
     * символы (кириллица — 2 байта, эмодзи — 4) и срезая хвост из
     * подчёркиваний/пробелов/точек, оставшийся после реза.
     */
    private fun capUtf8Bytes(s: String, maxBytes: Int): String {
        var bytes = 0
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val codePoint = s.codePointAt(i)
            val size = when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            sb.appendCodePoint(codePoint)
            bytes += size
            i += Character.charCount(codePoint)
        }
        return sb.toString().trimEnd('_', ' ', '.')
    }

    /** Символы, недопустимые в имени файла ХОТЯ БЫ на одной из целевых ФС. */
    private val INVALID_FILE_NAME_CHARS = "\\/:*?\"<>|".toSet()

    /**
     * Зарезервированные имена устройств Windows (регистронезависимо):
     * база «con», «nul», «com1»… даже с расширением «.json» ломает часть
     * Windows-API — файл уезжает на ПК через Telegram. Лечится «_» на конце.
     */
    private val WINDOWS_RESERVED = Regex("(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])$")

    private fun reservedNameGuard(base: String): String =
        if (WINDOWS_RESERVED.matches(base)) "${base}_" else base

    /**
     * Санитизация имени профиля до компонента имени файла. НЕДОПУСТИМЫЕ
     * символы заменяются на «_» (не удаляются: «Домру/5» читается лучше,
     * чем «Домру5»); всё остальное — пробелы, «#», «(…)», кириллица,
     * эмодзи — НЕ трогается: имя задаёт пользователь и ожидает его в
     * имени файла.
     *
     * Замены — объединение запретов целевых ФС: ext4/f2fs («/» и 0x00),
     * FAT32/exFAT (SD-карты) и NTFS/Windows («\ / : * ? " < > |»), плюс
     * управляющие 0x00-0x1F и 0x7F. Точки и пробелы на КОНЦАХ срезаются
     * (Windows считает «name. » битым именем), внутри строки они допустимы.
     */
    private fun sanitizeFileNamePart(raw: String): String {
        val cleaned = buildString(raw.length) {
            for (c in raw) {
                append(if (c in INVALID_FILE_NAME_CHARS || c.code < 0x20 || c.code == 0x7F) '_' else c)
            }
        }
        return cleaned.trim(' ', '.')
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
