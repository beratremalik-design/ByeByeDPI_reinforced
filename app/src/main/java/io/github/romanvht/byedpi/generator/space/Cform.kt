package io.github.romanvht.byedpi.generator.space

/**
 * Cform-нотация ядра (parse_cform): одиночный печатный ASCII-символ либо
 * эскейп \xHH, \OOO, \r \n \t \\ \f \b \v \a. Используется для
 * -e/--oob-data (CFORM_CHAR) и внутри -l/--fake-data.
 */
object Cform {

    /** Строгая форма: ОДИН байт в cform-нотации. */
    val SINGLE_CHAR: Regex =
        Regex("^(?:[!-~]|\\\\(?:x[0-9A-Fa-f]{2}|[0-7]{1,3}|[rntfbva]))$")

    private val HEX_ESC = Regex("^x[0-9A-Fa-f]{2}")
    private val OCT_ESC = Regex("^[0-7]{1,3}")

    private val SIMPLE_ESCAPES = mapOf(
        'r' to 13, 'n' to 10, 't' to 9, '\\' to 92,
        'f' to 12, 'b' to 8, 'v' to 11, 'a' to 7,
    )

    /**
     * Декодирование строки в байты по правилам parse_cform ядра.
     *
     * Отличия от «наивного» ожидания (важно для тестов):
     * - неизвестный эскейп копирует '\' БУКВАЛЬНО и НЕ съедает следующий
     *   символ ("\z" -> байты '\','z');
     * - восьмеричное значение заворачивается по модулю 256 ("\777" -> 0xFF),
     *   как %3hho в sscanf ядра.
     */
    fun decode(v: String): ByteArray {
        val out = ArrayList<Byte>(v.length)
        var i = 0
        while (i < v.length) {
            val c = v[i]
            if (c != '\\') {
                out.add((c.code and 0xFF).toByte())
                i += 1
                continue
            }
            i += 1
            if (i >= v.length) break
            val e = v[i]
            val simple = SIMPLE_ESCAPES[e]
            if (simple != null) {
                out.add(simple.toByte())
                i += 1
                continue
            }
            val rest = v.substring(i)
            val hex = HEX_ESC.find(rest)
            if (hex != null) {
                out.add(hex.value.substring(1).toInt(16).toByte())
                i += 3
                continue
            }
            val oct = OCT_ESC.find(rest)
            if (oct != null) {
                out.add((oct.value.toInt(8) and 0xFF).toByte())
                i += oct.value.length
                continue
            }
            // Неизвестный эскейп: '\' копируется буквально (ядро делает так же).
            out.add(92.toByte())
        }
        return out.toByteArray()
    }
}
