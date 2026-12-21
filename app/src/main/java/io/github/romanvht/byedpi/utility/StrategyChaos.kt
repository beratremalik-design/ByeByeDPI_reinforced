package io.github.romanvht.byedpi.utility

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.security.SecureRandom

/**
 * P9: обёртка сессионной рандомизации на пути передачи стратегии в движок
 * (единственная точка — ByeDpiProxyCmdPreferences(preferences, context),
 * т.е. рабочий старт VPN/Proxy из ServiceManager/NativeEngine и временные
 * движки пробы/одиночного X2-теста).
 *
 * НЕ рандомизируются (меряют эталонные шаблоны — база сравнения W4/ротации):
 * прогон пака в автоподборе и полный X2-пак — они передают строку явной
 * командой через ByeDpiProxyCmdPreferences(context, command, …), мимо этой
 * обёртки.
 *
 * Seed: SecureRandom → long при каждом старте движка; сохраняется в prefs
 * byedpi_chaos_last_seed и попадает в заголовок отчёта одиночного X2-теста
 * (воспроизводимость §2.3 спецификации: строка восстанавливается из
 * (шаблон, seed) тем же чистым алгоритмом StrategyRandomizer.apply).
 */
object StrategyChaos {
    private const val TAG = "StrategyChaos"

    /** Тумблер «Рандомизация» (P9/2), default OFF. */
    const val KEY_ENABLED = "byedpi_chaos_enabled"

    /** Тумблер «Джиттер ядра (экспериментально)» — серия P10. */
    const val KEY_KERNEL_FLAGS = "byedpi_chaos_kernel_flags"

    /** Seed последней сессии рандомизации (для отчёта X2 и воспроизводимости). */
    const val KEY_LAST_SEED = "byedpi_chaos_last_seed"

    /**
     * P10 (спека §4.4): значения kernel-джиттера. Фиксированы в коде —
     * per-connection вариативность обеспечивает само ядро (--split-jitter
     * ±N на разбиение, случайный TTL фейка на соединение, джиттер tlsrec,
     * sticky-SNI пула). Диапазоны согласованы с P9: амплитуды ±2 байта,
     * TTL 4..12 вокруг дефолтного 8.
     */
    const val KERNEL_SPLIT_JITTER = 2
    const val KERNEL_FAKE_TTL_MIN = 4
    const val KERNEL_FAKE_TTL_MAX = 12
    const val KERNEL_TLSREC_JITTER = 2

    /**
     * P10: глобальные опции ядра (длинные, без коротких аналогов).
     * Вставляются В КОНЕЦ команды рабочего старта — global-опции ядра
     * парсятся в params, ни в одну группу -A не попадают («коврик»
     * общего -An не трогается). Прогоны пака и временные движки тестов
     * идут вторым конструктором ByeDpiProxyCmdPreferences — мимо вставки,
     * эталонные.
     */
    val KERNEL_ARGS: List<String> = listOf(
        "--split-jitter", KERNEL_SPLIT_JITTER.toString(),
        "--fake-ttl-rand", "$KERNEL_FAKE_TTL_MIN:$KERNEL_FAKE_TTL_MAX",
        "--tlsrec-jitter", KERNEL_TLSREC_JITTER.toString(),
        "--pool-random", "conn",
    )

    private val KERNEL_FLAG_NAMES = setOf(
        "--split-jitter", "--fake-ttl-rand", "--tlsrec-jitter", "--pool-random",
    )

    /** Включена ли рандомизация (тумблер P9/2). */
    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_ENABLED, false)

    /**
     * P10: включён ли kernel-джиттер — только при активной рандомизации
     * (зависимость тумблера из P9/2).
     */
    fun isKernelEnabled(prefs: SharedPreferences): Boolean =
        isEnabled(prefs) && prefs.getBoolean(KEY_KERNEL_FLAGS, false)

    /** P10: есть ли в аргументах вставленные kernel-флаги джиттера. */
    fun hasKernelFlags(args: List<String>): Boolean =
        args.any { it in KERNEL_FLAG_NAMES }

    /** P10: убрать kernel-флаги (флаг + значение) из списка аргументов. */
    fun stripKernelFlags(args: List<String>): List<String> {
        val out = ArrayList<String>(args.size)
        var i = 0
        while (i < args.size) {
            if (args[i] in KERNEL_FLAG_NAMES) {
                i += 2 // флаг и его значение
                continue
            }
            out.add(args[i])
            i++
        }
        return out
    }

    /**
     * Сессионная рандомизация шаблона для старта движка. При выключенном
     * тумблере (или ошибке валидации) возвращает шаблон дословно —
     * поведение байт-в-байт прежнее.
     *
     * D-5/3fix3: параметр persistSeed — запись seed в ГЛОБАЛЬНЫЙ ключ
     * byedpi_chaos_last_seed. Рабочий старт (ByeDpiProxyPreferences) пишет
     * seed как прежде (воспроизводимость отчёта одиночного X2-теста §2.3);
     * прогон лаборатории (TestService.buildExperimentalConfiguration)
     * передаёт persistSeed=false — принцип D-5/3fix2 «lab-прогон не пишет
     * глобальные ключи»: последний seed РАБОЧЕЙ сессии не затирается
     * лабораторным.
     */
    fun randomizeForStart(
        prefs: SharedPreferences,
        template: String,
        persistSeed: Boolean = true,
    ): String {
        val seed = SecureRandom().nextLong()
        if (persistSeed) {
            prefs.edit { putString(KEY_LAST_SEED, seed.toString()) }
        }
        val result = StrategyRandomizer.apply(template, seed)
        if (!result.ok) {
            Log.w(TAG, "chaos: randomization failed (${result.error}) — template used as is")
            return template
        }
        Log.i(TAG, "chaos: seed=$seed, ${if (result.changed) "randomized" else "template unchanged"}")
        return result.strategy
    }
}
