package io.github.romanvht.byedpi.utility

import android.util.Base64

/**
 * W3 (п.5): маскирование strategy-строк при экспорте настроек.
 *
 * Экспорт настроек в JSON ранее содержал стратегии открытым текстом:
 * `byedpi_cmd_args`, `byedpi_autopilot_applied_args` и `text` записей
 * истории. Теперь при экспорте эти значения кодируются (XOR-маска
 * поверх Base64) — «глазами прочитал» экспорт больше не показывает
 * последовательности параметров. Уровень защиты тот же, что у U2b для
 * пака в APK: защита от дешёвого списывания, не от целевого реверса.
 *
 * Константы маски СОБСТВЕННЫЕ, не парные к паку (K1..K4 в
 * gen_pack.py/DefaultStrategyPack): экспорт защищается независимо, а
 * компрометация одного механизма не вскрывает второй.
 *
 * Импорт понимает оба формата: кодированные значения имеют префикс
 * «enc1:», сырые строки (экспорты v1.9.9 и собственные строки
 * пользователя) возвращаются как есть.
 */
object StrategyMask {

    /** Префикс кодированного значения. */
    private const val PREFIX = "enc1:"

    // Собственные константы XOR-маски (не K1..K4 пака).
    private const val M1 = 0x3C6EF372
    private const val M2 = 0x54C1D921
    private const val M3 = 0x19A7B3E5
    private const val M4 = 0x6D2F4A0C

    private fun keyByte(i: Int): Int {
        val a = ((M1 and 0xFFFF) * (i + 31)) and 0xFFFF
        val b = ((M2 and 0xFFFF) * i) and 0xFFFF
        val c = (M3 shr ((i and 3) * 4)) and 0xFFFF
        val d = (M4 shr (i and 5)) and 0xFF
        return (a xor b xor c xor d) and 0xFF
    }

    private fun xorMask(data: ByteArray): ByteArray =
        ByteArray(data.size) { i -> (data[i].toInt() xor keyByte(i)).toByte() }

    /** Кодированная строка «enc1:<base64>»; пустая строка не маскируется. */
    fun mask(value: String): String? {
        if (value.isBlank()) return null
        val masked = xorMask(value.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(masked, Base64.NO_WRAP)
    }

    /**
     * Обратное преобразование «enc1:<base64>». Не-кодированные значения
     * (старые экспорты v1.9.9, свой ввод) возвращаются как есть; сбой
     * декодирования тоже не ломает импорт — вернётся сырая строка.
     */
    fun unmaskOrRaw(value: String): String {
        if (!value.startsWith(PREFIX)) return value
        return try {
            val masked = Base64.decode(value.substring(PREFIX.length), Base64.NO_WRAP)
            String(xorMask(masked), Charsets.UTF_8)
        } catch (_: Exception) {
            value
        }
    }
}
