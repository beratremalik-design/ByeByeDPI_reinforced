package io.github.romanvht.byedpi.utility

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.data.StrategyCodes

/**
 * D2 (план 2027-01-01 §4.2): применение записи «Своего списка» —
 * вынесенная из OwnListActivity тестируемая часть (настройки + карточка
 * профиля), по образцу StandardListActivity.applyStrategy.
 *
 * Контур тот же, что у ручного выбора пикера главного окна
 * (MainActivity.applyStrategy, D4fix/1 + D4fix/2):
 * 1. {sni} подставляется текущим SNI автотеста ([OwnList.expandSni] —
 *    «"<sni>"» в кавычках, как DiagnosticsActivity.runSingle);
 * 2. byedpi_cmd_args = раскрытая строка; KEY_ARGS_OWNER_NET = ключ
 *    текущей сети ([NetworkProfiles.currentNetworkKey] — строка
 *    принадлежит сети, в которой выбрана); KEY_APPLIED НЕ пишется —
 *    сохраняется семантика ручного выбора (профиль не глушит строку);
 * 3. при наличии профиля сети — карточка «обновить профиль?» в главном
 *    окне ([ProfilePrompts.Pending], KIND_MANUAL, command = РАСКРЫТАЯ
 *    строка — при подтверждении writeFromManualPick сохранит рабочую
 *    команду в профиль и сохранит scores_by_text/scores_by_strategy).
 *
 * Тумблер записи (enabled) на применение не влияет — применяется любая
 * запись, включая выключенную (тумблер управляет только автоподбором/
 * тестами). Перезапуск движка — задача вызывающего кода (Activity):
 * guard фоновых задач (TestService/DiagnosticsService/GeneratorService)
 * и VPN-разрешение — там же.
 */
object OwnListActions {

    /**
     * Применить запись к настройкам (prefs + карточка профиля).
     *
     * @return раскрытая команда ({sni} подставлен) — для тостов/логов.
     */
    fun applyToSettings(context: Context, entry: OwnList.Entry): String {
        val prefs = context.getPreferences()
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "ya.ru")
        val command = OwnList.expandSni(entry.text, sni)
        val ownerKey = NetworkProfiles.currentNetworkKey(context)
        prefs.edit {
            putString("byedpi_cmd_args", command)
            putString(NetworkProfiles.KEY_ARGS_OWNER_NET, ownerKey)
        }
        if (NetworkProfiles.hasProfile(context, ownerKey)) {
            ProfilePrompts.offer(
                context,
                ProfilePrompts.Pending(
                    kind = ProfilePrompts.KIND_MANUAL,
                    netKey = ownerKey,
                    netName = NetworkProfiles.displayName(context, ownerKey),
                    strategyLabel = StrategyCodes.displayFor(command, sni).ifBlank { command },
                    createdAt = System.currentTimeMillis(),
                    command = command,
                ),
            )
        }
        return command
    }
}
