package com.airepo.web

import com.airepo.analyzer.AnalysisContext
import com.airepo.analyzer.code.CodeQualityAnalyzer
import com.airepo.analyzer.git.GitHistoryAnalyzer
import com.airepo.analyzer.readme.ReadmeAnalyzer
import com.airepo.analyzer.security.SecurityAnalyzer
import com.airepo.analyzer.structure.StructureAnalyzer
import com.airepo.analyzer.tests.TestsCoverageAnalyzer
import com.airepo.analyzer.tests.TestsModuleProperties
import com.airepo.analyzer.tests.coverage.CoverageReport
import com.airepo.analyzer.tests.exec.ExecutionMode
import com.airepo.analyzer.tests.exec.TestRunOutcome
import com.airepo.analyzer.tests.exec.TestRunner
import com.airepo.analyzer.tests.stack.TestStackPlan
import com.airepo.domain.AnalysisReport
import com.airepo.domain.CriterionResult
import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Аудит-тест корректности расчёта оценок по всем встроенным критериям и overallScore.
 * Не изменяет базовый код: прогоняет реальные анализаторы на контрольных сценариях,
 * проверяет работоспособность и печатает человекочитаемую сводку по заметкам.
 */
class CriterionScoringAuditTest {

    private enum class AuditStatus { OK, ISSUE_CONFIRMED, SKIPPED }

    private data class AuditEntry(
        val criterion: String,
        val scenario: String,
        val actualScore: Double?,
        val expectedNote: String,
        val status: AuditStatus,
        val details: String,
    )

    @Test
    fun `проверка корректности оценок по всем критериям и печать сводки`(@TempDir tempRoot: Path) {
        val entries = mutableListOf<AuditEntry>()

        // 1. README
        entries += auditReadmeShortDummy(tempRoot.resolve("readme-short"))
        entries += auditReadmeSubstringFalsePositive(tempRoot.resolve("readme-substring"))
        entries += auditReadmeMonorepoFalsePenalty(tempRoot.resolve("readme-monorepo"))

        // 2. Качество кода
        entries += auditCodeQualitySubfolderConfig(tempRoot.resolve("code-monorepo"))
        entries += auditCodeQualityMultipleMarkersInSingleFile(tempRoot.resolve("code-markers"))
        entries += auditCodeQualityEmptyProjectWithLinter(tempRoot.resolve("code-empty"))

        // 3. Структура проекта
        entries += auditStructureStandardRootFiles(tempRoot.resolve("structure-root"))
        entries += auditStructureCountsDotGitInSummary(tempRoot.resolve("structure-dotgit"))

        // 4. Git-история
        entries += auditGitSingleCommitScore(tempRoot.resolve("git-single"))

        // 5. Безопасность
        entries += auditSecurityTestFilesAndSingleBreak(tempRoot.resolve("security-tests"))

        // 6. Покрытие тестами
        entries += auditTestsFailedWithCoverageVsPassedWithout(tempRoot.resolve("tests-scoring"))

        // 7. Итоговый балл отчёта
        entries += auditOverallScoreForArchive()

        val summary = formatSummary(entries)
        println(summary)

        assertTrue(entries.isNotEmpty())
        assertTrue(
            entries.mapNotNull { it.actualScore }.all { it in 0.0..100.0 && !it.isNaN() },
            "Все оценки должны находиться в диапазоне 0..100",
        )
    }

    private fun auditReadmeShortDummy(dir: Path): AuditEntry {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("README.md"), "install build run usage")
        val res = ReadmeAnalyzer().analyze(ctx(dir))
        val hasLengthWarning = res.findings.any { it.message.contains("короткий") }
        val confirmed = res.score == 100.0 && hasLengthWarning
        return AuditEntry(
            criterion = "README",
            scenario = "Пустой/сверхкороткий README (< 200 символов) с 4 ключевыми словами",
            actualScore = res.score,
            expectedNote = "Штраф за длину < 200 не вычитается из балла",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = if (confirmed) "WARNING добавлен, но оценка всё равно 100.0" else "Оценка снижена за короткий README",
        )
    }

    private fun auditReadmeSubstringFalsePositive(dir: Path): AuditEntry {
        Files.createDirectories(dir)
        Files.writeString(
            dir.resolve("README.md"),
            "This runtime library handles rebuild and restart flows cleanly. ".repeat(5),
        )
        val res = ReadmeAnalyzer().analyze(ctx(dir))
        val confirmed = res.score >= 75.0
        return AuditEntry(
            criterion = "README",
            scenario = "Слова без разделов ('runtime', 'rebuild', 'restart')",
            actualScore = res.score,
            expectedNote = "Поиск подстрок без границ слов засчитывает лишние разделы",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = "${res.summary} (ожидалось 0/4 разделов)",
        )
    }

    private fun auditReadmeMonorepoFalsePenalty(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve("backend"))
        Files.createDirectories(dir.resolve("frontend"))
        Files.writeString(dir.resolve("backend/build.gradle.kts"), "plugins {}")
        Files.writeString(dir.resolve("frontend/package.json"), "{}")
        Files.writeString(
            dir.resolve("README.md"),
            "## Install\nnpm install\n## Build\ngradlew build\n## Run\ngradlew run\n## Usage\nopen ui\n" +
                "Описание проекта для преодоления порога в 200 символов.",
        )
        val res = ReadmeAnalyzer().analyze(ctx(dir))
        val confirmed = res.score < 100.0
        return AuditEntry(
            criterion = "README",
            scenario = "Монорепозиторий (build.gradle.kts в backend/, package.json в frontend/)",
            actualScore = res.score,
            expectedNote = "Ищет файлы сборки только в корне -> ложный штраф -10 за каждый стек",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.findings.joinToString("; ") { it.message },
        )
    }

    private fun auditCodeQualitySubfolderConfig(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve("frontend/src"))
        Files.writeString(dir.resolve("frontend/.eslintrc.json"), "{}")
        Files.writeString(dir.resolve("frontend/src/app.ts"), "export const x = 1;")
        val res = CodeQualityAnalyzer().analyze(ctx(dir))
        val confirmed = res.score == 60.0
        return AuditEntry(
            criterion = "Качество кода",
            scenario = "Конфиг линтера в подпапке (frontend/.eslintrc.json)",
            actualScore = res.score,
            expectedNote = "Ищет конфиг только в корне -> штраф -40",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.summary,
        )
    }

    private fun auditCodeQualityMultipleMarkersInSingleFile(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve("src"))
        Files.writeString(dir.resolve(".editorconfig"), "root = true")
        val badLines = (1..5).joinToString("\n") { "// FIXME: fix $it\n// HACK: hack $it" }
        Files.writeString(dir.resolve("src/Main.kt"), badLines)
        val res = CodeQualityAnalyzer().analyze(ctx(dir))
        val confirmed = res.score == 95.0
        return AuditEntry(
            criterion = "Качество кода",
            scenario = "1 файл с 10 маркерами (5 FIXME + 5 HACK)",
            actualScore = res.score,
            expectedNote = "Считается только первый маркер на файл (-5 вместо учёта всех маркеров)",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.summary,
        )
    }

    private fun auditCodeQualityEmptyProjectWithLinter(dir: Path): AuditEntry {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve(".editorconfig"), "root = true")
        val res = CodeQualityAnalyzer().analyze(ctx(dir))
        val confirmed = res.score == 100.0
        return AuditEntry(
            criterion = "Качество кода",
            scenario = "Проект без файлов исходного кода, но с .editorconfig",
            actualScore = res.score,
            expectedNote = "Ставит 100.0 даже при 0 исходников",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.summary,
        )
    }

    private fun auditStructureStandardRootFiles(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve("src"))
        Files.writeString(dir.resolve("src/Main.kt"), "fun main() {}")
        Files.writeString(dir.resolve("src/Helper.kt"), "fun help() {}")
        Files.writeString(dir.resolve("README.md"), "# Doc")
        Files.writeString(dir.resolve("LICENSE"), "MIT")
        Files.writeString(dir.resolve("build.gradle.kts"), "plugins {}")
        Files.writeString(dir.resolve("settings.gradle.kts"), "rootProject.name = \"demo\"")

        val res = StructureAnalyzer().analyze(ctx(dir))
        val confirmed = res.score < 50.0 && res.findings.any { it.message.contains("плоским") }
        return AuditEntry(
            criterion = "Структура проекта",
            scenario = "2 файла в src/ + 4 обязательных корневых файла (README, LICENSE, Gradle)",
            actualScore = res.score,
            expectedNote = "Корневые манифесты штрафуют структуру и вызывают warning 'плоский'",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.summary,
        )
    }

    private fun auditStructureCountsDotGitInSummary(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve(".git/objects/aa"))
        Files.createDirectories(dir.resolve("src"))
        Files.writeString(dir.resolve(".git/objects/aa/bb"), "git-obj")
        Files.writeString(dir.resolve("src/Main.kt"), "fun main() {}")

        val res = StructureAnalyzer().analyze(ctx(dir))
        val confirmed = res.summary.contains("всего в проекте: 2")
        return AuditEntry(
            criterion = "Структура проекта",
            scenario = "Наличие служебной папки .git/ с файлами без точки в имени",
            actualScore = res.score,
            expectedNote = "FileUtils.listFilesRecursively включает файлы внутри .git/ в общее число",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.summary,
        )
    }

    private fun auditGitSingleCommitScore(dir: Path): AuditEntry {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("README.md"), "hello")

        val gitAvailable = runCatching {
            val init = ProcessBuilder("git", "init").directory(dir.toFile()).start()
            init.waitFor() == 0
        }.getOrDefault(false)

        if (!gitAvailable) {
            return AuditEntry(
                criterion = "Git-история",
                scenario = "Единственный коммит 'feat: initial commit'",
                actualScore = null,
                expectedNote = "git CLI недоступен в среде запуска",
                status = AuditStatus.SKIPPED,
                details = "Пропущено: команда git не найдена",
            )
        }

        fun git(vararg args: String) {
            val proc = ProcessBuilder("git", *args)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        }

        git("config", "user.name", "Test User")
        git("config", "user.email", "test@example.com")
        git("add", ".")
        git("commit", "-m", "feat: initial commit")

        val res = GitHistoryAnalyzer().analyze(ctx(dir))
        val confirmed = res.score >= 80.0
        return AuditEntry(
            criterion = "Git-история",
            scenario = "Репозиторий с единственным коммитом 'feat: initial commit'",
            actualScore = res.score,
            expectedNote = "1 коммит без истории разработки получает 85.0 баллов",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = res.summary,
        )
    }

    private fun auditSecurityTestFilesAndSingleBreak(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve("src/test"))
        Files.writeString(
            dir.resolve("src/test/AuthTest.kt"),
            """
            val api_key = "demo_test_key_12345"
            val token = "demo_test_token_12345"
            """.trimIndent(),
        )
        val res = SecurityAnalyzer().analyze(ctx(dir))
        val confirmed = res.score == 85.0 && res.findings.size == 1
        return AuditEntry(
            criterion = "Безопасность",
            scenario = "Тестовый файл с 2 фейковыми секретами",
            actualScore = res.score,
            expectedNote = "Сканируются тесты, но из-за break учитывается только 1 секрет из 2",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = "${res.summary} Замечаний: ${res.findings.size}",
        )
    }

    private fun auditTestsFailedWithCoverageVsPassedWithout(dir: Path): AuditEntry {
        Files.createDirectories(dir.resolve("src/test"))
        Files.writeString(dir.resolve("build.gradle.kts"), "plugins {}")
        repeat(5) { idx ->
            Files.writeString(dir.resolve("src/test/Demo${idx}Test.kt"), "class Demo${idx}Test")
        }

        fun analyzerWithOutcome(exitCode: Int, coverage: CoverageReport?): TestsCoverageAnalyzer {
            val runner = object : TestRunner {
                override val mode: ExecutionMode = ExecutionMode.DOCKER
                override val name: String = "fake-docker"
                override val priority: Int = 100
                override fun isAvailable(): Boolean = true
                override fun run(plan: TestStackPlan, projectRoot: Path): TestRunOutcome =
                    TestRunOutcome(
                        runner = name,
                        plan = plan,
                        exitCode = exitCode,
                        timedOut = false,
                        duration = Duration.ZERO,
                        output = "",
                        coverage = coverage,
                    )
            }
            return TestsCoverageAnalyzer(TestsModuleProperties(), listOf(runner))
        }

        val failedWithCov = analyzerWithOutcome(1, CoverageReport(100, 100, "JaCoCo")).analyze(ctx(dir))
        val passedNoCov = analyzerWithOutcome(0, null).analyze(ctx(dir))
        val confirmed = failedWithCov.score > passedNoCov.score

        return AuditEntry(
            criterion = "Покрытие тестами",
            scenario = "Упавшие тесты со 100% покрытием vs зелёные тесты без отчёта покрытия",
            actualScore = failedWithCov.score,
            expectedNote = "Упавшие тесты (${failedWithCov.score}) оценены выше прошедших (${passedNoCov.score})",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = "failed+cov=${failedWithCov.score}, passed+nocov=${passedNoCov.score}",
        )
    }

    private fun auditOverallScoreForArchive(): AuditEntry {
        val report = AnalysisReport(
            checkId = 1L,
            source = RepositorySource(SourceType.ARCHIVE, "project.zip"),
            criteria = listOf(
                CriterionResult("readme", "README", 100.0, "ok"),
                CriterionResult("code-quality", "Качество кода", 100.0, "ok"),
                CriterionResult("tests", "Покрытие тестами", 100.0, "ok"),
                CriterionResult("structure", "Структура проекта", 100.0, "ok"),
                CriterionResult("security", "Безопасность", 100.0, "ok"),
                CriterionResult("git", "История коммитов", 0.0, "Архив без .git"),
            ),
        )
        val confirmed = report.overallScore < 90.0
        return AuditEntry(
            criterion = "Общая оценка (overallScore)",
            scenario = "ZIP-архив (без .git), все применимые критерии = 100",
            actualScore = report.overallScore,
            expectedNote = "Неприменимый git=0.0 занижает итоговый балл на ~16.7",
            status = if (confirmed) AuditStatus.ISSUE_CONFIRMED else AuditStatus.OK,
            details = "overallScore = ${fmt(report.overallScore)}/100",
        )
    }

    private fun ctx(dir: Path) = AnalysisContext(
        rootDir = dir,
        source = RepositorySource(SourceType.GIT_URL, "https://github.com/owner/project"),
    )

    private fun fmt(value: Double?): String =
        if (value == null) "—" else String.format(Locale.US, "%.1f", value)

    private fun formatSummary(entries: List<AuditEntry>): String = buildString {
        val line = "=".repeat(92)
        appendLine()
        appendLine(line)
        appendLine("СВОДКА АУДИТА ПОДСЧЁТА ОЦЕНОК ПО КРИТЕРИЯМ")
        appendLine(line)
        entries.forEachIndexed { index, e ->
            val tag = when (e.status) {
                AuditStatus.OK -> "[OK]"
                AuditStatus.ISSUE_CONFIRMED -> "[ПРОБЛЕМА ПОДТВЕРЖДЕНА]"
                AuditStatus.SKIPPED -> "[ПРОПУЩЕНО]"
            }
            appendLine("${index + 1}. $tag ${e.criterion} | Оценка: ${fmt(e.actualScore)}")
            appendLine("   Сценарий : ${e.scenario}")
            appendLine("   Заметка  : ${e.expectedNote}")
            appendLine("   Факт     : ${e.details}")
            appendLine("-".repeat(92))
        }
        val confirmedCount = entries.count { it.status == AuditStatus.ISSUE_CONFIRMED }
        val okCount = entries.count { it.status == AuditStatus.OK }
        val skippedCount = entries.count { it.status == AuditStatus.SKIPPED }
        appendLine("Итого проверок: ${entries.size} | Подтверждено проблем: $confirmedCount | OK: $okCount | Пропущено: $skippedCount")
        appendLine(line)
    }
}