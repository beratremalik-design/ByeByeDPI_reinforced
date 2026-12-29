package io.github.romanvht.byedpi.generator.session

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import io.github.romanvht.byedpi.generator.cache.AtomicReplace
import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.utility.AndroidAtomicReplace
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Файловое хранилище чекпоинтов сессии (K5b, этап 8): JSON в
 * filesDir/generator/[FILE_NAME], запись — tmp + fsync + атомарная замена
 * ([AtomicReplace], этап 1 — та же схема, что и кэш оценок).
 *
 * КАЖДЫЙ метод никогда не бросает: ошибка → log + false/null (политика
 * «ошибка хранилища не роняет сессию», §9).
 */
class SessionCheckpointStore(
    private val file: File,
    private val atomicReplace: AtomicReplace = AtomicReplace.DEFAULT,
    /** Часы (мс epoch) — инъекция для тестов. */
    private val now: () -> Long = System::currentTimeMillis,
    /** Приёмник логов (Log недоступен в JVM-тестах). */
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : SessionCheckpoints {

    private val gson = Gson()

    // ------------------------------------------------ SessionCheckpoints

    /** Атомарное сохранение/перезапись чекпоинта. false — ошибка записи. */
    override fun save(checkpoint: SessionCheckpoint): Boolean = try {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(gson.toJson(checkpoint).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            atomicReplace.replace(tmp, file)
        } catch (e: Exception) {
            tmp.delete()
            throw IOException("checkpoint atomic replace failed: ${file.name}", e)
        }
        true
    } catch (e: Exception) {
        log("checkpoint save failed (${e.javaClass.simpleName})", e)
        false
    }

    /** Удаление чекпоинта (штатное завершение / «начать заново»). */
    override fun delete(): Boolean = try {
        if (file.exists()) file.delete() else true
    } catch (e: Exception) {
        log("checkpoint delete failed (${e.javaClass.simpleName})", e)
        false
    }

    // -------------------------------------------------------------- API

    /**
     * Чтение чекпоинта: отсутствующий/битый JSON/чужая версия схемы →
     * null (возобновление не предлагается, без исключения).
     */
    fun load(): SessionCheckpoint? {
        if (!file.exists()) return null
        return try {
            val text = file.readText(Charsets.UTF_8)
            val checkpoint = gson.fromJson(text, SessionCheckpoint::class.java)
            if (checkpoint == null ||
                checkpoint.schemaVersion != SessionCheckpoint.SCHEMA_VERSION ||
                checkpoint.params == null
            ) {
                log("checkpoint ignored: missing or incompatible schema", null)
                null
            } else {
                checkpoint
            }
        } catch (e: Exception) {
            log("checkpoint unreadable (${e.javaClass.simpleName})", e)
            null
        }
    }

    /** Есть ли сохранённый (читаемый) чекпоинт. */
    fun exists(): Boolean = try {
        file.exists() && load() != null
    } catch (_: Exception) {
        false
    }

    companion object {

        /** Имя файла чекпоинта (filesDir/generator/). */
        const val FILE_NAME = "session_checkpoint.json"

        /**
         * Совместимость чекпоинта с текущими условиями (K5b, этап 8):
         * схема + отпечаток сети + профиль тестирования (этап 9; до него —
         * пустые строки) + параметры сессии. Несовместимый чекпоинт
         * возобновлению не подлежит (не смешивать оценки разных условий).
         */
        fun isCompatible(
            checkpoint: SessionCheckpoint,
            networkFingerprint: String,
            profileHash: String,
            params: GenerationParams,
        ): Boolean =
            checkpoint.schemaVersion == SessionCheckpoint.SCHEMA_VERSION &&
                checkpoint.networkFingerprint == networkFingerprint &&
                checkpoint.profileHash == profileHash &&
                checkpoint.params == params

        /** Фабрика для приложения: filesDir/generator/session_checkpoint.json. */
        fun forContext(context: Context): SessionCheckpointStore = SessionCheckpointStore(
            file = File(context.applicationContext.filesDir, "generator/$FILE_NAME"),
            atomicReplace = AndroidAtomicReplace,
            log = { msg, t ->
                if (t == null) Log.i(TAG, msg) else Log.w(TAG, msg, t)
            },
        )
    }
}

private const val TAG = "SessionCheckpointStore"
