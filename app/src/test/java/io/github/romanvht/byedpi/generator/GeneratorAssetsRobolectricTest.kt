package io.github.romanvht.byedpi.generator

import io.github.romanvht.byedpi.generator.constraints.ConstraintRulesSpec
import io.github.romanvht.byedpi.generator.constraints.ConstraintsLoader
import io.github.romanvht.byedpi.generator.constraints.ValidationResult
import io.github.romanvht.byedpi.generator.constraints.WarningKind
import io.github.romanvht.byedpi.generator.space.ParamSpaceLoader
import io.github.romanvht.byedpi.generator.space.ParseOutcome
import io.github.romanvht.byedpi.generator.space.StrategyParamSpace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Интеграционные тесты ЗАГРУЗКИ АССЕТОВ генератора (P7, этап 15):
 * ParamSpaceLoader/ConstraintsLoader читают РЕАЛЬНЫЕ ассеты APK через
 * context.assets (Robolectric + isIncludeAndroidResources) — тот же путь,
 * что в продакшене (buildInputs оркестратора). Чистые тесты (TestSupport)
 * читают те же файлы с диска; здесь фиксируется: ассеты пакуются,
 * читаются Android-путём, спека — v2.1, и «золотой стенд» 52/52 проходит
 * через движок валидации, собранный из ассетов APK.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GeneratorAssetsRobolectricTest {

    private val app get() = RuntimeEnvironment.getApplication()

    /** Пространство и движок — ИЗ АССЕТОВ APK (как в buildInputs). */
    private fun assetSpace(): StrategyParamSpace =
        StrategyParamSpace(ParamSpaceLoader.load(app))

    private fun assetEngine(space: StrategyParamSpace): io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine =
        io.github.romanvht.byedpi.generator.constraints.StrategyConstraintEngine(
            space,
            ConstraintsLoader.load(app),
        )

    @Test
    fun paramSpaceLoadsFromRealAssets_v21() {
        val spec: io.github.romanvht.byedpi.generator.space.ParamSpaceSpec =
            ParamSpaceLoader.load(app)
        assertEquals("2.1", spec.version)
        assertTrue("параметров в спеке не найдено", spec.parameters.isNotEmpty())
    }

    @Test
    fun constraintsLoadFromRealAssets() {
        val rules: ConstraintRulesSpec = ConstraintsLoader.load(app)
        // ассет constraints.yaml парсится; правила непусты (conflicts/mutual)
        assertTrue(rules.mutualExclusions.isNotEmpty())
    }

    @Test
    fun goldenStand52PassesThroughApkAssets() {
        val space = assetSpace()
        val engine = assetEngine(space)
        val failures = TestSupport.all52.mapNotNull { (label, cli) ->
            when (val outcome = space.parseDetailed(cli)) {
                is ParseOutcome.Failure -> "$label: ${outcome.errors.joinToString("; ")}"
                is ParseOutcome.Success -> when (val result = engine.validate(outcome.strategy)) {
                    is ValidationResult.Invalid -> "$label: ${result.reasons.joinToString("; ")}"
                    else -> null
                }
            }
        }
        assertEquals("стенд 52/52 через ассеты APK сломан: $failures", 0, failures.size)
    }

    @Test
    fun contextWarningsAreNotErrors_forLegacy1() {
        // legacy 1 содержит инертные ручки (ttl без fake и пр.) —
        // предупреждения контекста групп НЕ ошибка (контракт Шага 2)
        val space = assetSpace()
        val engine = assetEngine(space)
        val legacy1 = TestSupport.legacy30.first().second
        val outcome = space.parseDetailed(legacy1)
        assertTrue(outcome is ParseOutcome.Success)
        val result = engine.validate((outcome as ParseOutcome.Success).strategy)
        assertTrue(result is ValidationResult.Valid)
        val warnings = (result as ValidationResult.Valid).warnings
        assertTrue(
            "ожидались GROUP_CONTEXT-предупреждения у legacy 1",
            warnings.any { it.kind == WarningKind.GROUP_CONTEXT },
        )
    }
}
