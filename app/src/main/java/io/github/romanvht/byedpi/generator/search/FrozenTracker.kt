package io.github.romanvht.byedpi.generator.search

/**
 * Трекер «заморозки» параметров (master-promt_v2 §6): параметр считается
 * FROZEN, если его importance < [threshold] [generations] поколения ПОДРЯД
 * (счётчик сбрасывается при importance ≥ threshold). Выделен в отдельный
 * класс для прямого юнит-тестирования правила «три поколения подряд».
 *
 * Обновление происходит после каждой оценки важности поколения;
 * «подряд» означает: пропуски (поколение без оценки) счётчик НЕ сбрасывают,
 * но и не наращивают — наращивает только появление importance < порога.
 */
internal class FrozenTracker(
    private val generations: Int = FROZEN_GENERATIONS,
    private val threshold: Double = FROZEN_THRESHOLD,
) {
    private val counts = HashMap<String, Int>()

    /** Обновление по важностям очередного поколения. */
    fun update(importance: Map<String, Double>) {
        for ((name, imp) in importance) {
            if (imp < threshold) {
                counts[name] = (counts[name] ?: 0) + 1
            } else {
                counts.remove(name)
            }
        }
    }

    /** Параметры, достигшие [generations] подряд. */
    fun frozen(): Set<String> = counts.filterValues { it >= generations }.keys

    /**
     * Восстановление заморозки при возобновлении сессии (K5b, этап 8):
     * замороженные на момент прерывания параметры считаются на пороге —
     * заморозка действует минимум до следующего обновления важностей
     * (после первого восстановленного поколения трекер продолжит счёт по
     * фактическим важностям).
     */
    fun restore(frozen: Set<String>) {
        for (name in frozen) counts[name] = generations
    }

    private companion object {
        const val FROZEN_GENERATIONS = 3
        const val FROZEN_THRESHOLD = 0.05
    }
}
