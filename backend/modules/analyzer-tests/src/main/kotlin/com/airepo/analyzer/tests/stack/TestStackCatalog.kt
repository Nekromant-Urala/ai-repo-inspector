package com.airepo.analyzer.tests.stack

/**
 * Каталог поддерживаемых технологических стеков.
 *
 * Все кеши и загружаемые инструменты покрытия размещаются в [CACHE_DIR]
 * (отдельный Docker volume), а не в RAM-backed `/tmp`.
 *
 * Для проектов без настроенных плагинов покрытия инструменты подключаются
 * автоматически в копии проекта / во временном кеше без изменения исходного репозитория.
 */
object TestStackCatalog {

    /** Корневой каталог кеша (отдельный volume в Docker или temp-директория в LocalTestRunner). */
    const val CACHE_DIR: String = "/cache"
    private const val CACHE_HOME: String = "$CACHE_DIR/home"

    private const val JACOCO_VERSION = "0.8.12"
    private const val JACOCO_PLUGIN = "org.jacoco:jacoco-maven-plugin:$JACOCO_VERSION"

    /** Пакетный менеджер Node.js. */
    enum class NodePackageManager { NPM, PNPM, YARN }

    /** Тестовый фреймворк Node.js. */
    enum class NodeTestFramework { JEST, VITEST, MOCHA, UNKNOWN }

    // ------------------------------------------------------------------ JVM

    fun gradle(workingDirectory: String, hasWrapper: Boolean, jdkMajor: Int = 21): TestStackPlan {
        val gradleCmd = if (hasWrapper) listOf("sh", "gradlew") else listOf("gradle")
        val commonFlags = listOf("--no-daemon", "--console=plain", "--init-script", JACOCO_INIT_SCRIPT_FILE)

        val bootstrap = buildList {
            if (hasWrapper) {
                add(
                    listOf(
                        "sh", "-c",
                        "tr -d '\\r' < gradlew > /tmp/gradlew.tmp && mv /tmp/gradlew.tmp gradlew && chmod +x gradlew",
                    ),
                )
            }
            // Прогреваем зависимости компиляции, рантайма тестов и JaCoCo в /cache.
            add(gradleCmd + listOf("testClasses", "airepoResolveCoverageDeps") + commonFlags)
        }

        val image = if (hasWrapper) {
            "eclipse-temurin:${jdkMajor}-jdk"
        } else {
            when (jdkMajor) {
                17 -> "gradle:8.10-jdk17"
                24 -> "gradle:8.14-jdk24"
                else -> "gradle:8.10-jdk21"
            }
        }

        return TestStackPlan(
            id = "gradle",
            displayName = "Gradle (JVM)",
            image = image,
            workingDirectory = workingDirectory,
            bootstrapCommands = bootstrap,
            testCommand = gradleCmd + listOf("test", "--offline") + commonFlags,
            coverageArtifacts = listOf(
                artifact(workingDirectory, "**/build/reports/jacoco/test/jacocoTestReport.xml", CoverageFormat.JACOCO_XML),
                artifact(workingDirectory, "**/build/reports/jacoco/**/*.xml", CoverageFormat.JACOCO_XML),
            ),
            injectedFiles = mapOf(JACOCO_INIT_SCRIPT_FILE to JACOCO_INIT_SCRIPT),
            environment = mapOf(
                "GRADLE_USER_HOME" to "$CACHE_HOME/.gradle",
                "GRADLE_OPTS" to "-Duser.home=$CACHE_HOME -Dorg.gradle.daemon=false -Dorg.gradle.parallel=false",
                "JAVA_TOOL_OPTIONS" to "-Duser.home=$CACHE_HOME",
            ),
            notes = listOf("JaCoCo подключается init-скриптом автоматически, менять build.gradle проекта не нужно."),
        )
    }

    fun maven(workingDirectory: String, hasWrapper: Boolean = false, jdkMajor: Int = 21): TestStackPlan {
        val mvnCmd = if (hasWrapper) listOf("sh", "mvnw") else listOf("mvn")
        val repoDir = "$CACHE_HOME/.m2/repository"
        val repoFlag = "-Dmaven.repo.local=$repoDir"
        val baseFlags = listOf("-B", "-ntp", repoFlag)
        val mvnInline = (mvnCmd + baseFlags).joinToString(" ")

        val bootstrap = buildList {
            if (hasWrapper) {
                add(
                    listOf(
                        "sh", "-c",
                        "tr -d '\\r' < mvnw > /tmp/mvnw.tmp && mv /tmp/mvnw.tmp mvnw && chmod +x mvnw",
                    ),
                )
            }
            // 1. Компилируем проект и тесты, скачиваем зависимости и jacoco-maven-plugin без запуска тестов.
            add(
                mvnCmd + baseFlags + listOf(
                    "-DskipTests=true",
                    "$JACOCO_PLUGIN:prepare-agent",
                    "test",
                    "$JACOCO_PLUGIN:report",
                ),
            )
            // 2. Surefire при -DskipTests=true не скачивает динамические провайдеры тестов
            //    (surefire-junit-platform / surefire-junit47 / junit-platform-launcher),
            //    из-за чего следующий шаг с -o падает. Докачиваем их в /cache без запуска кода проекта.
            add(
                listOf(
                    "sh", "-c",
                    """
                    REPO="$repoDir"
                    DEP_GET="org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get"
                    for d in "${'$'}REPO"/org/apache/maven/plugins/maven-surefire-plugin/*; do
                        [ -d "${'$'}d" ] || continue
                        sv="${'$'}(basename "${'$'}d")"
                        for prov in surefire-junit-platform surefire-junit47 surefire-junit4; do
                            if [ ! -d "${'$'}REPO/org/apache/maven/surefire/${'$'}prov/${'$'}sv" ]; then
                                $mvnInline -N "${'$'}DEP_GET" -Dartifact="org.apache.maven.surefire:${'$'}prov:${'$'}sv" >/dev/null 2>&1 || true
                            fi
                        done
                        if [ -d "${'$'}REPO/org/testng/testng" ] && [ ! -d "${'$'}REPO/org/apache/maven/surefire/surefire-testng/${'$'}sv" ]; then
                            $mvnInline -N "${'$'}DEP_GET" -Dartifact="org.apache.maven.surefire:surefire-testng:${'$'}sv" >/dev/null 2>&1 || true
                        fi
                    done
                    for d in "${'$'}REPO"/org/junit/platform/junit-platform-engine/* "${'$'}REPO"/org/junit/platform/junit-platform-commons/*; do
                        [ -d "${'$'}d" ] || continue
                        jv="${'$'}(basename "${'$'}d")"
                        if [ ! -d "${'$'}REPO/org/junit/platform/junit-platform-launcher/${'$'}jv" ]; then
                            $mvnInline -N "${'$'}DEP_GET" -Dartifact="org.junit.platform:junit-platform-launcher:${'$'}jv" >/dev/null 2>&1 || true
                        fi
                    done
                    """.trimIndent(),
                ),
            )
        }

        return TestStackPlan(
            id = "maven",
            displayName = "Maven (JVM)",
            image = "maven:3.9-eclipse-temurin-$jdkMajor",
            workingDirectory = workingDirectory,
            bootstrapCommands = bootstrap,
            testCommand = mvnCmd + baseFlags + listOf("-o", "$JACOCO_PLUGIN:prepare-agent", "test"),
            // Генерируем XML-отчёт только если тесты создали jacoco.exec,
            // чтобы не затирать реальную ошибку в хвосте вывода.
            postTestCommands = listOf(
                listOf(
                    "sh", "-c",
                    "if find . -name jacoco.exec 2>/dev/null | grep -q .; then " +
                            "$mvnInline -o $JACOCO_PLUGIN:report; fi",
                ),
            ),
            coverageArtifacts = listOf(
                artifact(workingDirectory, "**/target/site/jacoco/jacoco.xml", CoverageFormat.JACOCO_XML),
            ),
            environment = mapOf(
                "MAVEN_OPTS" to "-Duser.home=$CACHE_HOME -Dmaven.repo.local=$repoDir",
                "JAVA_TOOL_OPTIONS" to "-Duser.home=$CACHE_HOME",
            ),
            notes = listOf("Используется явный GAV $JACOCO_PLUGIN — настройка плагина в pom.xml не требуется."),
        )
    }

    // ---------------------------------------------------------------- Node.js

    fun node(
        workingDirectory: String,
        packageManager: NodePackageManager,
        framework: NodeTestFramework,
        coveragePlugin: Boolean,
        isAngularKarma: Boolean = false,
    ): TestStackPlan {
        val c8Bin = "$CACHE_DIR/airepo-node-tools/node_modules/.bin/c8"
        val runner = when (packageManager) {
            NodePackageManager.NPM -> listOf("npx", "--no-install")
            NodePackageManager.PNPM -> listOf("corepack", "pnpm", "exec")
            NodePackageManager.YARN -> listOf("corepack", "yarn", "run")
        }
        val installCommand = when (packageManager) {
            NodePackageManager.NPM -> listOf(
                "sh", "-c",
                "if [ -f package-lock.json ]; then npm ci --no-audit --no-fund; " +
                        "else npm install --no-audit --no-fund; fi",
            )
            NodePackageManager.PNPM -> listOf(
                "sh", "-c",
                "if [ -f pnpm-lock.yaml ]; then corepack pnpm install --frozen-lockfile; else corepack pnpm install; fi",
            )
            NodePackageManager.YARN -> listOf(
                "sh", "-c",
                "if [ -f yarn.lock ]; then corepack yarn install --frozen-lockfile; else corepack yarn install; fi",
            )
        }

        val bootstrap = mutableListOf(installCommand)
        val needsC8 = !isAngularKarma && (
                (framework == NodeTestFramework.MOCHA && !coveragePlugin) ||
                        framework == NodeTestFramework.UNKNOWN
                )

        if (framework == NodeTestFramework.VITEST && !coveragePlugin) {
            // Доустанавливаем @vitest/coverage-v8 той же версии, что и vitest (без изменения package.json).
            bootstrap += listOf(
                "sh", "-c",
                "V=\$(node -p \"require('./node_modules/vitest/package.json').version\" 2>/dev/null || true); " +
                        "if [ -n \"\$V\" ]; then npm install --no-save --no-audit --no-fund \"@vitest/coverage-v8@\$V\"; fi",
            )
        }
        if (needsC8) {
            // c8 собирает нативное V8-покрытие для любого JS/TS-раннера без настройки в проекте.
            bootstrap += listOf(
                "npm", "install", "--prefix", "$CACHE_DIR/airepo-node-tools", "--no-audit", "--no-fund", "c8",
            )
        }

        val testCommand = when {
            isAngularKarma -> listOf(
                "sh", "-c",
                """
                CHROME_BIN="${'$'}(command -v chromium || command -v chromium-browser || command -v google-chrome || true)"
                if [ -z "${'$'}CHROME_BIN" ]; then
                    echo "[airepo] Angular/Karma требует Chromium/ChromeHeadless (переопределите airepo.tests.images.node образом с Chromium)."
                    exit 98
                fi
                export CHROME_BIN
                exec npx --no-install ng test --watch=false --browsers=ChromeHeadless --code-coverage
                """.trimIndent(),
            )
            framework == NodeTestFramework.JEST -> runner + listOf(
                "jest", "--coverage",
                "--coverageReporters=lcov", "--coverageReporters=json-summary", "--ci",
            )
            framework == NodeTestFramework.VITEST -> runner + listOf(
                "vitest", "run", "--coverage",
                "--coverage.reporter=lcov", "--coverage.reporter=json-summary",
            )
            framework == NodeTestFramework.MOCHA -> if (coveragePlugin) {
                runner + listOf("nyc", "--reporter=lcov", "--reporter=json-summary", "mocha")
            } else {
                listOf(c8Bin, "--reporter=lcov", "--reporter=json-summary", "--reports-dir=coverage") +
                        runner + listOf("mocha")
            }
            else -> {
                val pmTest = when (packageManager) {
                    NodePackageManager.NPM -> listOf("npm", "test", "--silent")
                    NodePackageManager.PNPM -> listOf("corepack", "pnpm", "test")
                    NodePackageManager.YARN -> listOf("corepack", "yarn", "test")
                }
                listOf(c8Bin, "--reporter=lcov", "--reporter=json-summary", "--reports-dir=coverage") + pmTest
            }
        }

        val notes = when {
            isAngularKarma -> listOf("Обнаружен Angular/Karma: для headless-запуска требуется Docker-образ Node.js с Chromium.")
            else -> listOf("Для проектов без встроенного покрытия автоматически подключается @vitest/coverage-v8 или c8 (V8 coverage).")
        }

        return TestStackPlan(
            id = "node",
            displayName = "Node.js",
            image = "node:20-alpine",
            workingDirectory = workingDirectory,
            bootstrapCommands = bootstrap,
            testCommand = testCommand,
            coverageArtifacts = listOf(
                artifact(workingDirectory, "**/coverage/**/lcov.info", CoverageFormat.LCOV),
                artifact(workingDirectory, "coverage/lcov.info", CoverageFormat.LCOV),
                artifact(workingDirectory, "**/coverage/**/coverage-summary.json", CoverageFormat.ISTANBUL_JSON),
                artifact(workingDirectory, "coverage/coverage-summary.json", CoverageFormat.ISTANBUL_JSON),
            ),
            environment = mapOf(
                "CI" to "true",
                "NODE_ENV" to "test",
                "npm_config_cache" to "$CACHE_HOME/.npm",
                "npm_config_update_notifier" to "false",
                "COREPACK_HOME" to "$CACHE_HOME/.corepack",
                "COREPACK_ENABLE_DOWNLOAD_PROMPT" to "0",
            ),
            notes = notes,
        )
    }

    // ---------------------------------------------------------------- Python

    fun python(workingDirectory: String): TestStackPlan {
        val venvPython = "$CACHE_DIR/venv/bin/python"
        val bootstrap = listOf(
            listOf("python", "-m", "venv", "$CACHE_DIR/venv"),
            listOf(
                "sh", "-c",
                """
                for req in requirements.txt requirements-dev.txt requirements-test.txt requirements/test.txt; do
                    if [ -f "${'$'}req" ]; then
                        $venvPython -m pip install --no-cache-dir --quiet -r "${'$'}req" || true
                    fi
                done
                if [ -f pyproject.toml ] || [ -f setup.py ]; then
                    $venvPython -m pip install --no-cache-dir --quiet -e ".[test,dev]" 2>/dev/null \
                        || $venvPython -m pip install --no-cache-dir --quiet -e . 2>/dev/null || true
                fi
                """.trimIndent(),
            ),
            listOf(venvPython, "-m", "pip", "install", "--no-cache-dir", "--quiet", "pytest", "pytest-cov"),
        )

        val testCommand = listOf(
            "sh", "-c",
            """
            COV_CFG=""
            if [ ! -f .coveragerc ] && ! grep -q "\[tool\.coverage" pyproject.toml 2>/dev/null && ! grep -q "\[coverage:" setup.cfg 2>/dev/null; then
                COV_CFG="--cov-config=$PYTHON_COVERAGERC_FILE"
            fi
            exec $venvPython -m pytest -q --cov=. ${'$'}COV_CFG --cov-report=xml:coverage.xml --cov-report=lcov:lcov.info
            """.trimIndent(),
        )

        return TestStackPlan(
            id = "python",
            displayName = "Python",
            image = "python:3.12-slim",
            workingDirectory = workingDirectory,
            bootstrapCommands = bootstrap,
            testCommand = testCommand,
            coverageArtifacts = listOf(
                artifact(workingDirectory, "coverage.xml", CoverageFormat.COBERTURA_XML),
                artifact(workingDirectory, "lcov.info", CoverageFormat.LCOV),
            ),
            injectedFiles = mapOf(PYTHON_COVERAGERC_FILE to PYTHON_COVERAGERC),
            environment = mapOf(
                "PIP_CACHE_DIR" to "$CACHE_HOME/.cache/pip",
                "PYTHONDONTWRITEBYTECODE" to "1",
                "PYTHONUNBUFFERED" to "1",
                "PYTHONPATH" to ".:src",
            ),
            notes = listOf("pytest и pytest-cov ставятся в изолированный venv автоматически (работает и для unittest)."),
        )
    }

    // -------------------------------------------------------------------- Go

    fun go(workingDirectory: String): TestStackPlan = TestStackPlan(
        id = "go",
        displayName = "Go",
        image = "golang:1.23-alpine",
        workingDirectory = workingDirectory,
        bootstrapCommands = listOf(
            listOf("go", "mod", "download"),
        ),
        testCommand = listOf("go", "test", "-coverprofile=coverage.out", "./..."),
        coverageArtifacts = listOf(
            artifact(workingDirectory, "coverage.out", CoverageFormat.GO_COVER),
        ),
        environment = mapOf(
            "GOCACHE" to "$CACHE_HOME/.cache/go-build",
            "GOMODCACHE" to "$CACHE_HOME/go/pkg/mod",
            "CGO_ENABLED" to "0",
        ),
        notes = listOf("Покрытие собирается встроенным флагом -coverprofile."),
    )

    // ------------------------------------------------------------------- .NET

    fun dotnet(workingDirectory: String): TestStackPlan {
        val toolPath = "$CACHE_DIR/dotnet-tools"
        val dotnetCoverage = "$toolPath/dotnet-coverage"
        return TestStackPlan(
            id = "dotnet",
            displayName = ".NET",
            image = "mcr.microsoft.com/dotnet/sdk:8.0",
            workingDirectory = workingDirectory,
            bootstrapCommands = listOf(
                listOf("dotnet", "restore", "--nologo"),
                // Автономный коллектор Microsoft: не требует coverlet.collector в .csproj.
                listOf("dotnet", "tool", "install", "--tool-path", toolPath, "dotnet-coverage"),
            ),
            testCommand = listOf(
                "sh", "-c",
                """
                if [ -x "$dotnetCoverage" ]; then
                    exec "$dotnetCoverage" collect -f cobertura -o coverage.cobertura.xml "dotnet test --no-restore --nologo"
                else
                    exec dotnet test --no-restore --nologo --collect:"XPlat Code Coverage" --results-directory TestResults
                fi
                """.trimIndent(),
            ),
            coverageArtifacts = listOf(
                artifact(workingDirectory, "coverage.cobertura.xml", CoverageFormat.COBERTURA_XML),
                artifact(workingDirectory, "**/TestResults/**/coverage.cobertura.xml", CoverageFormat.COBERTURA_XML),
            ),
            environment = mapOf(
                "DOTNET_CLI_TELEMETRY_OPTOUT" to "1",
                "DOTNET_NOLOGO" to "1",
                "DOTNET_CLI_HOME" to CACHE_HOME,
                "NUGET_PACKAGES" to "$CACHE_HOME/.nuget/packages",
            ),
            notes = listOf("Покрытие собирается автономным dotnet-coverage (Cobertura), coverlet.collector в проекте не обязателен."),
        )
    }

    // -------------------------------------------------------------------- PHP

    fun php(workingDirectory: String, coverageCapable: Boolean = true): TestStackPlan = TestStackPlan(
        id = "php",
        displayName = "PHP",
        image = "composer:2",
        workingDirectory = workingDirectory,
        bootstrapCommands = listOf(
            listOf("composer", "install", "--no-interaction", "--no-progress", "--prefer-dist"),
        ),
        testCommand = listOf(
            "sh", "-c",
            """
            PHPUNIT="vendor/bin/phpunit"
            if [ ! -x "${'$'}PHPUNIT" ]; then PHPUNIT="${'$'}(command -v phpunit || true)"; fi
            if [ -z "${'$'}PHPUNIT" ]; then echo "[airepo] phpunit not found"; exit 127; fi
            if ${if (coverageCapable) "true" else "false"} && php -m 2>/dev/null | grep -qi '^pcov${'$'}'; then
                exec php -d pcov.enabled=1 -d pcov.directory=. "${'$'}PHPUNIT" --coverage-clover clover.xml
            elif ${if (coverageCapable) "true" else "false"} && php -m 2>/dev/null | grep -qi '^xdebug${'$'}'; then
                exec php -d xdebug.mode=coverage "${'$'}PHPUNIT" --coverage-clover clover.xml
            else
                exec php "${'$'}PHPUNIT"
            fi
            """.trimIndent(),
        ),
        coverageArtifacts = listOf(
            artifact(workingDirectory, "clover.xml", CoverageFormat.CLOVER_XML),
        ),
        environment = mapOf("COMPOSER_HOME" to "$CACHE_HOME/.composer"),
        notes = listOf("Для покрытия PHP требуется расширение pcov/xdebug в образе (см. docker/sandboxes/php.Dockerfile и airepo.tests.images.php)."),
    )

    // ------------------------------------------------------------------- Ruby

    fun ruby(workingDirectory: String, useRspec: Boolean = true): TestStackPlan {
        val simplecovGemDir = "$CACHE_DIR/airepo-gems"
        val runnerCmd = if (useRspec) "bundle exec rspec" else "bundle exec rake test"
        return TestStackPlan(
            id = "ruby",
            displayName = "Ruby",
            image = "ruby:3.3",
            workingDirectory = workingDirectory,
            bootstrapCommands = listOf(
                listOf("sh", "-c", "bundle check >/dev/null 2>&1 || bundle install --jobs 4 --retry 2"),
                listOf("gem", "install", "--no-document", "--install-dir", simplecovGemDir, "simplecov"),
            ),
            testCommand = listOf(
                "sh", "-c",
                "RUBYOPT=\"-r\$PWD/$RUBY_SIMPLECOV_PRELOAD\" exec $runnerCmd",
            ),
            coverageArtifacts = listOf(
                artifact(workingDirectory, "coverage/.resultset.json", CoverageFormat.SIMPLECOV_JSON),
            ),
            injectedFiles = mapOf(RUBY_SIMPLECOV_PRELOAD to rubySimpleCovPreload(simplecovGemDir)),
            environment = mapOf(
                "BUNDLE_PATH" to "$CACHE_HOME/bundle",
                "GEM_HOME" to "$CACHE_HOME/gems",
            ),
            notes = listOf("SimpleCov подключается через RUBYOPT без изменения Gemfile и spec_helper.rb."),
        )
    }

    // ------------------------------------------------------------------- Rust

    fun rust(workingDirectory: String): TestStackPlan = TestStackPlan(
        id = "rust",
        displayName = "Rust",
        image = "rust:1.83-slim",
        workingDirectory = workingDirectory,
        bootstrapCommands = listOf(
            listOf("cargo", "fetch"),
        ),
        testCommand = listOf(
            "sh", "-c",
            """
            if cargo llvm-cov --version >/dev/null 2>&1; then
                exec cargo llvm-cov --offline --workspace --lcov --output-path lcov.info
            else
                exec cargo test --offline --workspace --all-targets
            fi
            """.trimIndent(),
        ),
        coverageArtifacts = listOf(
            artifact(workingDirectory, "lcov.info", CoverageFormat.LCOV),
        ),
        environment = mapOf(
            "CARGO_HOME" to "$CACHE_HOME/.cargo",
            "CARGO_TARGET_DIR" to "$CACHE_DIR/rust-target",
        ),
        notes = listOf("Для покрытия Rust укажите образ с cargo-llvm-cov в airepo.tests.images.rust (см. docker/sandboxes/rust.Dockerfile)."),
    )

    // --------------------------------------------------------------- helpers

    private fun artifact(workingDirectory: String, path: String, format: CoverageFormat): CoverageArtifact {
        val prefix = workingDirectory.trim().trim('/')
        val fullPath = if (prefix.isEmpty() || prefix == ".") path else "$prefix/$path"
        return CoverageArtifact(fullPath, format)
    }

    const val JACOCO_INIT_SCRIPT_FILE: String = ".airepo/jacoco-init.gradle"
    private const val PYTHON_COVERAGERC_FILE: String = ".airepo/coveragerc"
    private const val RUBY_SIMPLECOV_PRELOAD: String = ".airepo/simplecov_preload.rb"

    /**
     * Init-скрипт Gradle: подключает JaCoCo ко всем Java/Kotlin-модулям,
     * включает XML-отчёт и прогревает все resolvable-конфигурации (включая
     * testRuntimeClasspath и jacocoAgent) для последующего offline-запуска тестов.
     */
    val JACOCO_INIT_SCRIPT: String = """
        import org.gradle.api.tasks.testing.Test
        import org.gradle.testing.jacoco.tasks.JacocoReport

        allprojects { p ->
            p.pluginManager.withPlugin('java') {
                p.pluginManager.apply('jacoco')

                p.tasks.withType(JacocoReport).configureEach { r ->
                    try {
                        r.reports.xml.required.set(true)
                    } catch (Throwable ignored) {
                        r.reports.xml.enabled = true
                    }
                }

                p.tasks.withType(Test).configureEach { t ->
                    def reportName = 'jacoco' + t.name.substring(0, 1).toUpperCase() + t.name.substring(1) + 'Report'
                    def wireReport = {
                        if (p.tasks.names.contains(reportName)) {
                            t.finalizedBy(reportName)
                        }
                    }
                    if (p.state.executed) {
                        wireReport()
                    } else {
                        p.afterEvaluate { wireReport() }
                    }
                }

                if (!p.tasks.names.contains('airepoResolveCoverageDeps')) {
                    p.tasks.register('airepoResolveCoverageDeps') {
                        doLast {
                            p.configurations.matching { it.canBeResolved }.each { cfg ->
                                try {
                                    cfg.resolve()
                                } catch (Throwable ignored) {
                                    // Опциональные конфигурации могут не разрешаться — пропускаем.
                                }
                            }
                        }
                    }
                }
            }
        }
    """.trimIndent()

    private val PYTHON_COVERAGERC: String = """
        [run]
        omit =
            tests/*
            test/*
            **/tests/*
            **/test_*.py
            **/*_test.py
            conftest.py
            setup.py
            .airepo/*
    """.trimIndent()

    private fun rubySimpleCovPreload(gemDir: String): String = """
        begin
          Dir.glob("$gemDir/gems/*/lib").each { |p| ${'$'}LOAD_PATH.unshift(p) unless ${'$'}LOAD_PATH.include?(p) }
          require "simplecov"
          unless SimpleCov.running
            SimpleCov.start do
              coverage_dir File.join(Dir.pwd, "coverage")
              add_filter "/spec/"
              add_filter "/test/"
              add_filter "/.airepo/"
            end
          end
        rescue LoadError
          # SimpleCov не установлен — тесты всё равно выполнятся.
        end
    """.trimIndent()
}
