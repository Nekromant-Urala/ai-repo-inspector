package com.airepo.analyzer.tests.exec

import com.airepo.analyzer.tests.TestsModuleProperties
import com.airepo.analyzer.tests.coverage.CoverageParser
import com.airepo.analyzer.tests.stack.TestStackCatalog
import com.airepo.analyzer.tests.stack.TestStackPlan
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * Резервный запуск тестов прямо на хосте (включается только при `allow-local-execution=true`).
 */
@Component
class LocalTestRunner(
    private val properties: TestsModuleProperties,
    private val coverageParser: CoverageParser,
) : TestRunner {

    override val mode: ExecutionMode = ExecutionMode.LOCAL
    override val name: String = "local"
    override val priority: Int = 10

    override fun isAvailable(): Boolean {
        if (!properties.allowLocalExecution) return false
        val probe = runCatching {
            Sandbox.runCommand(
                command = listOf("sh", "-c", "command -v sh >/dev/null 2>&1 && command -v tar >/dev/null 2>&1"),
                timeout = Duration.ofSeconds(5),
                maxOutputChars = 256,
            )
        }.getOrNull()
        return probe != null && probe.exitCode == 0
    }

    override fun run(plan: TestStackPlan, projectRoot: Path): TestRunOutcome =
        run(plan, projectRoot, timeoutBudget = null)

    override fun run(plan: TestStackPlan, projectRoot: Path, timeoutBudget: Duration?): TestRunOutcome {
        val startedAt = Instant.now()
        if (timeoutBudget != null && (timeoutBudget.isZero || timeoutBudget.isNegative)) {
            return TestRunOutcome(
                runner = name,
                plan = plan,
                exitCode = null,
                timedOut = true,
                duration = Duration.ZERO,
                output = "",
                error = "превышен общий бюджет времени на выполнение тестов",
            )
        }

        val deadline = timeoutBudget?.let { startedAt.plus(it) }
        fun capped(configured: Duration): Duration {
            if (deadline == null) return configured
            val remaining = Duration.between(Instant.now(), deadline)
            return if (remaining < configured) remaining else configured
        }

        var workspace: Path? = null
        var cacheDir: Path? = null
        try {
            cacheDir = Files.createTempDirectory("airepo-local-cache-")
            val cachePath = cacheDir.toAbsolutePath().toString()
            Files.createDirectories(cacheDir.resolve("home"))

            val localPlan = relocateCache(plan, cachePath)
            workspace = Sandbox.prepareWorkspace(projectRoot, localPlan, properties.sandbox)
            val workingDirectory = resolveWorkingDirectory(workspace, localPlan)
            val environment = mapOf(
                "CI" to "true",
                "HOME" to "$cachePath/home",
            ) + localPlan.environment

            localPlan.bootstrapCommands.forEach { command ->
                val stepTimeout = capped(properties.prepareTimeout)
                if (stepTimeout.isZero || stepTimeout.isNegative) return@forEach
                Sandbox.runCommand(
                    command = command,
                    workDirectory = workingDirectory,
                    environment = environment,
                    timeout = stepTimeout,
                    maxOutputChars = properties.sandbox.maxOutputChars,
                )
            }

            val testTimeout = capped(properties.timeout)
            val result = Sandbox.runCommand(
                command = localPlan.testCommand,
                workDirectory = workingDirectory,
                environment = environment,
                timeout = testTimeout,
                maxOutputChars = properties.sandbox.maxOutputChars,
            )

            localPlan.postTestCommands.forEach { command ->
                Sandbox.runCommand(
                    command = command,
                    workDirectory = workingDirectory,
                    environment = environment,
                    timeout = Duration.ofMinutes(2),
                    maxOutputChars = properties.sandbox.maxOutputChars,
                )
            }

            val coverage = coverageParser.parse(localPlan.coverageArtifacts, workspace)

            return TestRunOutcome(
                runner = name,
                plan = plan,
                exitCode = result.exitCode,
                timedOut = result.timedOut,
                duration = Duration.between(startedAt, Instant.now()),
                output = result.output,
                coverage = coverage,
            )
        } catch (error: Exception) {
            return TestRunOutcome(
                runner = name,
                plan = plan,
                exitCode = null,
                timedOut = false,
                duration = Duration.between(startedAt, Instant.now()),
                output = "",
                error = Output.tail("${error.javaClass.simpleName}: ${error.message}", 1_500),
            )
        } finally {
            if (!properties.sandbox.keepWorkspace) {
                workspace?.let { Sandbox.deleteRecursively(it) }
            }
            cacheDir?.let { Sandbox.deleteRecursively(it) }
        }
    }

    private fun relocateCache(plan: TestStackPlan, cachePath: String): TestStackPlan {
        fun replace(value: String): String = value.replace(TestStackCatalog.CACHE_DIR, cachePath)
        return plan.copy(
            bootstrapCommands = plan.bootstrapCommands.map { cmd -> cmd.map(::replace) },
            testCommand = plan.testCommand.map(::replace),
            postTestCommands = plan.postTestCommands.map { cmd -> cmd.map(::replace) },
            injectedFiles = plan.injectedFiles.mapValues { (_, content) -> replace(content) },
            environment = plan.environment.mapValues { (_, value) -> replace(value) },
        )
    }

    private fun resolveWorkingDirectory(workspace: Path, plan: TestStackPlan): Path {
        val normalized = plan.workingDirectory.trim().trim('/')
        if (normalized.isEmpty() || normalized == ".") return workspace
        val directory = workspace.resolve(normalized).normalize()
        if (!directory.startsWith(workspace)) {
            throw SecurityException("Working directory escapes workspace: ${plan.workingDirectory}")
        }
        if (!Files.isDirectory(directory)) {
            throw IllegalStateException("Project directory not found in workspace: ${plan.workingDirectory}")
        }
        return directory
    }
}
