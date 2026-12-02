package io.github.romanvht.byedpi.utility

import java.util.Random
import kotlin.math.roundToInt

/**
 * P9: сессионная рандомизация параметров стратегии («chaos», §2 спецификации
 * patches_P9_P10_spec).
 *
 * На каждом старте рабочего движка шаблон стратегии (пак A1..C10 или своя
 * строка) превращается в конкретную строку одним сеансом RNG, посеянным
 * сохраняемым seed (воспроизводимость: два старта с одним seed дают
 * байт-в-байт одинаковые строки):
 *
 *  1. джиттер точек разбиения: каждый числовой offset у -s/-d в разрешённых
 *     группах сдвигается на uniform(-3..+3); clamp положительных позиций в
 *     [1..38], нулевая позиция остаётся 0, отрицательные (от конца пакета,
 *     как -5 в коврике) не джиттерятся;
 *  2. число разбиений лестницы: в группе с >=5 split-токенами удаляется
 *     0–3 токена; первые 4 токена лестницы всегда сохраняются (скелет не
 *     ломается); в группах с <5 токенами количество не меняется;
 *  3. размер фейка: границы -Q m=N:M сдвигаются на ±10% независимо,
 *     clamp итога в [200..700], диапазон не сужается до одного значения
 *     (движковая рандомизация P2 внутри диапазона сохраняется);
 *  4. SNI: в группах, где шаблон содержит -n pool, — случайный выбор из
 *     белого пула; фильтрованные группы с -H:"youtubei.googleapis.com" не
 *     перекрашиваются — их фиксированный -n ya.ru подобран экспериментально
 *     (ya.ru 3/6 > pool 1/4 > google.com 0/2);
 *  5. TTL фейков: -t N → N + uniform(-2..+2), clamp [4..12];
 *  6. -J N → N + uniform(-1..+1), clamp [1..3];
 *  7. (только params.kernelFlags — включается серией P10) вставка флагов
 *     ядра --split-jitter/--fake-ttl-rand/--tlsrec-jitter в разрешённые
 *     группы.
 *
 * Ограничители (обязательные, §2.2 спецификации):
 *  - общий -An (группа с триггером n БЕЗ -H) на вход рандомизатору не
 *    подаётся вовсе: коврик -o1 -r-5+se остаётся байт-в-байт (правило яда);
 *  - число артефактов не растёт: разбиения только удаляются/сдвигаются,
 *    фейки не добавляются, SNI не меняется на незнакомые домены;
 *  - плейсхолдеры приложения {sni}, {list:Имя} не джиттерятся;
 *  - выход валидируется симметричным разбором (parse→serialize→структура);
 *    при ошибке используется шаблон без изменений.
 *
 * Чистая функция без зависимостей от Android — проверяется юнит-тестом.
 */
object StrategyRandomizer {

    /** Белый пул фейк-SNI (§4.2 мастер-промпта). Расширять запрещено. */
    val SNI_POOL: List<String> = listOf(
        "google.com", "ya.ru", "microsoft.com", "huggingface.co",
    )

    /** Домен-фильтр групп, SNI которых не перекрашивается (исключение §2.1.4). */
    private const val YOUTUBEI_HOST = "youtubei.googleapis.com"

    // Границы рандомизации (§2.1 спецификации).
    private const val SPLIT_JITTER = 3        // ±3 байта на точку разбиения
    private const val SPLIT_POS_MIN = 1
    private const val SPLIT_POS_MAX = 38      // база полотна (§7.3 мастер-промпта)
    private const val LADDER_KEEP_FIRST = 4   // первые 4 токена лестницы сохраняются
    private const val LADDER_REMOVE_MAX = 3   // удалить 0–3 токена
    private const val TTL_JITTER = 2          // ±2 к TTL фейков
    private const val TTL_MIN = 4
    private const val TTL_MAX = 12
    private const val J_JITTER = 1            // ±1 к -J
    private const val J_MIN = 1
    private const val J_MAX = 3
    private const val FAKE_SIZE_MIN = 200
    private const val FAKE_SIZE_MAX = 700
    private const val FAKE_SIZE_SHIFT = 0.10  // ±10% границ -Q m=

    /** Флаги ядра P10 — вставляются только в разрешённые группы, никогда в общий -An. */
    private val KERNEL_FLAGS: List<String> = listOf(
        "--split-jitter", "3", "--fake-ttl-rand", "6:10", "--tlsrec-jitter",
    )

    /** Параметры рандомизации. */
    data class Params(val kernelFlags: Boolean = false)

    /** Результат: строка (или шаблон при ошибке), признак изменений, статус валидации. */
    data class Result(
        val strategy: String,
        val changed: Boolean,
        val ok: Boolean,
        val error: String? = null,
    )

    private val OFFSET_RE = Regex("^(-?\\d+)(:\\d+)?(:\\d+)?(\\+[shn][emr]?)?$")
    private val NUMBER_RE = Regex("^\\d+$")
    private val Q_RANGE_RE = Regex("^m=(\\d+):(\\d+)$")

    /**
     * Сессионная рандомизация шаблона. При любой проблеме валидации
     * возвращает шаблон без изменений (ok=false, error — причина).
     */
    fun apply(template: String, seed: Long, params: Params = Params()): Result {
        val tokens = tokenize(template)
            ?: return Result(template, false, false, "некорректные кавычки")
        if (tokens.isEmpty()) return Result(template, false, false, "пустая строка")

        val rng = Random(seed)
        val out = tokens.toMutableList()
        val removed = mutableSetOf<Int>()          // глобальные индексы удалённых токенов
        val insertions = mutableMapOf<Int, MutableList<String>>() // после индекса → токены
        var changed = false

        for (group in splitGroups(tokens)) {
            if (!group.isRandomizable(tokens)) continue

            // §2.1.2: прореживание лестницы (только attached split-токены)
            val ladderRemoved = thinLadder(tokens, group, rng, removed)
            changed = changed || ladderRemoved > 0

            // §2.1.1, 3–6: джиттер значений разрешённых опций
            var i = group.headerLen
            while (i < group.indices.size) {
                val idx = group.indices[i]
                if (idx in removed) { i++; continue }
                val token = tokens[idx]
                val value: String
                val valueIdx: Int
                if (token.length > 2 && token[0] == '-' && token[1] != '-') {
                    value = token.substring(2)
                    valueIdx = idx
                } else if (token.length == 2 && token[0] == '-' &&
                    token[1] in "sdtnQJ" && i + 1 < group.indices.size
                ) {
                    valueIdx = group.indices[i + 1]
                    value = tokens[valueIdx]
                    i++
                } else {
                    i++
                    continue
                }
                val ch = token[1]
                if (value.contains('{') || value.contains('}')) { i++; continue } // плейсхолдеры
                val replacement: String? = when (ch) {
                    's', 'd' -> jitterSplit(value, rng)
                    't' -> jitterNumber(value, rng, TTL_JITTER, TTL_MIN, TTL_MAX)
                    'J' -> jitterNumber(value, rng, J_JITTER, J_MIN, J_MAX)
                    'Q' -> jitterFakeSize(value, rng)
                    'n' -> if (group.youtubeiFiltered(tokens) || value != "pool") null
                           else SNI_POOL[rng.nextInt(SNI_POOL.size)]
                    else -> null
                }
                if (replacement != null && replacement != value) {
                    replaceValue(out, removed, token, idx, valueIdx, value, replacement)
                    changed = true
                }
                i++
            }

            // §2.1.7: флаги ядра P10 — только в разрешённые группы (правило яда)
            if (params.kernelFlags) {
                insertions.getOrPut(group.indices.last()) { mutableListOf() }
                    .addAll(KERNEL_FLAGS)
                changed = true
            }
        }

        val built = build(out, removed, insertions)
        val error = validate(tokens, removed, built)
        if (error != null) return Result(template, false, false, error)
        return Result(built, changed, true)
    }

    // =====================================================================
    //  разбор строки
    // =====================================================================

    /** Токенизация с сохранением кавычек; null при незакрытой кавычке. */
    private fun tokenize(s: String): List<String>? {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in s) {
            if (quote != null) {
                if (c == quote) quote = null
                cur.append(c)
            } else when {
                c == '"' || c == '\'' -> { quote = c; cur.append(c) }
                c.isWhitespace() -> {
                    if (cur.isNotEmpty()) { tokens.add(cur.toString()); cur.clear() }
                }
                else -> cur.append(c)
            }
        }
        if (quote != null) return null
        if (cur.isNotEmpty()) tokens.add(cur.toString())
        return tokens
    }

    /** Группа стратегии: диапазон токенов + заголовок -A (у первой группы его нет). */
    private class Group(
        val indices: List<Int>,
        val headerLen: Int,
        val triggers: Set<Char>?, // null — первая группа (до первого -A)
    )

    private fun splitGroups(tokens: List<String>): List<Group> {
        val groups = mutableListOf<Group>()
        var current = mutableListOf<Int>()
        var headerLen = 0
        var triggers: Set<Char>? = null
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.startsWith("-A")) {
                if (current.isNotEmpty()) {
                    groups.add(Group(current, headerLen, triggers))
                    current = mutableListOf()
                }
                current.add(i)
                i++
                if (t.length == 2 && i < tokens.size) {
                    current.add(i)
                    triggers = triggerSet(tokens[i])
                    i++
                    headerLen = 2
                } else {
                    triggers = triggerSet(t.substring(2))
                    headerLen = 1
                }
            } else {
                current.add(i)
                i++
            }
        }
        if (current.isNotEmpty()) groups.add(Group(current, headerLen, triggers))
        return groups
    }

    private fun triggerSet(s: String): Set<Char> =
        s.split(',').mapNotNull { it.trim().firstOrNull() }.toSet()

    /**
     * Разрешённая группа: фильтрованная (-H) ИЛИ срабатывающая по триггеру
     * t/r/s/c. Общий -An (триггер n без -H) — коврик, не рандомизируется.
     */
    private fun Group.isRandomizable(tokens: List<String>): Boolean {
        val hasH = indices.any { tokens[it].startsWith("-H") }
        return if (triggers == null) hasH
        else hasH || (triggers - 'n' - 'p').isNotEmpty()
    }

    /** Фильтр группы содержит youtubei.googleapis.com (или плейсхолдер списка). */
    private fun Group.youtubeiFiltered(tokens: List<String>): Boolean {
        var i = headerLen
        while (i < indices.size) {
            val t = tokens[indices[i]]
            if (t.startsWith("-H")) {
                val value = if (t.length > 2) t.substring(2)
                else if (i + 1 < indices.size) tokens[indices[i + 1]] else ""
                if (value.contains('{')) return true // {list:…} — содержимое неизвестно
                val domains = value.removePrefix(":")
                    .replace("\"", "").replace("'", "").trim().split(Regex("[\\s,]+"))
                if (domains.any { it.equals(YOUTUBEI_HOST, ignoreCase = true) }) return true
            }
            i++
        }
        return false
    }

    // =====================================================================
    //  преобразования §2.1
    // =====================================================================

    /** Удаление 0–3 split-токенов лестницы; первые 4 всегда сохраняются. */
    private fun thinLadder(
        tokens: List<String>,
        group: Group,
        rng: Random,
        removed: MutableSet<Int>,
    ): Int {
        val splits = mutableListOf<Int>() // локальные позиции в group.indices
        var i = group.headerLen
        while (i < group.indices.size) {
            val t = tokens[group.indices[i]]
            if (t.length > 2 && t[0] == '-' && t[1] != '-' && t[1] in "sd") splits.add(i)
            i++
        }
        if (splits.size < 5) return 0 // в группах с <5 токенами количество не меняется
        val candidates = splits.drop(LADDER_KEEP_FIRST)
        if (candidates.isEmpty()) return 0
        var k = rng.nextInt(LADDER_REMOVE_MAX + 1)
        if (k > candidates.size) k = candidates.size
        val pool = candidates.toMutableList()
        var count = 0
        while (count < k && pool.isNotEmpty()) {
            val pick = pool.removeAt(rng.nextInt(pool.size))
            removed.add(group.indices[pick])
            count++
        }
        return count
    }

    /** Джиттер offset у -s/-d: положительные ±3 в [1..38], 0 и отрицательные — как есть. */
    private fun jitterSplit(value: String, rng: Random): String? {
        val m = OFFSET_RE.matchEntire(value) ?: return null
        val offset = m.groupValues[1].toIntOrNull() ?: return null
        val jittered = if (offset > 0) {
            (offset + rng.nextInt(2 * SPLIT_JITTER + 1) - SPLIT_JITTER)
                .coerceIn(SPLIT_POS_MIN, SPLIT_POS_MAX)
        } else {
            offset
        }
        return "$jittered${m.groupValues[2]}${m.groupValues[3]}${m.groupValues[4]}"
    }

    /** Джиттер числового значения (TTL фейков §2.1.5, -J §2.1.6). */
    private fun jitterNumber(value: String, rng: Random, jitter: Int, min: Int, max: Int): String? {
        if (!NUMBER_RE.matches(value)) return null
        val v = value.toIntOrNull() ?: return null
        return (v + rng.nextInt(2 * jitter + 1) - jitter).coerceIn(min, max).toString()
    }

    /**
     * Границы -Q m=N:M сдвигаются на ±10% независимо, clamp [200..700],
     * диапазон не схлопывается (иначе глохнет рандомизация размера P2).
     */
    private fun jitterFakeSize(value: String, rng: Random): String? {
        val m = Q_RANGE_RE.matchEntire(value) ?: return null
        val n = m.groupValues[1].toIntOrNull() ?: return null
        val mx = m.groupValues[2].toIntOrNull() ?: return null
        val n2 = (n * (1.0 + rng.nextDouble() * 2 * FAKE_SIZE_SHIFT - FAKE_SIZE_SHIFT))
            .roundToInt().coerceIn(FAKE_SIZE_MIN, FAKE_SIZE_MAX)
        val m2 = (mx * (1.0 + rng.nextDouble() * 2 * FAKE_SIZE_SHIFT - FAKE_SIZE_SHIFT))
            .roundToInt().coerceIn(FAKE_SIZE_MIN, FAKE_SIZE_MAX)
        if (m2 <= n2) return null
        return "m=$n2:$m2"
    }

    /** Замена значения: attached — внутри токена, отдельное — в своём токене. */
    private fun replaceValue(
        out: MutableList<String>,
        removed: Set<Int>,
        token: String,
        tokenIdx: Int,
        valueIdx: Int,
        oldValue: String,
        newValue: String,
    ) {
        if (tokenIdx == valueIdx) {
            out[tokenIdx] = token.substring(0, token.length - oldValue.length) + newValue
        } else if (valueIdx !in removed) {
            out[valueIdx] = newValue
        }
    }

    /** Сборка строки: удалённые токены пропускаются, вставки добавляются после своего индекса. */
    private fun build(
        out: List<String>,
        removed: Set<Int>,
        insertions: Map<Int, List<String>>,
    ): String {
        val sb = StringBuilder()
        for (i in out.indices) {
            if (i !in removed && out[i].isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(out[i])
            }
            insertions[i]?.forEach {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(it)
            }
        }
        return sb.toString()
    }

    // =====================================================================
    //  симметричная валидация выхода (§2.2)
    // =====================================================================

    /**
     * Выход обязан полностью разбираться тем же парсером и сохранять
     * структуру шаблона (группы и опции — минус удалённые split-токены).
     * Возвращает null, если всё в порядке, иначе — причину отказа.
     */
    private fun validate(tokens: List<String>, removed: Set<Int>, built: String): String? {
        val outTokens = tokenize(built)
            ?: return "выход: некорректные кавычки"
        if (outTokens.size != tokens.size - removed.size) {
            return "выход: изменилось число токенов"
        }
        val outGroups = splitGroups(outTokens)
        val srcGroups = splitGroups(tokens)
        if (outGroups.size != srcGroups.size) return "выход: изменилось число групп"

        // значения разрешённых опций выхода обязаны разбираться
        val allowedSni = SNI_POOL + listOf("pool", "{sni}")
        for (group in outGroups) {
            var i = group.headerLen
            while (i < group.indices.size) {
                val token = outTokens[group.indices[i]]
                var value: String? = null
                if (token.length > 2 && token[0] == '-' && token[1] != '-') {
                    value = token.substring(2)
                } else if (token.length == 2 && token[0] == '-' &&
                    token[1] in "sdtnQJ" && i + 1 < group.indices.size
                ) {
                    value = outTokens[group.indices[i + 1]]
                    i++
                }
                val ch = if (token.length >= 2 && token[0] == '-' && token[1] != '-') token[1] else null
                if (value != null && ch != null && !value.contains('{')) {
                    when (ch) {
                        's', 'd' -> {
                            val m = OFFSET_RE.matchEntire(value)
                                ?: return "выход: битый offset -$ch $value"
                            val off = m.groupValues[1].toIntOrNull() ?: 0
                            if (off > SPLIT_POS_MAX) {
                                return "выход: offset вне границ -$ch $value"
                            }
                        }
                        't' -> if (!NUMBER_RE.matches(value) ||
                            value.toIntOrNull() !in 1..255) return "выход: битый -t $value"
                        'J' -> if (!NUMBER_RE.matches(value) ||
                            value.toIntOrNull() !in 0..255) return "выход: битый -J $value"
                        'Q' -> if (Q_RANGE_RE.matches(value)) {
                            val n = value.substringAfter('=').substringBefore(':').toIntOrNull() ?: 0
                            val mx = value.substringAfter(':').toIntOrNull() ?: 0
                            if (mx < n) return "выход: инвертированный диапазон -Q $value"
                        } else if (!value.all { it.isLetterOrDigit() || it == '=' || it == ',' || it == ':' }) {
                            return "выход: битый -Q $value"
                        }
                        'n' -> if (!allowedSni.contains(value)) return "выход: чужой SNI -n $value"
                    }
                }
                i++
            }
        }

        // структурная подпись групп: опции шаблона (минус удалённые) == опции выхода
        val srcSignature = signature(tokens, srcGroups, removed)
        val outSignature = signature(outTokens, outGroups, emptySet())
        if (srcSignature != outSignature) return "выход: изменилась структура групп"
        return null
    }

    /** Подпись группы: заголовок + типы токенов опций (значения не сравниваются). */
    private fun signature(
        tokens: List<String>,
        groups: List<Group>,
        removed: Set<Int>,
    ): List<String> {
        val sig = mutableListOf<String>()
        for (group in groups) {
            sig.add(if (group.triggers == null) "G1" else "G:" + group.triggers.sorted().joinToString(""))
            var i = group.headerLen
            var consumedAsValue = false
            while (i < group.indices.size) {
                val idx = group.indices[i]
                val token = tokens[idx]
                if (idx in removed) { i++; continue }
                val isHeader = i < group.headerLen
                if (!isHeader) {
                    if (consumedAsValue) {
                        sig.add("V")
                    } else if (token.startsWith("--")) {
                        sig.add("L")
                    } else if (token.length >= 2 && token[0] == '-' && token[1] != '-') {
                        sig.add("O" + token[1] + if (token.length > 2) "v" else "b")
                    } else {
                        sig.add("A")
                    }
                }
                consumedAsValue = !isHeader && token.length == 2 && token[0] == '-' &&
                    token[1] != '-' && token[1] in "sdtnQJ"
                i++
            }
        }
        return sig
    }
}
