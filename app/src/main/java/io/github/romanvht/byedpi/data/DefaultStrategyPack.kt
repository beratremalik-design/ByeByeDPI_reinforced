package io.github.romanvht.byedpi.data

import android.util.Base64
import io.github.romanvht.byedpi.BuildConfig

/**
 * D-3: Встроенный СТАНДАРТНЫЙ пак S (порядок = порядок автоподбора, лидеры
 * первыми). Эталон — файл ПАК_S_стандартные_стратегии_v1_N_ГГГГ-ММ-ДД.txt
 * на машине разработчика (в репозиторий не входит). По этому паку идут:
 * кнопка «Автоподбор» («Стандартные стратегии»), автоподбор при старте,
 * пул ротации после прогона пака, коды «№N» в UI.
 *
 * Прежний пак из 30 стратегий (коды A1..C10) остаётся ТОЛЬКО для режима
 * «Диагностика» и старых профилей сетей — см. LegacyStrategyPack.
 *
 * U2b: строки закодированы (XOR-маска поверх Base64) — наивный поиск по
 * APK (strings/jadx) не находит ни фрагментов аргументов, ни доменов.
 * В UI пак обозначается кодами «№N» (см. StrategyCodes); сами
 * последовательности параметров нигде не отображаются.
 *
 * Честная оговорка: это защита от «дешёвого списывания», не от целевого
 * реверс-инжиниринга (ТСПУ адаптируется к трафику, а не к коду).
 */
object DefaultStrategyPack {

    /** Версия пака: при её изменении автоподбор перезапускается сам. */
    const val VERSION = 3

    // internal (не private) — юнит-тесты генератора декодируют пак на JVM
    // через java.util.Base64 + xorMask (android.util.Base64 там недоступен);
    // публичный API (PACK/VERSION/THRESHOLD) не меняется — вопрос №2 (S1).
    internal val B64 = listOf(
        "uP9ygzlhLkrIhQnjWVg3WKybMpchQlhkpovKI82/uM5gGuVGtKe62k1wiWDbve3DIR2qBPrD0qdlCMkkm//qlnCa5Mz5oG2G",
        "hD1JJBv/apawWiQMOYBapaoDS2ZBoyjI9ltpV3GuKYTGa0ojU78i3TmRppO9U5MpKonHpJt/6hbwwm7HcW8zCYqpR7QDZyMD",
        "uoEzljZFEymqiYUjmb/8mjhHtgO5suyBViSKcZnl5skwVOoH54vO6mgW1WiasKCJJp/pg7nkKMGLZEonQ7tj2vgVdGl56Afo",
        "vAtSd0GyKJT2W2oDc68yzclhUWpQtSKUNpuqw7NHzSIxyoSsmTD0DvzZYI13b3BKgqsIpBh1bAq8h2mAO00dLaqLwG/Rpb7f",
        "Z1foTeCls94LZ8hulvDg1WRU6hDli87qaBfVaIewoIkgn/SDufIw3843AmNZ0WPa+BJqUWSQHee2VgcuR+Vm0vgUKlci4HD7",
        "1yQKbRSnL5Qngc3OuxGdZyHVx+6HIaYJtZl0kD9zPUeW8kywVD1+Q/6HZ84nEQ9htsSKcIXl5sk1GfQRpOuuigh3lDOfo+2X",
        "NEXnTpXSnec2Vcww1L3+zT7Hp47nsSvBlmRKIkWaILGgVGoCYYAQi6tECksO8jTV4EByQXHuPsXIJF5sQaQ4lDeR54SzUNU+",
        "a4eIrtRp+RP40ynAe209BsujCKwTfGhUtpsqwyRMXDPrg8hs07yolHZb6gPzr7LNSWHScNGirtU7AKINoI7epShEgCyb9+Gf",
        "dMTu0LrjcofFIwgsE/xojLwQIgx6w1Kn5RNQdBqpIs/hQWVGOqMyx4ckCmwF8GDJZNTqkeULzmpolsr232PocLj/coM5bCc2",
        "nYdVnwwgPSatxHe/LBANFr3Ull/M4fnmbQbCf+yF7vZdQZRfzOWL5i1ChT+s4v+WPVbUH4zRtaZt8bH/7LVZtp0FXh8MpzWm",
        "rUZ2Pyzje5a9JxVfTOd/5u0ARH9s+Bv23UcTX0zlCOYtxfO/rBCNFj3U15+MIL0m7YQ3/2xDKDad9FefDCA9Jq3Ed78sEA0W",
        "vdDkX8zg/eZtdbB/7PDt9l00l1/M4P3mLUT3P6yQjZY9VNcfjKS5pm2Et//ssC22nXxXHwygPaatRHc/LJANlr1UY19Mlg7m",
        "7XJGf2zxGfbdR2NfTOd+5i22hr+sEvwWPd3Xn4wpvibt9jT/bEVYNp2CUJ8MJD4mrbdyvywYCBa9oOZfzJaL5m0Asn/s8572",
        "XTSXX8zg/eYtRPc/rJCNlj1U1x+MoL2mbYPE/+ywLbadfSUfDKA9pq0ycT8skA2WvVQXX0yUCebtBDd/bPBt9t00F19M4H3m",
        "LcT3v6wQjRY91NefjCC9Ju2EN/9sNSQ2nYVfnwxVOSatxHe/LBANFr3Ul1/M4P3mbQS3f+zw7fZdNJdfzOD95i1DhT+skI2W",
        "PVShH4ygvaZthLf/7LAttp1wXx8MpEimrUR3PyyQDZa9VBdfTOB75u1yNH9s8G323TQXX0zgfeYtxPe/rGSEFj3Rpp+MIL0m",
        "7YQ3/2wwLTad9FefDCA9Jq3Ed78sEA0WvdSXX8zg/eZtBLd/7PDt9l00l1/M4P3mLUT3P6yQjZY9VNcfjKC9pm2Et//ssC3K",
        "yCVUY1nRY9r4G3ZDecQM6ugWFihH8GDOpAQnDnb0bZqVJApwBfs+mniH9MinAJA5c8+U49ljtFHmlCrQJTI2GcXpFPJBO35a",
        "+Id1039THWe215cox/Dg+2YUqlKl666KCHeVOp+j7Zc6QewQ9I3b+WVJtGPZ0f7aONC2iOegMJnWbxRjWfQ40aZUahBji07q",
        "6BYVKEfwYPf9GGMDOYEzoIhPUiMZvHfmLbf1v6wQjRY91NefjCC9Ju2ENv9sMSk2nfYinwxVPiatsXS/LBV7Fr3S5V/Mko/m",
        "bQa0f+yB5fZdQZFfzOWJ5i01/j+sl4WWPVbWH4zTy6Zt97X/7Lcvtp1wJB8MqEumrTdzPyyVeJa9VRNfTOB95u0EN39s8G32",
        "3TQXX0yTeOYtxPe/rBCNFj3U15+MIL0m7YBE/2wwLTadhVCfDCA9Jq3Ed78sEA0WvdSXX8zg/eZtBLd/7PTp9l00l1/M4P3m",
        "LUz3P6yQjZY9VNcfjKC9pm2Ew//sxl62nQImHwyhSaatNwM/LJcOlr0mZl9M4gzm7Q03f2z5bvbdRhRfTJUI5i2y8L+sFI4W",
        "PafSn4wouCbt8Eb/bEZbNp3wUp8MI04mrcR3vywQDRa91JdfzOD95m0Et3/s8O32XTPkX8zg/eYtTYU/rJCNlj0i0R+MoL2m",
        "bYS3/+zEWbaddFcfDKA9pq1Edz8skA2WvVQXX0zgfebtBDd/bPBt9t00F19M5XTmLbX/v6xliRY91NefjCC9Ju2EN/9sMC02",
        "nfRXnwwgPSatxHe/LBANFr3T5V/M4P3mbQTBf+zw7fZdNJdfzOD95i1A/z+slPiWPVTXH4ygvaZthLf/7LArtp0CVB8MoD2m",
        "rUR3PyyQDZa9VBdfTJR05u0BRn9s8G323TQXX0zgfeYtxPe/rBCNFj3U15+MIL0m7YQ3/2wwLTad9FefDCA9Jq3Ed78sEA0W",
        "vdSXX8zg/eZtBLd/7PDt9l00l1/M4P2aeBX0Q/nh0+poC9Zj2fS82jjGtojnoDCe1HRHbhakPcrlVGoQZYtO6ugXFChH8GDJ",
        "ox90AzmzZIHWJApwBeJmyXXZtNLhC85qaJfV899jrVfmhzeIZyAwK5bkSrJFO35a+Id12n9TN2eh1Ycu0OPmyTUZ9BW/s/2H",
        "QT2McJT9votnX7RD+cSM/24Xx26Hor3RZpSqx6a1NpnFaRRwRLt+2vgQdFZ/0x3nt1UMcBT9Hpq4VTYDOYEuiohgFiMZtH6R",
        "JtTqkOILzmpogN7ohzCgCaSGLNA0LXlb0O8U41ljP0r+h2fOMBIIYbbEinCH4ObJNRnjEKHrrooIV4cu1eHHl3gAqxCmxd7n",
        "Lw2TN5Hircg1mc+Ztu10iZcrFCwS5COZuhllQ3nEDOG2RApsBvBgyaAUKlEh4HDLlCQKQlrwYNVk1OqR+RWWOSDEyqLFMKA7",
        "4Zh1j2cgMA7U7xTjWWM8QOHOc8gnABAu9NCMcJT9o5psValR4eDw+1ckilKUvfCOYET9VeGQnecjSdZj2dqtyDWZ5pK0rVyZ",
        "xWktY0ewIKn1WSZSXo1W6uhJQWJftWDO4VgqUXWuOYqRPhYxFP0FgHeNps2mVZ9qaIvW49l0v1HmlCrQIituSsilVuNZUWNa",
        "+Jt2w3lSEH/ul8IjmbH8mjh18w/m7K6KCGCWI5mj+ZEmVOoH7IvO6mgX1nHf463Xe5Tv1vPndISCIgYgEb5ulfVZFhF0jVvn",
        "9EQKSRTjbZf0BScOVbN9h8E3DHAU/T6NfofnzocAkCt07sruknHmH7jAc885cnwEgeRS+UUlLVedzmWEO09aJqDKxGzZ8u2X",
        "ZgWsULTtspgFKcM3n6PtlydA5061kZ3nBArHbpuhrddnmbKI5+U9x4R1R2415CGI+QdnTieVFrnlSUM6H6Ntl+YFNAhn4HDO",
        "lDMMcBT9Pohk37TD+USPf26Xx+6aMOAT9sZo0HtmaUSGqwrjWUF/WvilZ45pFAh6/9KSM5T9q5ckFKpptPP9h0Q1hy71o+2X",
        "JkbsEPSN2f9uF8duh6mmiTWZ1IO54SzgyAxdYQ3xI4igVmdOMJEWueVJSDEU/T6PtRl1FjTtPJuFKWZtFP0ii3XZtc7hC84v",
        "ZcmG8tQ9zA65xivQNC15W8XpFPBfYy1XscNskHQNTnv0z9QjmaP8jz5Hpw7w8eSBViSKcIbj5sl1WalDrcGTuDBEyhLU/63X",
        "c5m2g7nKPdjFaQZyVL1MifVZI1F/0x3ntlIMcBT9KYulH3QDOZN9h8Q1LS5/8CWaeJX2w/lh02poi9bj2WKgT77HYoM5YSxK",
        "yIUT7wY8flr4uWeRdA1Oe+6Mhy7H5ebSNRnjEb+o/YdLJNds27ztlwQG506FgND3cVHXecKlvdo40qqStK1XytdkSiJFsCC7",
        "plRqB2aLTuroFxEoR/Bg6bUZZhIe7RWQh2NIbFO8KJQ2m6rB9A3Ze26Xx+6bIq1X5oEnjmY1PUeE9UfuNX4tV53OZZo7VUk/",
        "p4HOLdO/ot15UeZT/bPzyUpphSOZtPyaeAfzSKeAkK59T5Rj2eO8yD7Hp476oGSLyzYSY1nBLZX1WSFOZYAQgOVWBy5V4W2X",
        "1FonDnvxfYfXKRIoR7VtlzTF586VVJE4aZfH7pAhrVfmgCzQNC15Us63R+4HIT9RptRqjXRNVCm3i9Rs0qTj2XpZpw7Fsv2H",
        "dCTKPoDl/YBjQfdD+caQ+2VJrWPHsKCbJJSq4uegMKDFd0duJ7Agm+R+aituglqlqgNLZhqzIte3FCpHJesuiohrFSMZo3ia",
        "eIbyw/lBjGpopYnj2X+8WrjGKpY/c3hKyKVW41lReVan2DTDeUQMauiAkyjH8ODJIh/0A7mk7JoOd4cux+H5kSZU6gflmJa5",
        "ZUmJY9bp7NRnwaWDudFvysgiSnJUvUfa5lRqAmWAEIu2RApnBvs+mrhHMQhn4HDOlDQMcBT9Hpp4lfbp+UudZ2iUiKyYPf8b",
        "+9BozjRjcgSL5EqLTjJlD7KTLo0zRlwpoMrEbJbw4N4kH/QDua/vigh3kiOZoviaeBX2Q/nh0+poC9Zj2eKgzz7H4oO54SzK",
        "yAUTbwa8ftr4B3ZIJ4AQufFPVCMZo3qR5hQqUC3rLoqIdxYxH6NtlybF8sinAJA5dNPMsNQ9/kiln3SDOXMvXs63R+4HIjpR",
        "ptRqkGcQFjnlydQwh/u+mjhHtBW/s/2HVjefKMfw4NR1BKgMuICQmzdEyhLU/bDJJYS9lKSwPceDaVZjWdotyPVZJlJ0jXy5",
        "5UlDMR+jbZfmAixQNO05m5UvVCMZmm2JddmUw/lBjEBoj8fu2XbsEfCZc9d4LW8Li6BH904hP1r4vH3BLUETOLDGhy7b4e2X",
        "cQasULTtrpwOd4cu1eHtlxQa5067kZ3nN0nSaIf1rdd0haeO1fQxmMk3R24HoiaJ9VkjVn/THee2XAxwFP0pi6cfdAM5s2yc",
        "jncHLlDifZEm1OqQ5hWWOWXJg/HNO/5auMc0lz9zPUeL5A+2E3dkFLKSJoAxDl4l5cn2cZT9q5ckFKpptPP9h0Q1hy71o+2X",
        "MUbsEPSNzvxuF8dup7CgmyS+quuuomSLyzYSYVS9acv+B2dOO5Id57ZRBy5G5W2X9AUnDlWufYfKNQcuRv14kSaR5861EZ1n",
        "BJDLsdhjrVfxhSeOZzQ2GcXpA/tfYy1XpsV1yCcAECTllMhs2PDg6zVbpw7y7eyKCE6HMZT9rIt1WYYQ9I3Z+W4Xx26Hp6aJ",
        "NZnUg7nhLODIaQEiH/UgjqEYahE1zlnq8F4WNhT9BYC3XHJEc6kzzcNlRGYasyKYddmj0v9TnWcq1sfuhyWtV+eBJ451MT1H",
        "pKpH7hshLVen2XLIJ0UdZ6TVhy71pOHIOUenDuf19tkFKcM6n6PtlyZF9EingJCudFPMMNS9/sgkn/SDueQv3843R24asHSb",
        "+wYyQ3nxHaXlSUEuBfBg8LUGJw518X2H5HcHLn7wfpp4p+fOtRG3Z2iUiKyYPf8b+9BozjRjcgSL5EqLTjJgE7aGKJA7Rklk",
        "povKIZT9qYs+R6cO+/L9h1Yxhy7G5e2XNEXnTpXOnecqVcduhr240WbRp471sT3HpDBLMVjjLdexRWdOMJQWueVJVDQfo22X",
        "8QU3CGfgcNmUMAxwFP0pi23ftMP5Tp0zJMqVttQ93Ai1mVaDeT0pX9X+UfZEMCAc+MVnzh4AD2rohZYjmZG+mjhHtQjn4PDO",
        "EC/UI5mj9JEmVOow9I3c+09JjGPZ2LfYbNWp0eGiPceBdUwwVL1iyPVZNFZ0jU//5UlGMhT9DNS1GU8ZNrky39FxRWZd/irV",
        "OpOrhrVQ1Dlrh4iu1jCgHqSUKtAgK25KyKBf6AcwIAnkxmyQdA1TaryFiXHB8ODrNVunDvLt7IoITocxlP2si3VZhg30jdL7",
        "ZUmVbsG7/p81meaStK1cnsk2SzBUvWnL9VkjV3/THee2UwxwFP0pi6UfdAM5s2yejncHLlDhdZEm1OqN9FncZDeRx+6lMOJa",
        "uNIqkjQtV0rX5EqiRTAgO6bUapBmC05q6ICSKMfw4MksH/QDuZP9h0Q1rS786u/dOhugD7GO3qUoRsdukKGmiTWZ6JG0rW7f",
        "xWkVdlS9bMv1WQYNdI1S++VJVS4B+z7ftRlmEjTtHN6JdgtwFP0pi3XZtNL/U51nNtDMsNQ9/k2+xyeOZzk2GcXpFPJGO35a",
        "+Id21n9THWe21ZAox/DgyScErFC07a6YES/UI5mj/41+B+dOp5ON4TZEyjDHo6aJNZn0kKKrbsrIN1R7X+Mt17tUNww7zB3n",
        "lBYHLmXwIIehATcZIvVtiohiCjIU/QeaZtTqguUAkAs2xMqnxjv+WrjHMYhnIDAO1PRMsFQ9R1rm1GqwdA1ce8/J7zmWt6LV",
        "cljiDfevsIgFKcMyn6PtlzpG506nlZ3nN1HHbpWhrddU2qeO+7E9x5dpUmgH9S3XtEVnThXUEbjpFwcuR+FmybUZdBc/s32H",
        "1jMMcBT9PoN+h+fOpxGPYTbEyrDFJaYJtZl0kiMrbkrIt1XzX2MtV6bGc8gnABA599OMcJT9voklH/QDubPumQ53hy7H4/uR",
        "JlTqEOeYlrllSYljhP/iljWZ1tG0rUzKiHlTdkSqO8/lVGoFeZEd549EFCMZsXyauHV0Azmzb4HWJApnAfs+mniH/sinAJAA",
        "ZdbH7qcwoBuk"
    ).joinToString("")

    // Константы XOR-маски (парные к scripts/gen_pack.py)
    private const val K1 = 0x1F3A5C7D
    private const val K2 = 0x2B6E9F41
    private const val K3 = 0x4C8D2E6A
    private const val K4 = 0x5A17E3B2

    /** 22 стратегий; распаковка ленивая, один раз на процесс. */
    val PACK: List<String> by lazy { decode() }

    private fun keyByte(i: Int): Int {
        val a = ((K1 and 0xFFFF) * (i + 17)) and 0xFFFF
        val b = ((K2 and 0xFFFF) * i) and 0xFFFF
        val c = (K3 ushr ((i and 3) * 4)) and 0xFFFF
        val d = (K4 shr (i and 7)) and 0xFF
        return (a xor b xor c xor d) and 0xFF
    }

    private fun decode(): List<String> {
        val raw = Base64.decode(B64, Base64.NO_WRAP)
        val lines = String(xorMask(raw), Charsets.UTF_8).split('\n')
        if (BuildConfig.DEBUG) {
            check(lines.size == 22) { "pack: size " + lines.size + " != 22" }
            check(lines.none { it.isBlank() }) { "pack: blank line" }
        }
        return lines
    }

    /**
     * XOR-маска поверх Base64 (парная к scripts/gen_pack.py). Выделена
     * отдельно, чтобы юнит-тесты на JVM прогоняли ПРОИЗВОДСТВЕННУЮ логику
     * развёртки: тест заменяет только android.util.Base64 на java.util.Base64
     * (стандартный Base64, эквивалентность — NO_WRAP/NO_PADDING). Проверено
     * кросс-сверкой с эталонным списком: 22/22 строк совпадают (S1).
     */
    internal fun xorMask(raw: ByteArray): ByteArray {
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            out[i] = (raw[i].toInt() xor keyByte(i)).toByte()
        }
        return out
    }

    /**
     * W4: статичное ядро ротации упразднено — пул теперь динамический
     * (строки-победители последнего прогона в AutopilotManager.State.pool,
     * балл >= max−1, порядок по индексу пака / строки списка).
     *
     * Стелс-порядок при равных баллах: меньше индекс пака => короче
     * полотно / меньше фейков => менее аномальный отпечаток
     * рукопожатия. Реализуется через строгий ">" в pickBest.
     */
    const val THRESHOLD = 24 // из 27; ниже — автоподбор «не уверен»
}
