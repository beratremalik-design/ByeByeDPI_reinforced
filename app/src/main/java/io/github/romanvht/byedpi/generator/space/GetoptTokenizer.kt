package io.github.romanvht.byedpi.generator.space

/**
 * getopt-токенизатор (порт эталона getopt_tokens, validate_v2_packs.py).
 *
 * Семантика getopt ядра:
 * - короткие опции с ПРИКРЕПЛЁННЫМ значением (-s1) и кластеризацией булевых
 *   (-Sa1 == -S -a1);
 * - длинные: --opt=value и --opt value; булева длинная опция значение не
 *   потребляет;
 * - пустые токены ("") — артефакт кавычек shellSplit; ядро их игнорирует
 *   (GNU-permutation неопций), здесь пропускаются молча;
 * - '--' — POSIX-терминатор: разбор опций останавливается, хвост игнорируется;
 * - отдельные особые короткие флаги -# (--comment) и -/ (--cache-merge)
 *   валидны в optstring ядра (нюансы_v2.md п. 6).
 *
 * Токенизация Shell-строки выполняется РЕИСПОЛЬЗОВАНИЕМ существующей
 * ArgumentsUtils.shellSplit — дублировать её запрещено (ЖУРНАЛ §7, S1).
 */
object GetoptTokenizer {

    /** Пара «флаг → значение» (null = булев флаг / голый токен). */
    data class FlagValue(val flag: String, val value: String?)

    /**
     * @param tokens результат ArgumentsUtils.shellSplit(cli)
     * @param space пространство параметров (для распознавания BOOL_FLAG)
     */
    fun tokenize(tokens: List<String>, space: ParamSpaceSpec): List<FlagValue> {
        val out = ArrayList<FlagValue>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.isEmpty()) {
                i += 1
                continue
            }
            if (t == "--") break
            if (t.startsWith("--")) {
                val eq = t.indexOf('=')
                if (eq >= 0) {
                    out.add(FlagValue(t.substring(0, eq), t.substring(eq + 1)))
                    i += 1
                } else {
                    val spec = space.byFlag[t]
                    if (spec != null && spec.type == ParamType.BOOL_FLAG) {
                        out.add(FlagValue(t, null))
                        i += 1
                    } else if (i + 1 < tokens.size) {
                        out.add(FlagValue(t, tokens[i + 1]))
                        i += 2
                    } else {
                        out.add(FlagValue(t, null))
                        i += 1
                    }
                }
                continue
            }
            if (t.startsWith("-") && t.length > 1) {
                var j = 1
                var tookNext = false
                while (j < t.length) {
                    val short = "-" + t[j]
                    val spec = space.byFlag[short]
                    if (spec == null) {
                        out.add(FlagValue(short, null))
                        j += 1
                        continue
                    }
                    if (spec.type == ParamType.BOOL_FLAG) {
                        out.add(FlagValue(short, null))
                        j += 1
                        continue
                    }
                    val rest = t.substring(j + 1)
                    if (rest.isNotEmpty()) {
                        out.add(FlagValue(short, rest))
                    } else if (i + 1 < tokens.size) {
                        out.add(FlagValue(short, tokens[i + 1]))
                        tookNext = true
                    } else {
                        out.add(FlagValue(short, null))
                    }
                    break
                }
                i += 1
                if (tookNext) i += 1
                continue
            }
            out.add(FlagValue(t, null))
            i += 1
        }
        return out
    }
}
