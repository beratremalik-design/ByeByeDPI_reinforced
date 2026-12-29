package io.github.romanvht.byedpi.generator.cache

import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * Атомарная замена [target] содержимым [source] (оба на одной ФС; этап 1,
 * P7.1): целевой файл заменяется ЦЕЛИКОМ или остаётся прежним — читатель
 * никогда не видит полузаписанный JSON. Бросает исключение при неудаче
 * (вызывающий код удаляет tmp и не оставляет мусора).
 *
 * Ядро кэша/чекпоинтов — чистый JVM: реализация по умолчанию ([DEFAULT])
 * использует только `java.nio.file.Files.move` (unit-тесты, Windows/Linux).
 * На Android фабрики (`StrategyCache.forContext`,
 * `SessionCheckpointStore.forContext`) инжектируют платформенную
 * реализацию `AndroidAtomicReplace` (POSIX `Os.rename`) — Android-код
 * остаётся вне генераторного ядра.
 *
 * JVM-ветка использует reflection: прямые ссылки на `java.nio.file`
 * дают lint NewApi (в Android-рантайме классы недоступны ниже API 26,
 * а файл компилируется в APK как часть чистого JVM-ядра §3).
 */
fun interface AtomicReplace {

    /** Атомарно заменяет [target] содержимым [source]; бросает при неудаче. */
    fun replace(source: File, target: File)

    companion object {

        /** Реализация по умолчанию — JVM (Files.move с REPLACE_EXISTING). */
        val DEFAULT: AtomicReplace = AtomicReplace { source, target -> jvmFilesMove(source, target) }

        /**
         * JVM: Files.move(REPLACE_EXISTING) с попыткой ATOMIC_MOVE (на
         * Windows замена существующего файла атомарной не бывает — fallback
         * REPLACE_EXISTING обязателен). Через reflection — причина в KDoc
         * интерфейса.
         */
        private fun jvmFilesMove(source: File, target: File) {
            val files = Class.forName("java.nio.file.Files")
            val pathClass = Class.forName("java.nio.file.Path")
            val optionClass = Class.forName("java.nio.file.StandardCopyOption")
            val replaceExisting = optionClass.getField("REPLACE_EXISTING").get(null)
            val atomicMove = optionClass.getField("ATOMIC_MOVE").get(null)
            val move = files.getMethod(
                "move", pathClass, pathClass,
                Class.forName("[Ljava.nio.file.CopyOption;"),
            )
            val toPath = File::class.java.getMethod("toPath")
            val src = toPath.invoke(source)
            val dst = toPath.invoke(target)
            val both = java.lang.reflect.Array.newInstance(optionClass, 2).also {
                java.lang.reflect.Array.set(it, 0, replaceExisting)
                java.lang.reflect.Array.set(it, 1, atomicMove)
            }
            val replaceOnly = java.lang.reflect.Array.newInstance(optionClass, 1).also {
                java.lang.reflect.Array.set(it, 0, replaceExisting)
            }
            try {
                move.invoke(null, src, dst, both)
            } catch (e: InvocationTargetException) {
                val cause = e.targetException
                val atomicNotSupported = cause is Exception &&
                    cause.javaClass.name == "java.nio.file.AtomicMoveNotSupportedException"
                if (!atomicNotSupported) throw cause as? Exception ?: e
                move.invoke(null, src, dst, replaceOnly)
            }
        }
    }
}
