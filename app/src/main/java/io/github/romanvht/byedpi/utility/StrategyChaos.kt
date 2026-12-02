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

    /** Тумблер «Джиттер ядра (экспериментально)» — задел под серию P10. */
    const val KEY_KERNEL_FLAGS = "byedpi_chaos_kernel_flags"

    /** Seed последней сессии рандомизации (для отчёта X2 и воспроизводимости). */
    const val KEY_LAST_SEED = "byedpi_chaos_last_seed"

    /** Включена ли рандомизация (тумблер P9/2). */
    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_ENABLED, false)

    /**
     * Сессионная рандомизация шаблона для старта движка. При выключенном
     * тумблере (или ошибке валидации) возвращает шаблон дословно —
     * поведение байт-в-байт прежнее.
     */
    fun randomizeForStart(prefs: SharedPreferences, template: String): String {
        val seed = SecureRandom().nextLong()
        prefs.edit { putString(KEY_LAST_SEED, seed.toString()) }
        val result = StrategyRandomizer.apply(template, seed)
        if (!result.ok) {
            Log.w(TAG, "chaos: randomization failed (${result.error}) — template used as is")
            return template
        }
        Log.i(TAG, "chaos: seed=$seed, ${if (result.changed) "randomized" else "template unchanged"}")
        return result.strategy
    }
}
