package io.github.romanvht.byedpi.generator.orchestrator

import io.github.romanvht.byedpi.generator.search.X2RunOutcome
import io.github.romanvht.byedpi.generator.search.X2Runner
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Сериализованный фасад X2-прогонов генератора (этап 2, K1a).
 *
 * Проблема (K1a, idea.md): нативная сессия — ОДНА на `:native`-процесс
 * ([io.github.romanvht.byedpi.services.NativeSession]); параллельные
 * X2-прогоны к одному NativeSession ломают друг друга (ответы уходят
 * последнему клиенту, остальные падают по таймауту, а их `stop()` убивает
 * общий процесс — см. этап 3). Поэтому:
 *
 * - [run] сериализует вызовы общим на ПРОЦЕСС мьютексом [X2_GATE]:
 *   две сессии/две Activity не получат два одновременных X2-прогона
 *   независимо от того, чей экземпляр раннера их запустил;
 * - боевой вызов X2 вынесен во внедряемую suspend-функцию [benchmark]
 *   (prod — DiagnosticsEngine-фасад [GeneratorOrchestrator]; JVM-тесты
 *   подставляют медленный фейк и проверяют max concurrent == 1).
 *
 * Реальный параллелизм вернётся ТОЛЬКО с пулом независимых движков
 * (отдельные порты/процессы с независимым `processStarted`) — не в этих
 * этапах; до тех пор [X2Runner]-вызовы через этот класс всегда строго
 * последовательны.
 */
internal class FacadeX2Runner(
    /**
     * Боевой вызов X2-прогона стратегии ([cli] — канонический CLI с
     * плейсхолдером {sni}). Контракт — как у [X2Runner.run]: null —
     * ошибка/несостоявшийся прогон → fitness 0.0, поиск продолжается.
     */
    private val benchmark: suspend (cli: String) -> X2RunOutcome?,
) : X2Runner {

    override suspend fun run(cli: String): X2RunOutcome? = X2_GATE.withLock {
        benchmark(cli)
    }

    companion object {
        /**
         * Шлюз X2-прогонов, ОБЩИЙ на процесс (K1a): singleton гарантирует
         * сериализацию и между экземплярами раннера (сервис + Activity,
         * пересозданная сессия). Держится ТОЛЬКО на время прогона — не на
         * всю сессию генерации (между прогонами шлюз свободен).
         */
        private val X2_GATE = Mutex()
    }
}
