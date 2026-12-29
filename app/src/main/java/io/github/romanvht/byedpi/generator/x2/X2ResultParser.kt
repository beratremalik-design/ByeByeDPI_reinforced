package io.github.romanvht.byedpi.generator.x2

/**
 * Regex-парсер текстовых отчётов X2 → [X2Result]
 * (master-promt_v2 «АРХИТЕКТУРА» §3; формат сверен с кодом отчёта —
 * DiagnosticsEngine.appendChecks/runX2Single/runX2FullPack @ 669cd66 —
 * и с реальными отчётами пользователя, фикстуры Шага 3).
 *
 * Входы:
 * - [parse] — текст runX2Single (одна стратегия, 1–2 прогона: «— Стратегия
 *   X — запуск N —» / «— Своя стратегия — запуск N —»); все блоки прогонов
 *   отчёта относятся к одной стратегии.
 * - [parsePack] — текст runX2FullPack (30 стратегий × 2 прогона); возвращает
 *   Map «метка стратегии → результат». rawLog каждого результата — только
 *   блоки ЭТОЙ стратегии (87-КБ отчёт пака не дублируется 30 раз).
 *
 * ЧТО ПАРСИТСЯ (секции одного прогона):
 * - «Балл: X/Y; медиана: M мс; общее время: …» — чекер (X, Y, M). Присутствует
 *   в ОБЕИХ форматах (в fullpack заголовок «— Чекер —» не печатается, но
 *   строка Балл есть) — источник https/pass1/pass2/latencyMs. Требовать
 *   заголовок «— Чекер —» нельзя (пак его не содержит).
 * - «— Проба старта видео (6 доменов) —» + строка
 *   «site: OK (N мс); site: FAIL (N мс); …» — источник videoStart (ΣOK/N).
 *   Строка-подсказка «→ youtubei не отвечает…» (fmtCheck-вер дикты) игнорируется.
 * - «— DNS (резолв устройства) —» + «медиана резолва: M мс (…)» — источник
 *   dnsMedianMs. В fullpack секций пробы/DNS нет → null (partial=true —
 *   честно: прогон пака беднее полного X2).
 *
 * ЧТО ИГНОРИРУЕТСЯ:
 * - «— Напрямую (мимо обхода), 3 домена —» — идёт ДО первого прогона, в блок
 *   не попадает; его строки «site: OK/FAIL (N мс)» выглядят как строки пробы,
 *   поэтому парсинг пробы ограничен строкой СРАЗУ ПОСЛЕ заголовка секции.
 * - «— Сравнение прогонов (адаптация ТСПУ) —» и вердикты «→ …» — pass1/pass2
 *   берутся из строк Балл самих прогонов, а не из сводки.
 * - Списки «Сбои: …» и per-site «site: ok/total, N мс» — для fitness не нужны.
 *
 * ПРЕДСТАВИТЕЛЬНЫЙ ПРОГОН (https/videoStart/dns/latency берутся из него):
 * прогон с МАКСИМАЛЬНЫМ баллом чекера; при равенстве — прогон с МЕНЬШИМ
 * номером. РЕШЕНИЕ зафиксировано (ЖУРНАЛ S3):
 * 1) согласовано с D-5/1 ОВ-4 (best-of-two в packScores полного пака);
 * 2) математически base(best)·(0.5+0.5·stability) = (best+worst)/2, т.е.
 *    при равных весах эквивалентно УСРЕДНЕНИЮ двух прогонов — менее удачный
 *    прогон не теряется, но и не доминирует (см. FitnessCalculatorTest);
 * 3) медиана/проба/DNS «худшего» прогона в fitness не попадают —
 *    непроизводительный прогон (первое рукопожатие, прогрев TLS) не портит
 *    оценку, стабильность учитывается фактором (0.5+0.5·stability).
 *
 * Числа в отчёте печатаются в русской локали («11,1 с») — парсер берёт
 * только целые (балл/медиана/мс), дробные не нужны; где дробное может
 * понадобиться позже — перепарсить с заменой ',' на '.'.
 *
 * ВАЖНО (K2, этап 5): регулярки жёстко зашиты на РУССКИЙ текст отчёта —
 * при не-русской локали приложения отчёт собирается через локализованные
 * строки и НЕ парсится (https = null). ГЕНЕРАТОР ЭТОТ ПАРСЕР НЕ
 * ИСПОЛЬЗУЕТ: боевой путь — структурированный бенчмарк
 * ([io.github.romanvht.byedpi.utility.DiagnosticsEngine.runX2Benchmark])
 * с общей сборкой чисел через [X2ResultAssembler] (тест паритета —
 * X2ResultAssemblerTest). Парсер оставлен для тестов/совместимости и
 * разбора РУССКИХ отчётов (фикстуры/диагностика).
 */
object X2ResultParser {

    // ---------------------------------------------------------------- regex

    /** «— Стратегия A1 — запуск 1 —» / «— Своя стратегия — запуск 1 —». */
    private val RUN_HEADER = Regex(
        """(?m)^\s*—\s*(?:Стратегия\s+(.+?)|Своя стратегия)\s*—\s*запуск\s+(\d+)\s*—\s*$"""
    )

    /** «Балл: 26/27; медиана: 505 мс; общее время: 3,5 с». */
    private val SCORE_LINE = Regex(
        """Балл:\s*(\d+)\s*/\s*(\d+)\s*;\s*медиана:\s*(\d+)\s*мс"""
    )

    /** «— Проба старта видео (6 доменов) —». */
    private val PROBE_HEADER = Regex("""(?m)^\s*—\s*Проба старта видео[^—]*—\s*$""")

    /** «— DNS (резолв устройства) —». */
    private val DNS_HEADER = Regex("""(?m)^\s*—\s*DNS[^—]*—\s*$""")

    /** «медиана резолва: 6 мс (системный DNS, приложение не участвует)». */
    private val DNS_MEDIAN = Regex("""медиана резолва:\s*(\d+)\s*мс""")

    /** Элемент пробы: «youtubei.googleapis.com: OK (435 мс)». */
    private val PROBE_ENTRY = Regex("""([^;:]+):\s*(OK|FAIL)\s*\((\d+)\s*мс\)""")

    /** ERROR-строка прогона в fullpack (исключение теста стратегии). */
    private const val ERROR_PREFIX = "ERROR:"

    // ---------------------------------------------------------------- API

    /** Разбор отчёта runX2Single: все прогоны отчёта = одна стратегия. */
    fun parse(report: String): X2ParseResult {
        val blocks = splitRunBlocks(report)
        return assemble(blocks, rawLog = report)
    }

    /**
     * Разбор отчёта runX2FullPack: Map «метка стратегии → результат»
     * (порядок меток — порядок появления в отчёте, LinkedHashMap).
     */
    fun parsePack(report: String): Map<String, X2ParseResult> {
        class Entry {
            val blocks = mutableListOf<RunBlock>()
            val rawLog = StringBuilder()
        }
        val byLabel = LinkedHashMap<String, Entry>()
        splitRunBlocksWithText(report).forEach { (block, text) ->
            val entry = byLabel.getOrPut(block.label) { Entry() }
            entry.blocks.add(block)
            entry.rawLog.append(text) // rawLog стратегии = её блоки прогонов целиком
        }
        return byLabel.mapValues { (_, entry) ->
            assemble(entry.blocks, rawLog = entry.rawLog.toString())
        }
    }

    // ------------------------------------------------------------- внутреннее

    private data class RunBlock(
        val label: String,
        val runNo: Int,
        val text: String,
        val score: Int?,
        val total: Int?,
        val medianMs: Long?,
        val probeOk: Int?,
        val probeTotal: Int?,
        val dnsMedianMs: Long?,
        val problems: List<String>,
    )

    /** Список блоков прогонов: заголовок «— … запуск N —» + текст до следующего. */
    private fun splitRunBlocks(report: String): List<RunBlock> =
        splitRunBlocksWithText(report).map { it.first }

    private fun splitRunBlocksWithText(report: String): List<Pair<RunBlock, String>> {
        val headers = RUN_HEADER.findAll(report).toList()
        if (headers.isEmpty()) return emptyList()
        val blocks = mutableListOf<Pair<RunBlock, String>>()
        for (i in headers.indices) {
            val h = headers[i]
            val label = h.groupValues[1].ifBlank { "Своя стратегия" }
            val runNo = h.groupValues[2].toIntOrNull() ?: continue
            // Блок — С СТРОКИ заголовка (включая её): rawLog стратегии пака
            // остаётся репрезентативным куском отчёта (метки запусков внутри).
            val start = report.lastIndexOf('\n', h.range.first) + 1
            val end = if (i + 1 < headers.size) {
                report.lastIndexOf('\n', headers[i + 1].range.first) + 1
            } else {
                report.length
            }
            val text = report.substring(start, end)
            blocks.add(parseRun(label, runNo, text) to text)
        }
        return blocks
    }

    /** Разбор секций ОДНОГО прогона (текст между заголовками запусков). */
    private fun parseRun(label: String, runNo: Int, text: String): RunBlock {
        val problems = mutableListOf<String>()
        val runPrefix = "прогон $runNo: "

        // --- чекер: строка «Балл: X/Y; медиана: M мс» (или ERROR fullpack) ---
        var score: Int? = null
        var total: Int? = null
        var medianMs: Long? = null
        if (text.contains(ERROR_PREFIX)) {
            problems.add(runPrefix + "прогон упал с ошибкой (ERROR в отчёте)")
        }
        SCORE_LINE.find(text)?.let { m ->
            score = m.groupValues[1].toIntOrNull()
            total = m.groupValues[2].toIntOrNull()
            medianMs = m.groupValues[3].toLongOrNull()
            if (score == null || total == null || medianMs == null) {
                problems.add(runPrefix + "не удалось разобрать строку Балла")
            }
        } ?: run {
            if (!text.contains(ERROR_PREFIX)) {
                problems.add(runPrefix + "нет строки «Балл: …» (секция чекера)")
            }
        }

        // --- проба старта видео: строка СРАЗУ ПОСЛЕ заголовка секции ---
        var probeOk: Int? = null
        var probeTotal: Int? = null
        PROBE_HEADER.find(text)?.let { pm ->
            val after = text.substring(pm.range.last + 1)
            val entriesLine = after.lineSequence()
                .firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("→") }
            if (entriesLine == null) {
                problems.add(runPrefix + "секция пробы старта видео пуста")
            } else {
                val entries = PROBE_ENTRY.findAll(entriesLine).toList()
                if (entries.isEmpty()) {
                    problems.add(runPrefix + "битая строка пробы старта видео")
                } else {
                    probeOk = entries.count { it.groupValues[2] == "OK" }
                    probeTotal = entries.size
                }
            }
        } // секции может не быть (fullpack) — это не ошибка прогона

        // --- DNS: медиана резолва ---
        var dnsMedianMs: Long? = null
        DNS_HEADER.find(text)?.let { dm ->
            dnsMedianMs = DNS_MEDIAN.find(text.substring(dm.range.last + 1))
                ?.groupValues?.get(1)?.toLongOrNull()
            if (dnsMedianMs == null) {
                problems.add(runPrefix + "секция DNS без строки «медиана резолва»")
            }
        }

        return RunBlock(
            label = label, runNo = runNo, text = text,
            score = score, total = total, medianMs = medianMs,
            probeOk = probeOk, probeTotal = probeTotal,
            dnsMedianMs = dnsMedianMs, problems = problems,
        )
    }

    /**
     * Сборка X2Result из блоков прогонов одной стратегии — ЕДИНЫЕ правила
     * с генераторным путём: числа блоков передаются в [X2ResultAssembler]
     * (K2, этап 5 — парсер и структурированный бенчмарк не расходятся).
     */
    private fun assemble(blocks: List<RunBlock>, rawLog: String): X2ParseResult =
        X2ResultAssembler.assemble(
            runs = blocks.map { b ->
                X2ResultAssembler.RunData(
                    runNo = b.runNo,
                    score = b.score,
                    total = b.total,
                    medianMs = b.medianMs,
                    probeOk = b.probeOk,
                    probeTotal = b.probeTotal,
                    dnsMedianMs = b.dnsMedianMs,
                    problems = b.problems,
                )
            },
            rawLog = rawLog,
        )

}
