package com.airepo.analyzer.tests.exec

import com.airepo.analyzer.tests.SandboxProperties
import com.airepo.analyzer.tests.stack.TestStackCatalog
import com.airepo.analyzer.tests.stack.TestStackPlan

/**
 * Собирает команды Docker для двухфазного изолированного запуска тестов:
 * 1. `upload` — распаковывает копию проекта в volume `/workspace` и выставляет владельца для non-root;
 * 2. `prepare` — устанавливает зависимости и инструменты покрытия в `/cache` (при необходимости с сетью);
 * 3. `test` — выполняет тесты и post-test отчёты под non-root с `--network none`;
 * 4. `download` — read-only контейнер без сети находит файлы покрытия по `-path` и отдаёт tar в stdout.
 */
object DockerCommandBuilder {

    private const val ARTIFACT_LIST: String = "/tmp/artifacts.list"

    /** Совместимый фасад для одноконтейнерного прогона (используется также в юнит-тестах). */
    fun createArguments(
        containerName: String,
        volumeName: String,
        image: String,
        plan: TestStackPlan,
        sandbox: SandboxProperties,
    ): List<String> = testArguments(
        containerName = containerName,
        workspaceVolume = volumeName,
        cacheVolume = "$volumeName-cache",
        image = image,
        plan = plan,
        sandbox = sandbox,
        includeBootstrap = true,
    )

    /** Аргументы контейнера загрузки исходников в volume. */
    fun uploadArguments(
        containerName: String,
        workspaceVolume: String,
        cacheVolume: String,
        image: String,
        sandbox: SandboxProperties,
    ): List<String> {
        val nonRootUser = sandbox.user?.takeIf { it.isNotBlank() }
        val cacheDir = TestStackCatalog.CACHE_DIR
        val script = buildString {
            append("mkdir -p /workspace ")
            append(Shell.quote("$cacheDir/home"))
            append(" && tar -xf - -C /workspace")
            if (nonRootUser != null) {
                val quotedUser = Shell.quote(nonRootUser)
                append(" && chown -R $quotedUser /workspace")
                // Сначала создаём маркер, пока каталог принадлежит root, и только потом меняем владельца.
                append(
                    " && if [ ! -f $cacheDir/.airepo-owned ]; then " +
                            "touch $cacheDir/.airepo-owned && chown -R $quotedUser $cacheDir; " +
                            "else chown $quotedUser $cacheDir $cacheDir/home; " +
                            "fi",
                )
            }
        }

        return helperBase(
            containerName = containerName,
            workspaceMount = "$workspaceVolume:/workspace",
            cacheMount = "$cacheVolume:$cacheDir",
            sandbox = sandbox,
            // DAC_OVERRIDE нужен только в upload-контейнере (на случай переиспользуемого кеш-volume).
            extraCaps = if (nonRootUser != null) listOf("CHOWN", "FOWNER", "DAC_OVERRIDE") else emptyList(),
        ) + listOf(
            "-i",
            "--user", "0:0",
            "--entrypoint", "sh",
            image, "-c", script,
        )
    }

    /** Совместимая перегрузка `uploadArguments` с одним volume. */
    fun uploadArguments(
        containerName: String,
        volumeName: String,
        image: String,
        sandbox: SandboxProperties,
    ): List<String> = uploadArguments(containerName, volumeName, "$volumeName-cache", image, sandbox)

    /** Контейнер фазы 1: скачивание зависимостей и инструментов покрытия. */
    fun prepareArguments(
        containerName: String,
        workspaceVolume: String,
        cacheVolume: String,
        image: String,
        plan: TestStackPlan,
        sandbox: SandboxProperties,
    ): List<String> = executionArguments(
        containerName = containerName,
        workspaceVolume = workspaceVolume,
        cacheVolume = cacheVolume,
        image = image,
        plan = plan,
        sandbox = sandbox,
        network = sandbox.network,
        shellScript = prepareScript(plan),
    )

    /** Контейнер фазы 2: выполнение тестов (при `isolateTestNetwork=true` и отдельной подготовке — без сети). */
    fun testArguments(
        containerName: String,
        workspaceVolume: String,
        cacheVolume: String,
        image: String,
        plan: TestStackPlan,
        sandbox: SandboxProperties,
        includeBootstrap: Boolean,
    ): List<String> {
        val network = if (sandbox.isolateTestNetwork && !includeBootstrap) "none" else sandbox.network
        return executionArguments(
            containerName = containerName,
            workspaceVolume = workspaceVolume,
            cacheVolume = cacheVolume,
            image = image,
            plan = plan,
            sandbox = sandbox,
            network = network,
            shellScript = testScript(plan, includeBootstrap),
        )
    }

    /**
     * Read-only контейнер выгрузки артефактов покрытия.
     * Работает под тем же non-root пользователем, что и тесты, чтобы без доп. прав читать файлы покрытия.
     */
    fun downloadArguments(
        containerName: String,
        workspaceVolume: String,
        image: String,
        plan: TestStackPlan,
        sandbox: SandboxProperties,
    ): List<String> {
        val patterns = plan.coverageArtifacts.flatMap { it.findPathPatterns() }.distinct()
        val script = if (patterns.isEmpty()) {
            "true"
        } else {
            val expr = patterns.joinToString(" -o ") { pattern -> "-path " + Shell.quote(pattern) }
            """
            cd /workspace 2>/dev/null || exit 0
            find . -type f \( $expr \) -print > $ARTIFACT_LIST 2>/dev/null || true
            if [ -s $ARTIFACT_LIST ]; then
                tar -cf - -T $ARTIFACT_LIST 2>/dev/null || true
            fi
            """.trimIndent()
        }

        return buildList {
            addAll(
                helperBase(
                    containerName = containerName,
                    workspaceMount = "$workspaceVolume:/workspace:ro",
                    cacheMount = null,
                    sandbox = sandbox,
                    extraCaps = emptyList(),
                ),
            )
            sandbox.user?.takeIf { it.isNotBlank() }?.let { user ->
                addAll(listOf("--user", user))
            }
            addAll(listOf("--entrypoint", "sh", image, "-c", script))
        }
    }

    /** Полный shell-скрипт для однофазного запуска. */
    fun script(plan: TestStackPlan): String = testScript(plan, includeBootstrap = true)

    fun prepareScript(plan: TestStackPlan): String = buildString {
        appendCommonHeader(plan)
        plan.bootstrapCommands.forEach { command ->
            val joined = Shell.join(command)
            appendLine("$joined || echo " + Shell.quote("[airepo] prepare step warning: $joined"))
        }
        appendLine("exit 0")
    }

    fun testScript(plan: TestStackPlan, includeBootstrap: Boolean): String = buildString {
        appendCommonHeader(plan)
        if (includeBootstrap) {
            plan.bootstrapCommands.forEach { command ->
                val joined = Shell.join(command)
                appendLine("$joined || echo " + Shell.quote("[airepo] bootstrap step warning: $joined"))
            }
        }
        appendLine(Shell.join(plan.testCommand))
        appendLine("airepo_test_status=\$?")
        plan.postTestCommands.forEach { command ->
            val joined = Shell.join(command)
            // Не засоряем stdout/хвост ошибок тестов логом генерации отчёта покрытия.
            appendLine("($joined) >/tmp/airepo/post.log 2>&1 || true")
        }
        appendLine("exit \"\$airepo_test_status\"")
    }

    private fun StringBuilder.appendCommonHeader(plan: TestStackPlan) {
        appendLine("set -u")
        appendLine("export HOME=" + Shell.quote("${TestStackCatalog.CACHE_DIR}/home"))
        appendLine("export TMPDIR=\"/tmp\"")
        appendLine("mkdir -p \"\$HOME\" /tmp/airepo 2>/dev/null || true")
        appendLine(
            "cd " + Shell.quote(plan.containerWorkingDirectory) +
                    " || { echo '[airepo] project directory not found'; exit 97; }",
        )
    }

    private fun executionArguments(
        containerName: String,
        workspaceVolume: String,
        cacheVolume: String,
        image: String,
        plan: TestStackPlan,
        sandbox: SandboxProperties,
        network: String,
        shellScript: String,
    ): List<String> = buildList {
        addAll(listOf("create", "--name", containerName))
        addAll(listOf("--label", "airepo.test.sandbox=true"))
        addAll(listOf("-v", "$workspaceVolume:/workspace"))
        addAll(listOf("-v", "$cacheVolume:${TestStackCatalog.CACHE_DIR}"))
        addAll(listOf("-w", "/workspace"))

        if (sandbox.readOnlyRootFilesystem) add("--read-only")
        addAll(listOf("--tmpfs", "/tmp:rw,exec,size=${sandbox.tmpfsSize},mode=1777"))
        addAll(listOf("--tmpfs", "/run:rw,size=64m"))
        if (sandbox.dropAllCapabilities) addAll(listOf("--cap-drop", "ALL"))
        if (sandbox.noNewPrivileges) addAll(listOf("--security-opt", "no-new-privileges"))
        addAll(listOf("--pids-limit", sandbox.pidsLimit.toString()))
        addAll(listOf("--memory", sandbox.memory, "--memory-swap", sandbox.memory))
        addAll(listOf("--cpus", sandbox.cpus))
        addAll(listOf("--network", network))
        addAll(listOf("--ipc", "none"))
        addAll(listOf("--ulimit", "nofile=4096:4096"))
        addAll(listOf("--stop-timeout", "5"))
        add("--init")

        sandbox.user?.takeIf { it.isNotBlank() }?.let { user ->
            addAll(listOf("--user", user))
        }
        environment(plan).forEach { (key, value) ->
            addAll(listOf("-e", "$key=$value"))
        }

        addAll(listOf("--entrypoint", "sh", image, "-c", shellScript))
    }

    private fun helperBase(
        containerName: String,
        workspaceMount: String,
        cacheMount: String?,
        sandbox: SandboxProperties,
        extraCaps: List<String>,
    ): List<String> = buildList {
        addAll(listOf("run", "--rm", "--name", containerName))
        addAll(listOf("--label", "airepo.test.sandbox=true"))
        addAll(listOf("-v", workspaceMount))
        if (cacheMount != null) addAll(listOf("-v", cacheMount))
        addAll(listOf("--network", "none"))
        add("--read-only")
        addAll(listOf("--tmpfs", "/tmp:rw,size=64m,mode=1777"))
        if (sandbox.dropAllCapabilities) {
            addAll(listOf("--cap-drop", "ALL"))
            extraCaps.forEach { cap -> addAll(listOf("--cap-add", cap)) }
        }
        if (sandbox.noNewPrivileges) addAll(listOf("--security-opt", "no-new-privileges"))
        addAll(listOf("--memory", "512m", "--pids-limit", "128"))
    }

    /** Общие переменные окружения контейнера + настройки стека. */
    fun environment(plan: TestStackPlan): Map<String, String> = linkedMapOf(
        "HOME" to "${TestStackCatalog.CACHE_DIR}/home",
        "TMPDIR" to "/tmp",
        "XDG_CACHE_HOME" to "${TestStackCatalog.CACHE_DIR}/home/.cache",
        "CI" to "true",
    ).apply { putAll(plan.environment) }

    /** Генерирует безопасное имя контейнера/volume. */
    fun resourceName(prefix: String, suffix: String): String =
        "$prefix-" + suffix.filter { it.isLetterOrDigit() }.take(12)
}
