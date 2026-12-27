package io.github.romanvht.byedpi.generator.importance

import io.github.romanvht.byedpi.generator.space.DesyncGroup
import io.github.romanvht.byedpi.generator.space.ParamSpaceSpec
import io.github.romanvht.byedpi.generator.space.Strategy
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * ParameterImportanceEstimator (master-promt_v2 «АРХИТЕКТУРА» §6,
 * нюансы_v2.md п. 12): оценка ВАЖНОСТИ параметров по данным сессии —
 * ансамбль ТРЁХ метрик связи «признак → fitness»:
 *
 * 1. point-biserial корреляция (бинарный признак «параметр присутствует»
 *    против fitness; эквивалент Pearson между бинарным x и непрерывным y);
 * 2. нормированная взаимная информация MI/NMI (бинарный признак против
 *    fitness, дискретизированного на 3 бина по тертилям рангов);
 * 3. Spearman (ранговая корреляция признака «число вхождений» против
 *    fitness — монотонный сигнал количества).
 *
 * ПРИЗНАКИ (нюансы п. 12, выбор зафиксирован): по каждому имени параметра
 * ДВЕ фичи — «наличие» (0/1) и «число вхождений»; для каждой метрики
 * считается ОБА признака, в один score метрики агрегируются как
 * max(|score_наличие|, |score_число|) — сигнал может нести любой из двух
 * (наличие коррелирует точечно, число — с multi-опциями вроде split).
 *
 * ВАЖНОСТЬ ПО ВХОЖДЕНИЯМ НА УРОВНЕ ИМЕНИ ПАРАМЕТРА (уточнение v2): все
 * вхождения multi-параметра (split/-s, disorder/-d, …) агрегируются ЦЕЛИКОМ
 * — «split целиком, а не каждое -s»; вхождение = ParamEntry модели, авто
 * (граница группы -A) учитывается как вхождение параметра "auto" (наличие =
 * группа с профилем, число = число групп с профилем).
 *
 * АНСАМБЛЬ: по каждой метрике параметры ранжируются (ранг 1 = самый
 * сильный score; равные score — СРЕДНИЙ ранг), важность = нормировка
 * СРЕДНЕГО РАНГА по трём метрикам в [0..1]:
 * importance = (N − avgRank) / max(1, N − 1) — лучший 1.0, худший 0.0.
 *
 * ДОВЕРИЕ: lowConfidence = true, если выборка n < [lowConfidenceThreshold]
 * (master-promt §6: n < 2·population). Порог передаёт EvolutionarySearch
 * (2 · populationSize). Оценки НЕ сохраняются между сессиями (п. 12) —
 * состояние выборки накапливает EvolutionarySearch в памяти сессии и
 * передаёт сюда целиком.
 *
 * МЕТРИКИ ЧИСТЫЕ (без Android/корутин) — тестируемые на JVM.
 */
class ParameterImportanceEstimator(
    /** Источник имён/структуры параметров (источник истины — YAML). */
    private val spec: ParamSpaceSpec,
) {

    /**
     * Статистики одного параметра в одной стратегии (фичи для метрик).
     *
     * @param presence 1.0, если параметр присутствует в стратегии (любое
     *        вхождение: глобал/группа/профиль -A), иначе 0.0;
     * @param count число вхождений (multi — несколько ParamEntry).
     */
    data class FeatureStats(val presence: Double, val count: Double)

    /** Один образец для оценки: фичи стратегии + её fitness. */
    data class Sample(val features: Map<String, FeatureStats>, val fitness: Double)

    /**
     * Отчёт оценки: важности по именам параметров + флаг доверия.
     *
     * @param importance [0..1] по каждому имени, присутствующему хотя бы в
     *        одном образце выборки (отсутствующие нигде параметры оценки
     *        не имеют — их сигнал неизвестен; EvolutionarySearch мутирует их
     *        с минимальным полом веса);
     * @param lowConfidence true, если n < порога доверия (n < 2·population).
     */
    data class ImportanceReport(
        val importance: Map<String, Double>,
        val lowConfidence: Boolean,
    )

    /**
     * Оценка важности по выборке сессии. Выборка — ВСЕ уникальные
     * стратегии, оцененные в сессии (накопление — EvolutionarySearch).
     * При n < 2 (нет данных или одна точка) — пустой отчёт с
     * lowConfidence=true (важностей нет — сигнала ещё нет; мутации
     * идут с полом веса).
     */
    fun estimate(
        samples: List<Sample>,
        lowConfidenceThreshold: Int,
    ): ImportanceReport {
        if (samples.size < 2) {
            return ImportanceReport(emptyMap(), lowConfidence = true)
        }
        val names = LinkedHashSet<String>()
        samples.forEach { s -> names.addAll(s.features.keys) }
        if (names.isEmpty()) {
            return ImportanceReport(emptyMap(), lowConfidence = samples.size < lowConfidenceThreshold)
        }

        val y = samples.map { it.fitness }
        val scores = LinkedHashMap<String, Triple<Double, Double, Double>>() // name → (pb, mi, sp)
        for (name in names) {
            val presence = samples.map { (it.features[name]?.presence ?: 0.0) }
            val counts = samples.map { (it.features[name]?.count ?: 0.0) }
            val pb = maxOf(
                abs(pointBiserial(presence, y)),
                abs(pointBiserial(counts, y)),
            )
            val mi = maxOf(
                abs(normalizedMutualInformation(presence, y)),
                abs(normalizedMutualInformation(counts, y)),
            )
            val sp = maxOf(
                abs(spearman(presence, y)),
                abs(spearman(counts, y)),
            )
            scores[name] = Triple(pb, mi, sp)
        }

        // Ранжирование по каждой метрике (1 = сильнее; равные — средний ранг).
        val rankPb = ranksDescending(scores.mapValues { it.value.first })
        val rankMi = ranksDescending(scores.mapValues { it.value.second })
        val rankSp = ranksDescending(scores.mapValues { it.value.third })

        val n = names.size
        val importance = LinkedHashMap<String, Double>()
        for (name in names) {
            val avg = (rankPb.getValue(name) + rankMi.getValue(name) + rankSp.getValue(name)) / 3.0
            importance[name] = (n - avg) / maxOf(1.0, (n - 1).toDouble())
        }
        return ImportanceReport(
            importance = importance,
            lowConfidence = samples.size < lowConfidenceThreshold,
        )
    }

    // -------------------------------------------------- извлечение фичей

    /**
     * Фичи стратегии: имя → (наличие, число вхождений) по ВСЕМ контейнерам
     * (глобалы + вхождения групп + профили -A как вхождения "auto").
     * ВАЖНОСТЬ НА УРОВНЕ ИМЕНИ — split целиком (все -s вхождения вместе),
     * не каждое -s отдельно (уточнение v2, нюансы п. 12).
     */
    fun extractFeatures(strategy: Strategy): Map<String, FeatureStats> {
        val counts = LinkedHashMap<String, Int>()
        fun bump(name: String) {
            counts[name] = (counts[name] ?: 0) + 1
        }
        for (e in strategy.globals) bump(e.name)
        for (g in strategy.groups) {
            if (g.autoProfile != null) bump(AUTO_NAME)
            for (e in g.entries) bump(e.name)
        }
        return counts.mapValues { (name, c) ->
            FeatureStats(
                presence = if (c > 0) 1.0 else 0.0,
                count = c.toDouble(),
            )
        }
    }

    // --------------------------------------------------------- метрики

    /**
     * Point-biserial корреляция бинарного x с непрерывным y (эквивалент
     * Pearson — численно совпадает). Постоянные ряды → 0.0.
     */
    internal fun pointBiserial(x: List<Double>, y: List<Double>): Double =
        pearson(x, y)

    /**
     * Нормированная взаимная информация бинарного x и y, дискретизированного
     * на 3 бина по тертилям рангов. NMI = MI / min(H(x), H(y)) ∈ [0..1];
     * вырожденные ряды (постоянный x или y) → 0.0.
     */
    internal fun normalizedMutualInformation(x: List<Double>, y: List<Double>): Double {
        val n = x.size
        if (n == 0 || y.size != n) return 0.0
        val px1 = x.count { it > 0.0 }.toDouble() / n
        if (px1 == 0.0 || px1 == 1.0) return 0.0 // постоянный x — сигнала нет
        val yBins = tercileBins(y)
        if (yBins.toSet().size < 2) return 0.0 // постоянный y — H(y)=0
        val hx = entropy(doubleArrayOf(px1, 1.0 - px1))
        val joint = Array(2) { DoubleArray(3) }
        for (i in 0 until n) {
            joint[if (x[i] > 0.0) 1 else 0][yBins[i]] += 1.0 / n
        }
        val py = DoubleArray(3)
        for (b in 0 until 3) {
            py[b] = joint[0][b] + joint[1][b]
        }
        val hy = entropy(py)
        var mi = 0.0
        for (xi in 0 until 2) {
            val pxi = joint[xi].sum()
            for (b in 0 until 3) {
                val pxy = joint[xi][b]
                if (pxy > 0.0 && pxi > 0.0 && py[b] > 0.0) {
                    mi += pxy * ln(pxy / (pxi * py[b]))
                }
            }
        }
        val hmin = minOf(hx, hy)
        return if (hmin <= 0.0) 0.0 else (mi / hmin).coerceIn(0.0, 1.0)
    }

    /**
     * Spearman: ранги (равные — средний ранг) + Pearson по рангам.
     * Постоянные ряды → 0.0.
     */
    internal fun spearman(x: List<Double>, y: List<Double>): Double =
        pearson(averageRanks(x), averageRanks(y))

    /** Pearson r; нулевая дисперсия любого ряда → 0.0 (сигнала нет). */
    internal fun pearson(x: List<Double>, y: List<Double>): Double {
        val n = x.size
        if (n < 2 || y.size != n) return 0.0
        val mx = x.sum() / n
        val my = y.sum() / n
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for (i in 0 until n) {
            val dx = x[i] - mx
            val dy = y[i] - my
            sxy += dx * dy
            sxx += dx * dx
            syy += dy * dy
        }
        if (sxx <= 0.0 || syy <= 0.0) return 0.0
        return (sxy / sqrt(sxx * syy)).coerceIn(-1.0, 1.0)
    }

    // -------------------------------------------------- вспомогательные

    /**
     * Ранги по убыванию score (1 = самый большой); равные score — СРЕДНИЙ
     * ранг. Возвращает name → rank.
     */
    private fun ranksDescending(scores: Map<String, Double>): Map<String, Double> {
        val sorted = scores.entries.sortedByDescending { it.value }
        val out = LinkedHashMap<String, Double>(scores.size)
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j < sorted.size && sorted[j].value == sorted[i].value) j++
            val avgRank = (i + 1 + j).toDouble() / 2.0 // средний ранг группы равных
            for (k in i until j) out[sorted[k].key] = avgRank
            i = j
        }
        return out
    }

    /** Ранги по возрастанию (равные — средний ранг), 1-базированные. */
    private fun averageRanks(values: List<Double>): List<Double> {
        val indexed = values.withIndex().sortedBy { it.value }
        val ranks = DoubleArray(values.size)
        var i = 0
        while (i < indexed.size) {
            var j = i
            while (j < indexed.size && indexed[j].value == indexed[i].value) j++
            val avgRank = (i + j + 1).toDouble() / 2.0
            for (k in i until j) ranks[indexed[k].index] = avgRank
            i = j
        }
        return ranks.toList()
    }

    /**
     * Дискретизация y на 3 бина по тертилям рангов. РАВНЫЕ значения всегда
     * попадают в ОДИН бин (бин группы равных определяется её СРЕДНИМ
     * рангом) — искусственное разрывание ties ранговыми границами создало
     * бы ложную структуру (проверено тестом на постоянном ряде). Бины
     * сбалансированы (~n/3) при многих различных значениях.
     */
    private fun tercileBins(y: List<Double>): IntArray {
        val n = y.size
        val order = y.withIndex().sortedBy { it.value }
        val bins = IntArray(n)
        val cut1 = n / 3.0
        val cut2 = 2 * n / 3.0
        var i = 0
        while (i < n) {
            var j = i
            while (j < n && order[j].value == order[i].value) j++
            val midRank = (i + j - 1) / 2.0 // средний ранг группы равных
            val bin = when {
                midRank < cut1 -> 0
                midRank < cut2 -> 1
                else -> 2
            }
            for (k in i until j) bins[order[k].index] = bin
            i = j
        }
        return bins
    }

    private fun entropy(p: DoubleArray): Double {
        var h = 0.0
        for (pi in p) {
            if (pi > 0.0) h -= pi * ln(pi)
        }
        return h // натуральная логарифмическая шкала — достаточно для NMI
    }

    private fun abs(v: Double): Double = if (v < 0.0) -v else v

    private companion object {
        /** Имя параметра -A (граница группы) — совпадает с param_space.yaml. */
        const val AUTO_NAME = "auto"
    }
}
