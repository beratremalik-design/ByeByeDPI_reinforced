package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.search.SearchConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты [GenerationParams.fromPrefs] (P5, этап 14): дефолты при
 * отсутствии ключей, зажим в границы §5, битые значения → дефолт.
 * Чистая функция — Android-SharedPreferences не нужен.
 */
class GenerationParamsPrefsTest {

    @Test
    fun `отсутствующие ключи - дефолты`() {
        val params = GenerationParams.fromPrefs { null }
        assertEquals(GenerationParams(), params)
    }

    @Test
    fun `валидные значения - применяются`() {
        val params = GenerationParams.fromPrefs { key ->
            when (key) {
                GenerationParams.PREF_POPULATION -> "10"
                GenerationParams.PREF_GENERATIONS -> "7"
                GenerationParams.PREF_MUTATION -> "0.15"
                GenerationParams.PREF_CROSSOVER -> "0.4"
                GenerationParams.PREF_ELITISM -> "3"
                GenerationParams.PREF_TARGET -> "0.7"
                else -> null
            }
        }
        assertEquals(10, params.populationSize)
        assertEquals(7, params.generations)
        assertEquals(0.15, params.mutationRate, 1e-9)
        assertEquals(0.4, params.crossoverRate, 1e-9)
        assertEquals(3, params.elitism)
        assertEquals(0.7f, params.targetFitness, 1e-6f)
    }

    @Test
    fun `вне границ - зажим в границы`() {
        val params = GenerationParams.fromPrefs { key ->
            when (key) {
                GenerationParams.PREF_POPULATION -> "3"      // < 8 → 8
                GenerationParams.PREF_GENERATIONS -> "99"    // > 15 → 15
                GenerationParams.PREF_MUTATION -> "0.9"      // > 0.3 → 0.3
                GenerationParams.PREF_CROSSOVER -> "0.01"    // < 0.1 → 0.1
                GenerationParams.PREF_ELITISM -> "0"         // < 1 → 1
                GenerationParams.PREF_TARGET -> "5"          // > 1 → 1
                else -> null
            }
        }
        assertEquals(SearchConfig.POP_MIN, params.populationSize)
        assertEquals(SearchConfig.GEN_MAX, params.generations)
        assertEquals(SearchConfig.MUT_MAX, params.mutationRate, 1e-9)
        assertEquals(SearchConfig.CRX_MIN, params.crossoverRate, 1e-9)
        assertEquals(SearchConfig.ELITE_MIN, params.elitism)
        assertEquals(1f, params.targetFitness, 1e-6f)
        // Зажатая конфигурация проходит require-границыSearchConfig.
        assertTrue(params.populationSize in SearchConfig.POP_MIN..SearchConfig.POP_MAX)
    }

    @Test
    fun `битые значения - дефолты`() {
        val params = GenerationParams.fromPrefs { key ->
            when (key) {
                GenerationParams.PREF_POPULATION -> "abc"
                GenerationParams.PREF_GENERATIONS -> ""
                GenerationParams.PREF_MUTATION -> "not-a-number"
                GenerationParams.PREF_CROSSOVER -> "0,5"     // запятая — битое
                GenerationParams.PREF_ELITISM -> "2.5"
                GenerationParams.PREF_TARGET -> "-1"          // зажим → 0
                else -> null
            }
        }
        assertEquals(SearchConfig.DEFAULT_POPULATION, params.populationSize)
        assertEquals(SearchConfig.DEFAULT_GENERATIONS, params.generations)
        assertEquals(SearchConfig.DEFAULT_MUTATION, params.mutationRate, 1e-9)
        assertEquals(SearchConfig.DEFAULT_CROSSOVER, params.crossoverRate, 1e-9)
        assertEquals(SearchConfig.DEFAULT_ELITISM, params.elitism)
        assertEquals(0f, params.targetFitness, 1e-6f)
    }
}
