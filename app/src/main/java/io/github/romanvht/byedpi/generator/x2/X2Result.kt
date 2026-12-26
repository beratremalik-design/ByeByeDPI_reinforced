package io.github.romanvht.byedpi.generator.x2

/**
 * Результат X2-прогона ОДНОЙ стратегии в структурном виде
 * (master-promt_v2 «АРХИТЕКТУРА» §3, грилинг_v2_ответы.md B1–B6).
 *
 * Все числовые поля — nullable: отсутствующая секция отчёта даёт null
 * (грилинг B4: «не проверялось» сообщается отсутствием секции; флага
 * tested в отчёте нет). Поле [rawLog] живёт ТОЛЬКО в памяти сессии —
 * в кэш (Шаг 4) не попадает.
 *
 * Состав полей (по реальному формату appendChecks / runX2Single /
 * runX2FullPack, сверен с DiagnosticsEngine.kt @ 669cd66):
 * - [https]  — Σok/Σtotal ЧЕКЕРА (27 доменов) [0..1]; берётся из строки
 *   «Балл: X/Y» представительного прогона (см. KDoc X2ResultParser).
 * - [videoStart] — «Проба старта видео» (6 доменов QuickProbe), Σok/N;
 *   в общий балл чекера НЕ входит (грилинг B5). null в отчётах
 *   runX2FullPack — секция там не запускается.
 * - [dnsMedianMs] — «— DNS —», медиана таймингов резолва устройства;
 *   диагностическое поле, В fitness НЕ входит (грилинг B2/B3).
 * - [latencyMs] — медиана latency чекера представительного прогона
 *   («медиана: X мс» строки Балл); λ-штраф применяется только к ней.
 * - [pass1]/[pass2] — баллы чекера прогона 1/2 (между запусками движок
 *   перезапускается — свежее рукопожатие, грилинг B6).
 * - [stability] — 1 − |s1−s2| / max(s1, s2, 0.001); null, если прогон
 *   один (оценить стабильность не по чему).
 * - [rawLog] — исходный текст отчёта (только в памяти сессии).
 *
 * Поля http/dns/tls/udp-долей из эскиза v1 НЕ реализуемы — их в X2 нет
 * (грилинг B2: только счётчики чекера/пробы + тайминги); НЕ эмулировать.
 */
data class X2Result(
    val https: Float?,
    val videoStart: Float?,
    val dnsMedianMs: Long?,
    val latencyMs: Long?,
    val pass1: Int?,
    val pass2: Int?,
    val stability: Float?,
    val rawLog: String,
)

/**
 * Итог разбора текста отчёта: [result] + флаг [partial] (ЛЮБОЕ из полей
 * прогона отсутствует — чекер/проба/DNS/прогон 2: fitness будет
 * масштабирован или stability не вычислена) + [problems] —
 * человекочитаемые причины (рус., для логов/UI; парсер НИКОГДА не бросает
 * исключение — битый отчёт даёт null-поля и непустой [problems], грилинг
 * B4 + «ошибка парсинга отчёта → partial/0.0» master-promt §9).
 */
data class X2ParseResult(
    val result: X2Result,
    val partial: Boolean,
    val problems: List<String>,
)
