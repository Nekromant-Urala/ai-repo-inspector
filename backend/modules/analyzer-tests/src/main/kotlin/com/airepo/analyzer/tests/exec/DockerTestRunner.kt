package com.airepo.analyzer.tests.exec

import com.airepo.analyzer.tests.TestsModuleProperties
import com.airepo.analyzer.tests.coverage.CoverageParser
import com.airepo.analyzer.tests.coverage.CoverageReport
import com.airepo.analyzer.tests.stack.TestStackPlan
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * Двухфазный изолированный запуск тестов в Docker-контейнере.
 */
@Component
class DockerTestRunner(
    private val properties: TestsModuleProperties,
    private val coverageParser: CoverageParser,
) : TestRunner {

    private val log = LoggerFactory.getLogger(DockerTestRunner::class.java)

    override val mode: ExecutionMode = ExecutionMode.DOCKER
    override val name: String = "docker"
    override val priority: Int = 100

    private data class ProbeCache(val available: Boolean, val checkedAt: Instant)

    @Volatile
    private var availabilityCache: ProbeCache? = null

    private val runLimiter: Semaphore by lazy {
        Semaphore(properties.sandbox.maxConcurrentRuns.coerceAtLeast(1), true)
    }

    override fun isAvailable(): Boolean {
        val sandbox = properties.sandbox
        val ttl = Duration.ofSeconds(sandbox.dockerProbeCacheSeconds.coerceAtLeast(1L))
        val cached = availabilityCache
        if (cached != null && Duration.between(cached.checkedAt, Instant.now()) < ttl) {
            return cached.available
        }

        val result = runCatching {
            Sandbox.runCommand(
                command = listOf(sandbox.dockerBinary, "version", "--format", "{{.Server.Version}}"),
                environment = dockerEnvironment(),
                timeout = Duration.ofSeconds(sandbox.dockerProbeTimeoutSeconds.coerceAtLeast(1L)),
                maxOutputChars = 2_000,
            )
        }.getOrNull()
        val available = result != null && !result.timedOut && result.exitCode == 0
        if (!available) {
            log.info("Docker недоступен — контейнерный запуск тестов будет пропущен")
        }
        availabilityCache = ProbeCache(available, Instant.now())
        return available
    }

    override fun run(plan: TestStackPlan, projectRoot: Path): TestRunOutcome =
        run(plan, projectRoot, timeoutBudget = null)

    override fun run(plan: TestStackPlan, projectRoot: Path, timeoutBudget: Duration?): TestRunOutcome {
        val startedAt = Instant.now()
        if (timeoutBudget != null && (timeoutBudget.isZero || timeoutBudget.isNegative)) {
            return failure(plan, "превышен общий бюджет времени на выполнение тестов", startedAt, timedOut = true)
        }

        try {
            runLimiter.acquire()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return failure(plan, "ожидание слота песочницы прервано", startedAt)
        }

        try {
            return runInsidePermit(plan, projectRoot, startedAt, timeoutBudget)
        } finally {
            runLimiter.release()
        }
    }

    private fun runInsidePermit(
        plan: TestStackPlan,
        projectRoot: Path,
        startedAt: Instant,
        timeoutBudget: Duration?,
    ): TestRunOutcome {
        val sandbox = properties.sandbox
        val image = properties.imageFor(plan)
        val deadline = timeoutBudget?.let { startedAt.plus(it) }

        fun cappedTimeout(configured: Duration): Duration {
            if (deadline == null) return configured
            val remaining = Duration.between(Instant.now(), deadline)
            return if (remaining < configured) remaining else configured
        }

        val tempDir = runCatching { Files.createTempDirectory("airepo-test-docker-") }.getOrElse { error ->
            return failure(plan, "не удалось создать временный каталог: ${error.message}", startedAt)
        }

        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val uploadName = DockerCommandBuilder.resourceName("airepo-upload", suffix)
        val prepareName = DockerCommandBuilder.resourceName("airepo-prep", suffix)
        val testName = DockerCommandBuilder.resourceName("airepo-test", suffix)
        val downloadName = DockerCommandBuilder.resourceName("airepo-download", suffix)
        val workspaceVolume = DockerCommandBuilder.resourceName("airepo-ws", suffix)
        val sharedCache = sandbox.reuseCacheVolumes
        val cacheVolume = if (sharedCache) {
            DockerCommandBuilder.resourceName("airepo-cache", plan.id)
        } else {
            DockerCommandBuilder.resourceName("airepo-cache", suffix)
        }
        var workspace: Path? = null

        try {
            workspace = Sandbox.prepareWorkspace(projectRoot, plan, sandbox)
            val workspaceTar = tempDir.resolve("workspace.tar")
            Sandbox.createTar(workspace, workspaceTar)

            // 1. Копия проекта уезжает в volume + выставляются права для non-root.
            val uploadTimeout = cappedTimeout(Duration.ofMinutes(10))
            if (uploadTimeout.isZero || uploadTimeout.isNegative) {
                return failure(plan, "превышен общий бюджет времени на подготовку", startedAt, timedOut = true)
            }
            val upload = docker(
                DockerCommandBuilder.uploadArguments(uploadName, workspaceVolume, cacheVolume, image, sandbox),
                timeout = uploadTimeout,
                inputFile = workspaceTar,
            )
            if (upload.exitCode != 0) {
                return failure(
                    plan,
                    "не удалось подготовить контейнер (${upload.exitCode}): ${upload.output}",
                    startedAt,
                    timedOut = upload.timedOut,
                )
            }

            // 2. Двухфазная изоляция: зависимости скачиваем отдельно, сами тесты идут с --network none.
            val separatePrepare = sandbox.isolateTestNetwork &&
                    plan.bootstrapCommands.isNotEmpty() &&
                    sandbox.network != "none"

            var prepareOutput = ""
            if (separatePrepare) {
                val prepTimeout = cappedTimeout(properties.prepareTimeout)
                if (prepTimeout.isZero || prepTimeout.isNegative) {
                    return failure(plan, "превышен общий бюджет времени до установки зависимостей", startedAt, timedOut = true)
                }
                val createPrep = docker(
                    DockerCommandBuilder.prepareArguments(prepareName, workspaceVolume, cacheVolume, image, plan, sandbox),
                    timeout = Duration.ofMinutes(5),
                )
                if (createPrep.exitCode != 0) {
                    return failure(plan, "docker create (prepare): ${createPrep.output}", startedAt, createPrep.timedOut)
                }
                val prepRun = Sandbox.runCommand(
                    command = listOf(sandbox.dockerBinary, "start", "-a", prepareName),
                    environment = dockerEnvironment(),
                    timeout = prepTimeout,
                    maxOutputChars = sandbox.maxOutputChars,
                    onTimeout = { killContainer(prepareName) },
                )
                prepareOutput = prepRun.output
                if (prepRun.timedOut) {
                    return failure(plan, "установка зависимостей превысила таймаут", startedAt, timedOut = true)
                }
            }

            // 3. Запуск тестов в изолированном контейнере.
            val testTimeout = cappedTimeout(properties.timeout)
            if (testTimeout.isZero || testTimeout.isNegative) {
                return failure(plan, "превышен общий бюджет времени до запуска тестов", startedAt, timedOut = true)
            }
            val createTest = docker(
                DockerCommandBuilder.testArguments(
                    containerName = testName,
                    workspaceVolume = workspaceVolume,
                    cacheVolume = cacheVolume,
                    image = image,
                    plan = plan,
                    sandbox = sandbox,
                    includeBootstrap = !separatePrepare,
                ),
                timeout = Duration.ofMinutes(5),
            )
            if (createTest.exitCode != 0) {
                return failure(plan, "docker create (test): ${createTest.output}", startedAt, createTest.timedOut)
            }

            val testRun = Sandbox.runCommand(
                command = listOf(sandbox.dockerBinary, "start", "-a", testName),
                environment = dockerEnvironment(),
                timeout = testTimeout,
                maxOutputChars = sandbox.maxOutputChars,
                onTimeout = { killContainer(testName) },
            )

            // 4. Забираем артефакты покрытия через read-only контейнер без сети.
            val coverage = if (plan.coverageArtifacts.isNotEmpty()) {
                val artifactsTar = tempDir.resolve("artifacts.tar")
                val download = docker(
                    DockerCommandBuilder.downloadArguments(downloadName, workspaceVolume, image, plan, sandbox),
                    timeout = Duration.ofMinutes(5),
                    outputFile = artifactsTar,
                    errorFile = tempDir.resolve("download.err"),
                )
                readCoverage(artifactsTar, download, plan)
            } else {
                null
            }

            val combinedOutput = if (testRun.exitCode != 0 && testRun.output.length < 250 && prepareOutput.isNotBlank()) {
                Output.tail("$prepareOutput\n--- tests ---\n${testRun.output}", sandbox.maxOutputChars)
            } else {
                testRun.output
            }

            return TestRunOutcome(
                runner = name,
                plan = plan,
                exitCode = testRun.exitCode,
                timedOut = testRun.timedOut,
                duration = Duration.between(startedAt, Instant.now()),
                output = combinedOutput,
                coverage = coverage,
            )
        } catch (error: Exception) {
            return failure(plan, "${error.javaClass.simpleName}: ${error.message}", startedAt)
        } finally {
            dockerQuietly("rm", "-f", testName, prepareName, uploadName, downloadName)
            if (sharedCache) {
                dockerQuietly("volume", "rm", "-f", workspaceVolume)
            } else {
                dockerQuietly("volume", "rm", "-f", workspaceVolume, cacheVolume)
            }
            if (!sandbox.keepWorkspace) workspace?.let { Sandbox.deleteRecursively(it) }
            Sandbox.deleteRecursively(tempDir)
        }
    }

    private fun readCoverage(artifactsTar: Path, download: ProcessResult, plan: TestStackPlan): CoverageReport? {
        if (download.exitCode != 0) return null
        val size = runCatching { Files.size(artifactsTar) }.getOrDefault(0L)
        if (size <= 0L) return null

        val extracted = runCatching { Files.createTempDirectory("airepo-test-artifacts-") }.getOrNull()
            ?: return null
        return try {
            Sandbox.extractTar(
                tarFile = artifactsTar,
                targetDir = extracted,
                maxBytes = properties.sandbox.maxArtifactsBytes,
                maxFiles = properties.sandbox.maxArtifactFiles,
            )
            coverageParser.parse(plan.coverageArtifacts, extracted)
        } catch (error: Exception) {
            log.debug("Не удалось разобрать артефакты покрытия для {}", plan.id, error)
            null
        } finally {
            Sandbox.deleteRecursively(extracted)
        }
    }

    private fun docker(
        arguments: List<String>,
        timeout: Duration,
        maxOutputChars: Int = properties.sandbox.maxOutputChars,
        inputFile: Path? = null,
        outputFile: Path? = null,
        errorFile: Path? = null,
    ): ProcessResult = Sandbox.runCommand(
        command = listOf(properties.sandbox.dockerBinary) + arguments,
        environment = dockerEnvironment(),
        timeout = timeout,
        maxOutputChars = maxOutputChars,
        inputFile = inputFile,
        outputFile = outputFile,
        errorFile = errorFile,
    )

    private fun killContainer(containerName: String) {
        dockerQuietly("kill", containerName)
    }

    private fun dockerQuietly(vararg arguments: String) {
        runCatching {
            Sandbox.runCommand(
                command = listOf(properties.sandbox.dockerBinary) + arguments,
                environment = dockerEnvironment(),
                timeout = Duration.ofSeconds(60),
                maxOutputChars = 1_000,
            )
        }
    }

    private fun dockerEnvironment(): Map<String, String> =
        properties.sandbox.dockerHost?.takeIf { it.isNotBlank() }?.let { mapOf("DOCKER_HOST" to it) }
            ?: emptyMap()

    private fun failure(
        plan: TestStackPlan,
        message: String,
        startedAt: Instant,
        timedOut: Boolean = false,
    ): TestRunOutcome = TestRunOutcome(
        runner = name,
        plan = plan,
        exitCode = null,
        timedOut = timedOut,
        duration = Duration.between(startedAt, Instant.now()),
        output = "",
        error = Output.tail(message, 1_500),
    )
}
