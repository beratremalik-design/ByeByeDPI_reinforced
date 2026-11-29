package io.github.romanvht.byedpi.utility

import android.content.Context
import android.util.Log

/**
 * W6 (п.9): запрет-лист приложений.
 *
 * Приложения из asset forbidden_packages.txt нельзя добавить в белый
 * список туннеля: чекбокс недоступен с пояснением, при миграции
 * не-whitelist установок они снимаются автоматически. Запрет касается
 * ТОЛЬКО добавления в туннель — сами приложения на телефоне не
 * затрагиваются, телеметрии нет.
 *
 * Asset читается один раз на процесс и обновляется без правки кода:
 * строки с package id (комментарии — с #). Малораспространённые
 * package id закомментированы в asset с пометкой «уточнить» — их
 * дополняет пользователь по adb-списку своих приложений.
 */
object ForbiddenPackages {
    private const val TAG = "ForbiddenPackages"
    private const val ASSET = "forbidden_packages.txt"

    @Volatile
    private var cached: Set<String>? = null

    /** Загруженный (при необходимости — лениво) набор package id. */
    fun load(context: Context): Set<String> {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: run {
                val ids = readAsset(context.applicationContext)
                cached = ids
                Log.i(TAG, "Forbidden packages loaded: ${ids.size}")
                ids
            }
        }
    }

    fun isForbidden(context: Context, packageName: String): Boolean =
        packageName.isNotEmpty() && load(context).contains(packageName)

    /** Запрещённые id, найденные среди выбранных (для миграции). */
    fun filterForbidden(context: Context, packages: Collection<String>): Set<String> =
        packages.filter { isForbidden(context, it) }.toSet()

    private fun readAsset(app: Context): Set<String> = try {
        app.assets.open(ASSET).bufferedReader().useLines { lines ->
            lines.mapNotNull { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) {
                    null
                } else {
                    // допускаем хвостовой комментарий: "id  # имя"
                    line.substringBefore('#').trim().takeIf { it.isNotEmpty() }
                }
            }.toSet()
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to read $ASSET — forbidden list unavailable", e)
        emptySet()
    }
}
