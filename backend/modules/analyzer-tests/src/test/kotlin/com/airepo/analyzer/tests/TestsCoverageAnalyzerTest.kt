package com.airepo.analyzer.tests

import com.airepo.analyzer.AnalysisContext
import com.airepo.analyzer.tests.coverage.CoverageReport
import com.airepo.analyzer.tests.coverage.FileCoverage
import com.airepo.analyzer.tests.exec.ExecutionMode
import com.airepo.analyzer.tests.exec.TestRunOutcome
import com.airepo.analyzer.tests.exec.TestRunner
import com.airepo.analyzer.tests.stack.StackDetector
import com.airepo.analyzer.tests.stack.TestStackPlan
import com.airepo.domain.CriterionResult
import com.airepo.domain.RepositorySource
import com.airepo.domain.Severity
import com.airepo.domain.SourceType
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TestsCoverageAnalyzerTest {

    // ------------------------------------------------------------------ helpers

    private fun analyze(
        root: Path,
        properties: TestsModuleProperties = TestsModuleProperties(),
        runners: List<TestRunner> = emptyList(),
        detector: StackDetector = StackDetector(),
    ): CriterionResult =
        TestsCoverageAnalyzer(properties, runners, detector).analyze(
            AnalysisContext(
                rootDir = root,
                source = RepositorySource(SourceType.GIT_URL, "https://github.com/test/repo"),
            ),
        )

    private fun withProject(files: Map<String, String>, block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("tests-analyzer-test-")
        try {
            files.forEach { (path, content) ->
                val file = dir.resolve(path)
                Files.createDirectories(file.parent)
                Files.writeString(file, content)
            }
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun props(block: TestsModuleProperties.() -> Unit = {}): TestsModuleProperties =
        TestsModuleProperties().apply(block)

    private fun plan(
        id: String = "gradle",
        displayName: String = "Gradle (JVM)",
        workingDirectory: String = ".",
        notes: List<String> = emptyList(),
    ): TestStackPlan = TestStackPlan(
        id = id,
        displayName = displayName,
        image = "eclipse-temurin:21-jdk",
        workingDirectory = workingDirectory,
        testCommand = listOf("gradle", "test"),
        notes = notes,
    )

    private fun coverage(
        covered: Long = 80,
        total: Long = 100,
        files: List<FileCoverage> = emptyList(),
    ): CoverageReport = CoverageReport(
        covered = covered,
        total = total,
        format = "JaCoCo",
        fileCoverages = files,
    )

    private fun outcome(
        plan: TestStackPlan = plan(),
        runnerName: String = "fake",
        exitCode: Int? = 0,
        timedOut: Boolean = false,
        output: String = "OK",
        error: String? = null,
        coverage: CoverageReport? = null,
    ): TestRunOutcome = TestRunOutcome(
        runner = runnerName,
        plan = plan,
        exitCode = exitCode,
        timedOut = timedOut,
        duration = Duration.ofSeconds(1),
        output = output,
        error = error,
        coverage = coverage,
    )

    private fun fakeRunner(
        name: String = "fake",
        mode: ExecutionMode = ExecutionMode.DOCKER,
        priority: Int = 100,
        available: Boolean = true,
        onRun: (TestStackPlan, Path, Duration?) -> TestRunOutcome = { p, _, _ -> outcome(plan = p) },
    ): TestRunner = object : TestRunner {
        override val name: String = name
        override val mode: ExecutionMode = mode
        override val priority: Int = priority
        override fun isAvailable(): Boolean = available
        override fun run(plan: TestStackPlan, projectRoot: Path): TestRunOutcome =
            onRun(plan, projectRoot, null)
        override fun run(plan: TestStackPlan, projectRoot: Path, timeoutBudget: Duration?): TestRunOutcome =
            onRun(plan, projectRoot, timeoutBudget)
    }

    // ---------- 0. Контракт ----------

    @Test
    fun `criterionId и criterionName соответствуют контракту`() {
        withProject(emptyMap()) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals("tests", result.criterionId)
            assertEquals("Покрытие тестами", result.criterionName)
        }
    }

    // ---------- 1. Статический анализ ----------

    @Test
    fun `пустой проект без тестов даёт score 0 и ERROR`() {
        withProject(mapOf("src/Main.kt" to "fun main() {}\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals(0.0, result.score)
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("не найдено ни одного теста")
            })
            assertContains(result.summary, "Тестовая директория: нет")
            assertContains(result.summary, "тестовых файлов: 0")
        }
    }

    @Test
    fun `тестовый каталог и файлы дают высокий staticScore без запуска`() {
        val files = (1..10).associate { "src/test/kotlin/Foo${it}Test.kt" to "class Foo${it}Test\n" }
        withProject(files) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals(100.0, result.score)
            assertContains(result.summary, "Тестовая директория: есть")
            assertContains(result.summary, "тестовых файлов: 10")
            assertFalse(result.findings.any { it.severity == Severity.ERROR })
        }
    }

    @Test
    fun `файлы без тестового каталога штрафуются на 20 при 5 и более файлах`() {
        val files = (1..5).associate { "src/Foo${it}Test.kt" to "class Foo${it}Test\n" }
        withProject(files) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals(80.0, result.score)
            assertContains(result.summary, "Тестовая директория: нет")
        }
    }

    @Test
    fun `мало тестовых файлов без каталога штрафуются сильнее`() {
        withProject(mapOf("src/FooTest.kt" to "class FooTest\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals(35.0, result.score)
        }
    }

    @Test
    fun `каталог test без файлов штрафуется на 60`() {
        withProject(mapOf("src/test/README.txt" to "no tests\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals(40.0, result.score)
            assertContains(result.summary, "Тестовая директория: есть")
            assertContains(result.summary, "тестовых файлов: 0")
        }
    }

    @Test
    fun `node_modules и build игнорируются при сканировании`() {
        withProject(
            mapOf(
                "node_modules/pkg/Foo.test.js" to "test\n",
                "build/FooTest.java" to "class FooTest\n",
                "src/Main.kt" to "fun main() {}\n",
            ),
        ) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertEquals(0.0, result.score)
            assertContains(result.summary, "тестовых файлов: 0")
        }
    }

    @Test
    fun `разные шаблоны тестовых файлов распознаются`() {
        withProject(
            mapOf(
                "a/FooTest.java" to "class FooTest\n",
                "a/bar_test.go" to "package a\n",
                "a/test_baz.py" to "def test_baz(): pass\n",
                "a/qux.spec.ts" to "describe('q', () => {})\n",
            ),
        ) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "тестовых файлов: 4")
        }
    }

    // ---------- 2. Детект стеков ----------

    @Test
    fun `Gradle проект определяется в summary`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "стеки:")
            assertContains(result.summary, "Gradle (JVM)")
        }
    }

    @Test
    fun `Maven проект определяется в summary`() {
        withProject(mapOf("pom.xml" to "<project/>\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Maven (JVM)")
        }
    }

    @Test
    fun `Node проект определяется в summary`() {
        withProject(mapOf("package.json" to """{"name":"x","devDependencies":{"jest":"29"}}""")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Node.js")
        }
    }

    @Test
    fun `Go проект определяется в summary`() {
        withProject(mapOf("go.mod" to "module example.com/x\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Go")
        }
    }

    @Test
    fun `Rust проект определяется в summary`() {
        withProject(mapOf("Cargo.toml" to "[package]\nname = \"x\"\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Rust")
        }
    }

    @Test
    fun `Python проект определяется в summary`() {
        withProject(mapOf("requirements.txt" to "pytest\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Python")
        }
    }

    @Test
    fun `несколько стеков в корне дают несколько планов`() {
        withProject(
            mapOf(
                "build.gradle.kts" to "plugins {}\n",
                "package.json" to """{"name":"x"}""",
            ),
        ) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Gradle (JVM)")
            assertContains(result.summary, "Node.js")
        }
    }

    @Test
    fun `вложенный проект находится на глубине 2`() {
        withProject(mapOf("sub/package.json" to """{"name":"sub"}""")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Node.js (sub)")
        }
    }

    @Test
    fun `maxPlans ограничивает число планов`() {
        withProject(
            mapOf(
                "a/package.json" to """{"name":"a"}""",
                "b/package.json" to """{"name":"b"}""",
                "c/package.json" to """{"name":"c"}""",
            ),
        ) { dir ->
            val result = analyze(dir, properties = props { enabled = false; maxPlans = 1 })
            assertEquals(1, Regex("Node\\.js").findAll(result.summary).count())
        }
    }

    @Test
    fun `нет стеков даёт INFO про отсутствие поддерживаемого стека`() {
        withProject(mapOf("README.md" to "# x\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("Не найден поддерживаемый стек")
            })
        }
    }

    // ---------- 3. Выбор раннера и режимы ----------

    @Test
    fun `enabled=false отключает запуск и сообщает причину`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = false },
                runners = listOf(fakeRunner()),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("отключён")
            })
        }
    }

    @Test
    fun `mode STATIC_ONLY сообщает о статическом режиме`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.STATIC_ONLY },
                runners = listOf(fakeRunner()),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("статический режим")
            })
        }
    }

    @Test
    fun `mode DOCKER без доступного Docker сообщает причину`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(mode = ExecutionMode.DOCKER, available = false)),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("Docker недоступен")
            })
        }
    }

    @Test
    fun `AUTO выбирает раннер с наибольшим priority`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.AUTO },
                runners = listOf(
                    fakeRunner(name = "low", priority = 10, onRun = { p, _, _ ->
                        outcome(plan = p, runnerName = "low")
                    }),
                    fakeRunner(name = "high", priority = 100, onRun = { p, _, _ ->
                        outcome(plan = p, runnerName = "high")
                    }),
                ),
            )
            assertContains(result.summary, "раннер: high")
        }
    }

    @Test
    fun `недоступный раннер пропускается`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.AUTO },
                runners = listOf(
                    fakeRunner(name = "unavailable", priority = 100, available = false),
                    fakeRunner(name = "available", priority = 10, available = true, onRun = { p, _, _ ->
                        outcome(plan = p, runnerName = "available")
                    }),
                ),
            )
            assertContains(result.summary, "раннер: available")
        }
    }

    @Test
    fun `исключение в isAvailable не ломает выбор раннера`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val bad = object : TestRunner {
                override val name: String = "bad"
                override val mode: ExecutionMode = ExecutionMode.DOCKER
                override val priority: Int = 100
                override fun isAvailable(): Boolean = throw IllegalStateException("boom")
                override fun run(plan: TestStackPlan, projectRoot: Path): TestRunOutcome =
                    outcome(plan = plan)
            }
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.AUTO },
                runners = listOf(
                    bad,
                    fakeRunner(name = "good", priority = 10, available = true, onRun = { p, _, _ ->
                        outcome(plan = p, runnerName = "good")
                    }),
                ),
            )
            assertContains(result.summary, "раннер: good")
        }
    }

    @Test
    fun `mode LOCAL с allowLocalExecution=false сообщает причину`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props {
                    enabled = true
                    mode = ExecutionMode.LOCAL
                    allowLocalExecution = false
                },
                runners = listOf(fakeRunner(mode = ExecutionMode.LOCAL, available = false)),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("Локальный запуск")
            })
        }
    }

    @Test
    fun `mode LOCAL с allowLocalExecution=true добавляет WARNING про отсутствие изоляции`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props {
                    enabled = true
                    mode = ExecutionMode.LOCAL
                    allowLocalExecution = true
                },
                runners = listOf(fakeRunner(mode = ExecutionMode.LOCAL, available = true, onRun = { p, _, _ ->
                    outcome(plan = p, runnerName = "local")
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.WARNING && it.message.contains("без контейнерной изоляции")
            })
        }
    }

    // ---------- 4. Обработка результатов прогона ----------

    @Test
    fun `успешный прогон без покрытия даёт WARNING про ненайденный файл`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 0, coverage = null)
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.WARNING && it.message.contains("файл покрытия не найден")
            })
        }
    }

    @Test
    fun `упавшие тесты без покрытия дают ERROR с кодом возврата`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 1, output = "FAILED")
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("код 1")
            })
        }
    }

    @Test
    fun `упавшие тесты с покрытием добавляют суффикс с процентом`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 1, coverage = coverage(60, 100))
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("Покрытие измерено: 60.0%")
            })
        }
    }

    @Test
    fun `таймаут прогона даёт ERROR`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, timedOut = true, exitCode = null)
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("не завершились")
            })
        }
    }

    @Test
    fun `ошибка раннера даёт ERROR`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, error = "IOException: boom", exitCode = null)
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("Запуск тестов не удался")
            })
        }
    }

    @Test
    fun `исключение в run ловится и превращается в ERROR`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { _, _, _ ->
                    throw RuntimeException("boom")
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("Запуск тестов не удался")
            })
        }
    }

    @Test
    fun `успешный прогон с покрытием даёт INFO`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 0, coverage = coverage(85, 100))
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("Покрытие (Gradle (JVM) (корень)): 85.0%")
            })
        }
    }

    // ---------- 5. Пороги покрытия ----------

    @Test
    fun `покрытие ниже warningCoverage даёт ERROR`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(40, 100))
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.ERROR && it.message.contains("ниже минимального порога")
            })
        }
    }

    @Test
    fun `покрытие между warning и target даёт WARNING`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(60, 100))
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.WARNING && it.message.contains("ниже целевого уровня")
            })
        }
    }

    @Test
    fun `покрытие на уровне target даёт INFO`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(80, 100))
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("соответствует целевому уровню")
            })
        }
    }

    @Test
    fun `низкое покрытие по файлам добавляет findings и сортируется по percent`() {
        val files = listOf(
            FileCoverage("a.kt", 0, 10),   // 0%, covered=0 → WARNING
            FileCoverage("b.kt", 3, 10),   // 30% → INFO
            FileCoverage("c.kt", 5, 10),   // 50% → INFO
            FileCoverage("d.kt", 2, 3),    // total < 5 → не попадает
        )
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(50, 100, files))
                })),
            )
            val fileFindings = result.findings.filter { it.message.startsWith("Низкое покрытие файла") }
            assertEquals(3, fileFindings.size)
            assertEquals("a.kt", fileFindings[0].file)
            assertEquals(Severity.WARNING, fileFindings[0].severity)
            assertEquals("b.kt", fileFindings[1].file)
            assertEquals(Severity.INFO, fileFindings[1].severity)
            assertEquals("c.kt", fileFindings[2].file)
        }
    }

    @Test
    fun `при покрытии выше target файловые findings не добавляются`() {
        val files = listOf(FileCoverage("a.kt", 1, 10))
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(90, 100, files))
                })),
            )
            assertFalse(result.findings.any { it.message.startsWith("Низкое покрытие файла") })
        }
    }

    // ---------- 6. Score ----------

    @Test
    fun `покрытие на уровне target даёт score 100`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(80, 100))
                })),
            )
            assertEquals(100.0, result.score)
        }
    }

    @Test
    fun `покрытие вдвое ниже target даёт score 50`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(40, 100))
                })),
            )
            assertEquals(50.0, result.score)
        }
    }

    @Test
    fun `при падении тестов с покрытием score умножается на 0_75`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 1, coverage = coverage(60, 100))
                })),
            )
            // 100 * 60/80 = 75; * 0.75 = 56.25
            assertEquals(56.25, result.score, 0.01)
        }
    }

    @Test
    fun `успешные тесты без покрытия ограничивают score до 70`() {
        val files = (1..10).associate { "src/test/kotlin/Foo${it}Test.kt" to "class Foo${it}Test\n" }
        withProject(files + ("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 0, coverage = null)
                })),
            )
            assertEquals(70.0, result.score)
        }
    }

    @Test
    fun `упавшие тесты без покрытия ограничивают score до 40`() {
        val files = (1..10).associate { "src/test/kotlin/Foo${it}Test.kt" to "class Foo${it}Test\n" }
        withProject(files + ("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, exitCode = 1, coverage = null)
                })),
            )
            assertEquals(40.0, result.score)
        }
    }

    @Test
    fun `без запуска score равен staticScore`() {
        withProject(mapOf("src/test/kotlin/FooTest.kt" to "class FooTest\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            // hasTestDir=true, testFiles=1 → 100 - (5-1)*5 = 80
            assertEquals(80.0, result.score)
        }
    }

    @Test
    fun `score всегда в диапазоне 0 до 100`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(150, 100))
                })),
            )
            assertTrue(result.score in 0.0..100.0, "score=${result.score}")
        }
    }

    // ---------- 7. Таймаут общего бюджета ----------

    @Test
    fun `исчерпание totalTimeout пропускает следующий план и даёт WARNING`() {
        withProject(
            mapOf(
                "a/package.json" to """{"name":"a"}""",
                "b/package.json" to """{"name":"b"}""",
            ),
        ) { dir ->
            val result = analyze(
                dir,
                properties = props {
                    enabled = true
                    mode = ExecutionMode.DOCKER
                    totalTimeout = Duration.ofMillis(1)
                },
                runners = listOf(fakeRunner(onRun = { p, _, budget ->
                    // искусственно «съедаем» бюджет
                    Thread.sleep(5)
                    outcome(plan = p, coverage = coverage(80, 100))
                })),
            )
            assertTrue(result.findings.any {
                it.severity == Severity.WARNING && it.message.contains("Общий лимит времени")
            })
        }
    }

    // ---------- 8. detectCoverageTooling ----------

    @Test
    fun `JaCoCo в build gradle даёт INFO при отсутствии покрытия`() {
        withProject(mapOf("build.gradle.kts" to "plugins { jacoco }\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("JaCoCo")
            })
        }
    }

    @Test
    fun `jest в package json даёт Istanbul`() {
        withProject(mapOf("package.json" to """{"devDependencies":{"jest":"29"}}""")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("Istanbul")
            })
        }
    }

    @Test
    fun `pytest-cov в requirements даёт pytest-cov`() {
        withProject(mapOf("requirements.txt" to "pytest-cov==4.0\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("pytest-cov")
            })
        }
    }

    @Test
    fun `simplecov в Gemfile даёт SimpleCov`() {
        withProject(mapOf("Gemfile" to "gem 'simplecov'\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("SimpleCov")
            })
        }
    }

    @Test
    fun `phpunit в composer json даёт PHPUnit`() {
        withProject(mapOf("composer.json" to """{"require-dev":{"phpunit/phpunit":"10"}}""")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("PHPUnit")
            })
        }
    }

    @Test
    fun `без инструментов покрытия INFO не добавляется`() {
        withProject(mapOf("README.md" to "# x\n")) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertFalse(result.findings.any {
                it.message.contains("настроен сбор покрытия")
            })
        }
    }

    // ---------- 9. Summary ----------

    @Test
    fun `summary без тестов и стеков содержит ожидаемые части`() {
        withProject(emptyMap()) { dir ->
            val result = analyze(dir, properties = props { enabled = false })
            assertContains(result.summary, "Тестовая директория: нет")
            assertContains(result.summary, "тестовых файлов: 0")
            assertContains(result.summary, "покрытие не измерено")
            assertContains(result.summary, "тесты не запускались")
        }
    }

    @Test
    fun `summary с покрытием содержит процент и дроби`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(1200, 1570))
                })),
            )
            assertContains(result.summary, "покрытие 76.4% (1200/1570)")
            assertContains(result.summary, "раннер: fake")
        }
    }

    @Test
    fun `summary при выбранном раннере но без запусков содержит пометку`() {
        withProject(
            mapOf(
                "build.gradle.kts" to "plugins {}\n",
                // план есть, но enabled=false — раннер выбран не будет,
                // поэтому проверяем случай, когда план пуст, а раннер есть
            ),
        ) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = false },
                runners = listOf(fakeRunner()),
            )
            assertContains(result.summary, "тесты не запускались")
        }
    }

    @Test
    fun `findings обрезаются до MAX_FINDINGS`() {
        // Много файлов с низким покрытием + findings по прогону → проверим, что размер ограничен 14
        val files = (1..20).map { FileCoverage("f$it.kt", 0, 100) }
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(40, 100, files))
                })),
            )
            assertTrue(result.findings.size <= 14, "findings=${result.findings.size}")
        }
    }

    // ---------- 10. Контракт с README ----------

    @Test
    fun `результат с покрытием 76_4 процента соответствует README`() {
        withProject(mapOf("build.gradle.kts" to "plugins {}\n")) { dir ->
            val result = analyze(
                dir,
                properties = props { enabled = true; mode = ExecutionMode.DOCKER },
                runners = listOf(fakeRunner(onRun = { p, _, _ ->
                    outcome(plan = p, coverage = coverage(1200, 1570))
                })),
            )
            // 100 * 76.43 / 80 = 95.54
            assertEquals(95.5, result.score, 0.1)
            assertTrue(result.findings.any {
                it.severity == Severity.INFO && it.message.contains("76.4%")
            })
            assertTrue(result.findings.any {
                it.severity == Severity.WARNING && it.message.contains("ниже целевого")
            })
        }
    }
}