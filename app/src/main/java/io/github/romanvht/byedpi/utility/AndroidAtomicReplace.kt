package io.github.romanvht.byedpi.utility

import android.system.ErrnoException
import android.system.Os
import io.github.romanvht.byedpi.generator.cache.AtomicReplace
import java.io.File
import java.io.IOException

/**
 * Android-реализация атомарной замены файла (этап 1/P7.1): POSIX
 * `Os.rename` (minSdk 21) атомарно заменяет существующий файл.
 *
 * Инжектируется Android-фабриками `StrategyCache.forContext` и
 * `SessionCheckpointStore.forContext`: генераторное ядро кэша и
 * чекпоинтов остаётся чистым JVM-кодом без `android.system.*`.
 * Бросает [IOException] при неудаче `Os.rename` — вызывающий код
 * удаляет tmp и сохраняет прежний файл нетронутым.
 */
object AndroidAtomicReplace : AtomicReplace {
    override fun replace(source: File, target: File) {
        try {
            Os.rename(source.absolutePath, target.absolutePath)
        } catch (e: ErrnoException) {
            throw IOException("Os.rename failed: ${e.errno}", e)
        }
    }
}
