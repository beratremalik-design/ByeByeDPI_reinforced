package io.github.romanvht.byedpi.generator.ui

/**
 * Состояние экрана генератора (Шаг 7, master-promt_v2 «АРХИТЕКТУРА» §8).
 * Чистый Kotlin (без Android) — редукция из событий Шага 6 выполняется
 * [GeneratorUiReducer] и тестируется на JVM без Robolectric.
 *
 * Состав — §8: isRunning, currentGeneration, totalGenerations, bestFitness,
 * topStrategies, importantParams, error, batteryWarning; дополнено полями,
 * требуемыми остальными пунктами §8 (bestCli/bestHttps/bestVideo — карточка
 * «Лучшая стратегия» с прогресс-барами; importanceLowConfidence — пометка
 * блока «Важные параметры»; sessionMessage/pinMessage — статус-строки;
 * canPinTop — «Закрепить»/«Отбросить» доступны только у завершённой сессии).
 *
 * Сообщения — enum-маркеры, НЕ готовые строки: редукция не зависит от
 * Context, в тексты ресурсов их переводит экран (GeneratorActivity).
 * Исключение — [error]: текст приходит готовым из события Error Шага 6
 * (диагностическое сообщение сессии, локализации не подлежит).
 */
data class GeneratorUiState(
    /** Сессия идёт (кнопка = «Остановить»). */
    val isRunning: Boolean = false,
    /** Число ЗАВЕРШЁННЫХ оценок поколений (посевное — поколение 0). */
    val currentGeneration: Int = 0,
    /** Плановое число поколений сессии (из Started). */
    val totalGenerations: Int = 0,
    /** Лучший fitness СЕССИИ (строгое улучшение, событие StrategyFound). */
    val bestFitness: Float = -1f,
    /** CLI лучшей стратегии (каноническая строка toCli). */
    val bestCli: String? = null,
    /** true — fitness лучшей стратегии взят из кэша (X2-прогон не шёл). */
    val bestFromCache: Boolean = false,
    /** Доля чекера HTTPS [0..1] лучшей стратегии — прогресс-бар карточки.
     *  Заполняется ПОСЛЕ терминала из кэша (снапшот Шага 4); null — нет данных. */
    val bestHttps: Float? = null,
    /** Проба старта видео [0..1] лучшей стратегии — прогресс-бар карточки. */
    val bestVideo: Float? = null,
    /** Таблица «Топ-5» (строки в порядке fitness, позиция 1..5). */
    val topStrategies: List<UiStrategyRow> = emptyList(),
    /** Блок «Важные параметры» (сортировка по убыванию важности). */
    val importantParams: List<UiParamImportance> = emptyList(),
    /** Оценка важностей недоверительна (n < 2·population) — пометка. */
    val importanceLowConfidence: Boolean = false,
    /** Фатальная ошибка сессии (GenerationEvent.Error) — готовый текст. */
    val error: String? = null,
    /** Заряд батареи < 20 % — дисклеймер §8 (проверяется при старте). */
    val batteryWarning: Boolean = false,
    /** Статус сессии (маркер для строки состояния). */
    val sessionMessage: SessionMessage? = null,
    /** Сообщение последнего действия над таблицей топ-5. */
    val pinMessage: PinMessage? = null,
    /** Сессия завершена (Completed/Cancelled) — таблица доступна для действий. */
    val canPinTop: Boolean = false,
    /** Отпечаток сети сессии (Started) — для загрузки снапшота из кэша. */
    val networkFingerprint: String = "",
    // --- живой прогресс (P4/P5, этапы 12/14)
    /** Оценено кандидатов всего (Progress, включая кэш-попадания). */
    val evaluatedCandidates: Int = 0,
    /** Оценка полного плана кандидатов (populationSize × (generations+1)). */
    val totalCandidates: Int = 0,
    /** Попаданий в кэш за сессию. */
    val cacheHits: Int = 0,
    /** Ошибок X2 за сессию. */
    val x2Errors: Int = 0,
    /** Прошло с начала сессии, мс. */
    val elapsedMs: Long = 0L,
)

/** Маркеры строки состояния сессии (в ресурсы переводит экран). */
enum class SessionMessage {
    /** Сессия запущена, идёт генерация. */
    RUNNING,

    /** Терминал Completed: цель (targetFitness) достигнута. */
    TARGET_REACHED,

    /** Терминал Completed: поколения исчерпаны. */
    GENERATIONS_DONE,

    /** Терминал Cancelled: остановлено пользователем — накопленный топ показан. */
    STOPPED,

    /** Ошибка сессии (GenerationEvent.Error): понятная причина + при
     *  частичном итоге (скан-бюджет) накопленный топ. Не «Остановлено»:
     *  отмену и ошибки редуктор различает (P5.3, этапы 6/12). */
    ERROR,

    /** Страховка ViewModel (сбор/сессия прерваны без терминала). */
    INTERRUPTED,
}

/** Маркеры сообщения действия над таблицей топ-5 (в ресурсы переводит экран). */
enum class PinMessage {
    /** «Закрепить»: стратегия добавлена в «Свой список» (OwnList.add). */
    PINNED,

    /** «Закрепить»: строка не прошла валидацию OwnList (add вернул false). */
    PIN_FAILED,

    /** «Отбросить»: строка удалена из локальной таблицы топ-5. */
    DISCARDED,
}

/** Строка таблицы «Топ-5» (§8: строка, fitness, «Закрепить»/«Отбросить»). */
data class UiStrategyRow(
    /** Позиция в таблице (1..5). */
    val position: Int,
    /** Каноническая CLI-строка стратегии — ключ закрепления/отброса. */
    val cli: String,
    /** fitness стратегии [0..1+]. */
    val fitness: Float,
    /** true — стратегия закреплена в «Свой список» (OwnList.add). */
    val pinned: Boolean = false,
)

/** Элемент блока «Важные параметры» (importance [0..1]). */
data class UiParamImportance(val name: String, val importance: Double)

/** Метрики лучшей стратегии для прогресс-баров карточки (из кэша, Шаг 4). */
data class BestMetrics(val https: Float?, val videoStart: Float?)
