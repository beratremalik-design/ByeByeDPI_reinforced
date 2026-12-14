package io.github.romanvht.byedpi.data

/**
 * D-3: коды двух паков.
 *
 * СТАНДАРТНЫЙ ПАК S ([DefaultStrategyPack], 22 стратегии) — коды «№N»:
 * 0 → «№1», 21 → «№22». По нему идут автоподбор, ротация и отображение
 * активной стратегии («Стандартный список: №N»).
 *
 * ПРЕЖНИЙ ПАК 30 ([LegacyStrategyPack]) — коды A1..C10: 0 → A1 … 9 → A10,
 * 10 → B1 … 19 → B10, 20 → C1 … 29 → C10. Используется только «Диагностикой»
 * (выбор стратегии) и разрешением кодов в СТАРЫХ профилях сетей.
 *
 * Код сам по себе ничего не сообщает о параметрах: последовательность
 * аргументов не показывается ни в одном месте UI, отчётов и уведомлений
 * (в самом APK строки паков закодированы — см. DefaultStrategyPack /
 * LegacyStrategyPack, U2b).
 *
 * Пользовательские (введённые вручную) строки кодов не получают и
 * показываются как есть — это осознанный ввод самого пользователя.
 */
object StrategyCodes {

    // ---------- стандартный пак S: коды «№N» ----------

    /** Индекс (0-based) в стандартном паке → код «№N». Отрицательный индекс → "?". */
    fun codeFor(index: Int): String {
        if (index < 0) return "?"
        return "№${index + 1}"
    }

    /** Код «№N» → индекс стандартного пака; неизвестный код → null. */
    fun indexOrNull(code: String): Int? {
        val trimmed = code.trim()
        if (!trimmed.startsWith("№")) return null
        val number = trimmed.removePrefix("№").toIntOrNull() ?: return null
        if (number !in 1..DefaultStrategyPack.PACK.size) return null
        return number - 1
    }

    /**
     * Индекс строки стандартного пака для строки аргументов — точное
     * совпадение, затем совпадение с восстановленным {sni} ТОЛЬКО в
     * аргументе -n (см. [displayFor]).
     */
    fun indexForCommand(command: String, sni: String? = null): Int? {
        var index = DefaultStrategyPack.PACK.indexOf(command)
        if (index < 0 && !sni.isNullOrBlank()) {
            index = DefaultStrategyPack.PACK.indexOf(
                command.replace("-n \"$sni\"", "-n {sni}")
            )
        }
        return if (index >= 0) index else null
    }

    /**
     * Разрешение КОДА профиля/истории в строку аргументов: сначала код
     * стандартного пака («№N»), затем код прежнего пака 30 (A1..C10 —
     * старые профили сетей продолжают работать до пересканирования).
     * null — код не распознан ни одним паком.
     */
    fun resolvePackCommand(code: String): String? {
        indexOrNull(code)?.let { return DefaultStrategyPack.PACK.getOrNull(it) }
        legacyIndexOrNull(code)?.let { return LegacyStrategyPack.PACK.getOrNull(it) }
        return null
    }

    // ---------- прежний пак 30 (диагностика): коды A1..C10 ----------

    /** Индекс (0-based) в паке 30 → код A1..C10. Отрицательный индекс → "?". */
    fun legacyCodeFor(index: Int): String {
        if (index < 0) return "?"
        val letter = 'A' + index / 10
        val number = index % 10 + 1
        return "$letter$number"
    }

    /** Код A1..C10 → индекс пака 30; неизвестный код → null. */
    fun legacyIndexOrNull(code: String): Int? {
        val trimmed = code.trim().uppercase()
        if (trimmed.length !in 2..3) return null
        val letter = trimmed[0]
        if (letter !in 'A'..'Z') return null
        val number = trimmed.substring(1).toIntOrNull() ?: return null
        if (number !in 1..10) return null
        val index = (letter - 'A') * 10 + number - 1
        return if (index < LegacyStrategyPack.PACK.size) index else null
    }

    /** Индекс строки пака 30 для строки аргументов (см. [indexForCommand]). */
    fun legacyIndexForCommand(command: String, sni: String? = null): Int? {
        var index = LegacyStrategyPack.PACK.indexOf(command)
        if (index < 0 && !sni.isNullOrBlank()) {
            index = LegacyStrategyPack.PACK.indexOf(
                command.replace("-n \"$sni\"", "-n {sni}")
            )
        }
        return if (index >= 0) index else null
    }

    // ---------- отображение строк аргументов ----------

    /**
     * Отображаемое имя для строки аргументов: код стандартного пака («№N»),
     * если строка совпадает с его стратегией; затем код прежнего пака
     * (A1..C10), если совпадает с ним (строки старых профилей/подборов);
     * иначе строка возвращается как есть.
     *
     * U5: сначала ищем точное совпадение, и только затем — совпадение
     * с восстановленным {sni}. Обратная замена — только в аргументе -n
     * («якорь -n \"...\"»), НЕ глобально (W2: глобальная замена портила
     * стратегии с жёстким SNI в -H:\"...\").
     *
     * @param sni значение SNI, которое автотест/диагностика подставляли
     * вместо {sni}: перед поиском плейсхолдер восстанавливается, иначе
     * стратегии с {sni} не совпадут.
     */
    fun displayFor(command: String, sni: String? = null): String {
        val index = indexForCommand(command, sni)
        if (index != null) return codeFor(index)
        val legacy = legacyIndexForCommand(command, sni)
        if (legacy != null) return legacyCodeFor(legacy)
        return command
    }
}
