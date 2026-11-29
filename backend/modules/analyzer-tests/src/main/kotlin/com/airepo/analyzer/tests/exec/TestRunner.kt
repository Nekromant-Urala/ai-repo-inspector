package com.airepo.analyzer.tests.exec

import com.airepo.analyzer.tests.coverage.CoverageReport
import com.airepo.analyzer.tests.stack.TestStackPlan
import java.nio.file.Path
import java.time.Duration

/** Режим выполнения тестов. */
enum class ExecutionMode {
    AUTO,
    DOCKER,
    LOCAL,
    STATIC_ONLY,
}

/**
 * Раннер тестов в изолированной среде.
 */
interface TestRunner {

    val mode: ExecutionMode
    val name: String
    val priority: Int

    fun isAvailable(): Boolean

    /** Копирует проект в песочницу, выполняет тесты и забирает покрытие. */
    fun run(plan: TestStackPlan, projectRoot: Path): TestRunOutcome

    /** Вариант запуска с внешним ограничением бюджета времени (общий дедлайн критерия). */
    fun run(plan: TestStackPlan, projectRoot: Path, timeoutBudget: Duration?): TestRunOutcome =
        run(plan, projectRoot)
}

/**
 * Результат одного прогона тестов.
 */
data class TestRunOutcome(
    val runner: String,
    val plan: TestStackPlan,
    val exitCode: Int?,
    val timedOut: Boolean,
    val duration: Duration,
    val output: String,
    val coverage: CoverageReport? = null,
    val error: String? = null,
) {
    val succeeded: Boolean get() = error == null && !timedOut && exitCode == 0
}
