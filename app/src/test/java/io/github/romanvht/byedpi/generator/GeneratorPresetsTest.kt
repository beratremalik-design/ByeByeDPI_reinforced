package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.orchestrator.GenerationParams
import io.github.romanvht.byedpi.generator.search.SearchConfig
import io.github.romanvht.byedpi.generator.ui.GeneratorPresets
import io.github.romanvht.byedpi.generator.ui.GeneratorSettingsValidation
import io.github.romanvht.byedpi.generator.x2.FitnessCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Тесты пресетов и валидации настроек генератора (P5, этап 14) — чистый
 * JVM. Пресеты «Быстро/Стандарт/Тщательно» задают параметры поиска в
 * границах [SearchConfig]; [GenerationParams.fromPrefs] читает их без
 * молчаливого перезажима. Валидация ввода ([GeneratorSettingsValidation
 * .normalized]) зажимает в те же границы, что читает Android-слой при
 * старте сессии; битое значение — null (UI отклоняет правку).
 */
class GeneratorPresetsTest {

    // ------------------------------------------------------------ пресеты

    @Test
    fun allPresetsApplyThroughFromPrefs() {
        val expected = mapOf(
            GeneratorPresets.FAST to GenerationParams(
                populationSize = 8, generations = 5,
                mutationRate = 0.1, crossoverRate = 0.1,
                elitism = 1, targetFitness = 0.7f,
            ),
            GeneratorPresets.STANDARD to GenerationParams(
                populationSize = 12, generations = 10,
                mutationRate = 0.2, crossoverRate = 0.3,
                elitism = 2, targetFitness = 0.85f,
            ),
            GeneratorPresets.THOROUGH to GenerationParams(
                populationSize = 16, generations = 15,
                mutationRate = 0.3, crossoverRate = 0.5,
                elitism = 4, targetFitness = 0.9f,
            ),
        )
        for (preset in GeneratorPresets.ALL) {
            val params = GenerationParams.fromPrefs { key ->
                GeneratorPresets.searchParams(preset)[key]
            }
            assertEquals("пресет $preset", expected[preset], params)
        }
    }

    @Test
    fun unknownPresetFallsBackToDefaults() {
        val params = GenerationParams.fromPrefs { key ->
            GeneratorPresets.searchParams("no-such-preset")[key]
        }
        assertEquals(GenerationParams(), params)
    }

    // --------------------------------------------------------- валидация

    @Test
    fun normalizedClampsIntoBounds() {
        assertEquals("16", GeneratorSettingsValidation.normalized(
            GenerationParams.PREF_POPULATION, "20"))
        assertEquals("8", GeneratorSettingsValidation.normalized(
            GenerationParams.PREF_POPULATION, "1"))
        assertEquals("0.3", GeneratorSettingsValidation.normalized(
            GenerationParams.PREF_MUTATION, "0.7"))
        assertEquals("365", GeneratorSettingsValidation.normalized(
            io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_TTL_DAYS, "9999"))
        assertEquals("2.0", GeneratorSettingsValidation.normalized(
            FitnessCalculator.PREF_W_HTTPS, "5.0"))
    }

    @Test
    fun normalizedAcceptsValidValues() {
        assertEquals("12", GeneratorSettingsValidation.normalized(
            GenerationParams.PREF_POPULATION, "12"))
        assertEquals("0.85", GeneratorSettingsValidation.normalized(
            GenerationParams.PREF_TARGET, "0.85"))
        // Float.toString: нижняя граница нормализуется к «0.0»
        assertEquals("0.0", GeneratorSettingsValidation.normalized(
            GenerationParams.PREF_TARGET, "0"))
    }

    @Test
    fun normalizedRejectsGarbage() {
        for (raw in listOf("", "abc", "12,5", "1.2.3", "  ")) {
            assertNull("ввод «$raw» должен отклоняться",
                GeneratorSettingsValidation.normalized(GenerationParams.PREF_POPULATION, raw))
        }
    }

    @Test
    fun editableKeysCoverAllPrefSources() {
        val keys = GeneratorSettingsValidation.EDITABLE_KEYS.toSet()
        for (key in listOf(
            GenerationParams.PREF_POPULATION, GenerationParams.PREF_GENERATIONS,
            GenerationParams.PREF_MUTATION, GenerationParams.PREF_CROSSOVER,
            GenerationParams.PREF_ELITISM, GenerationParams.PREF_TARGET,
            FitnessCalculator.PREF_W_HTTPS, FitnessCalculator.PREF_W_VIDEO,
            FitnessCalculator.PREF_LATENCY_LAMBDA, FitnessCalculator.PREF_STABILITY_FLOOR,
            io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_TTL_DAYS,
            io.github.romanvht.byedpi.generator.cache.StrategyCache.PREF_CACHE_MIN_FITNESS,
        )) {
            assertTrue("ключ $key не покрыт EDITABLE_KEYS", key in keys)
        }
        assertEquals(12, keys.size)
        // пресеты правят ТОЛЬКО параметры поиска (не веса/кэш)
        val searchOnly = GeneratorPresets.searchParams(GeneratorPresets.FAST).keys
        assertTrue(searchOnly.all { it.startsWith("byedpi_gen_") })
        assertFalse(FitnessCalculator.PREF_W_HTTPS in searchOnly)
    }

    @Test
    fun presetValuesAreNormalizedAsIs() {
        // Значения пресетов валидны без зажима: normalized(key, v) == v
        for (preset in GeneratorPresets.ALL) {
            for ((key, value) in GeneratorPresets.searchParams(preset)) {
                assertEquals("пресет $preset, $key",
                    value, GeneratorSettingsValidation.normalized(key, value))
                assertNotNull(value)
            }
        }
    }

    @Test
    fun defaultsCoverEditableKeysAndMatchStandardPreset() {
        assertEquals(
            GeneratorSettingsValidation.EDITABLE_KEYS.toSet(),
            GeneratorSettingsValidation.DEFAULTS.keys,
        )
        for ((key, value) in GeneratorSettingsValidation.DEFAULTS) {
            assertEquals("дефолт $key", value, GeneratorSettingsValidation.normalized(key, value))
        }
        for ((key, value) in GeneratorPresets.searchParams(GeneratorPresets.STANDARD)) {
            assertEquals("дефолт поиска $key", value, GeneratorSettingsValidation.DEFAULTS[key])
        }
    }
}
