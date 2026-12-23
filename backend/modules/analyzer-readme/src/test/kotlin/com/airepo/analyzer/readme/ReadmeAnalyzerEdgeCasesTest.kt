package com.airepo.analyzer.readme

import com.airepo.analyzer.AnalysisContext
import com.airepo.domain.RepositorySource
import com.airepo.domain.Severity
import com.airepo.domain.SourceType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReadmeAnalyzerEdgeCasesTest {

    private fun Path.file(path: String, text: String = "") {
        val target = resolve(path)
        target.parent.createDirectories()
        target.writeText(text)
    }

    private fun analyze(root: Path) = ReadmeAnalyzer().analyze(
        AnalysisContext(root, RepositorySource(SourceType.GIT_URL, "https://github.com/test/repo")),
    )

    private val allSections = "install build run usage"

    private fun Path.readme(text: String) = file("README.md", text)

    @Test
    fun `finds README under every supported name in root and docs`(@TempDir dir: Path) {
        val names = listOf("README.md", "Readme.md", "readme.md", "README.MD", "README", "README.txt")
        (names + names.map { "docs/$it" }).forEachIndexed { i, name ->
            val root = dir.resolve("case$i")
            root.file(name, allSections)
            assertEquals(100.0, analyze(root).score, name)
        }
    }

    @Test
    fun `root README wins over docs README`(@TempDir dir: Path) {
        dir.readme(allSections)
        dir.file("docs/README.md", "empty")
        assertEquals(100.0, analyze(dir).score)
    }

    @Test
    fun `directory named README md is not a README`(@TempDir dir: Path) {
        dir.resolve("README.md").createDirectories()
        val result = analyze(dir)
        assertEquals(0.0, result.score)
        assertEquals(Severity.ERROR, result.findings.single().severity)
    }

    @Test
    fun `length warning appears below 200 characters only`(@TempDir dir: Path) {
        fun warned(length: Int): Boolean {
            dir.readme(allSections.padEnd(length, '.'))
            return analyze(dir).findings.any { "слишком короткий" in it.message }
        }
        assertTrue(warned(199))
        assertTrue(!warned(200))
    }

    @Test
    fun `each found section adds 25 points and each missing one is reported`(@TempDir dir: Path) {
        val words = allSections.split(" ")
        for (count in 0..4) {
            dir.readme(words.take(count).joinToString(" ").padEnd(200, '.'))
            val result = analyze(dir)
            assertEquals(count * 25.0, result.score)
            assertEquals(4 - count, result.findings.size)
            assertTrue("$count/4" in result.summary)
        }
    }

    @Test
    fun `section keywords are case insensitive and support Russian and start`(@TempDir dir: Path) {
        for (text in listOf("INSTALL BUILD START USAGE", "УСТАНОВКА СБОРКА ЗАПУСК ИСПОЛЬЗОВАНИЕ")) {
            dir.readme(text)
            assertEquals(100.0, analyze(dir).score, text)
        }
    }

    @Test
    fun `gradle mention without build file costs 10 points`(@TempDir dir: Path) {
        dir.readme("$allSections gradle")
        val result = analyze(dir)
        assertEquals(90.0, result.score)
        assertTrue(result.findings.any { it.severity == Severity.INFO && "Gradle" in it.message })
    }

    @Test
    fun `groovy build gradle satisfies gradle mention`(@TempDir dir: Path) {
        dir.readme("$allSections gradle")
        dir.file("build.gradle")
        assertEquals(100.0, analyze(dir).score)
    }

    @Test
    fun `every JS package manager requires package json`(@TempDir dir: Path) {
        for (manager in listOf("npm", "yarn", "pnpm")) {
            val root = dir.resolve(manager)
            root.readme("$allSections $manager")
            assertEquals(90.0, analyze(root).score, manager)
            root.file("package.json", "{}")
            assertEquals(100.0, analyze(root).score, manager)
        }
    }

    @Test
    fun `penalties add up and score never drops below zero`(@TempDir dir: Path) {
        dir.readme("$allSections gradle npm")
        assertEquals(80.0, analyze(dir).score)
        dir.readme("gradle npm")
        assertEquals(0.0, analyze(dir).score)
    }

    @Test
    fun `common word forms still count as sections`(@TempDir dir: Path) {
        val texts = listOf(
            "## Installation\n## Building\n## Getting started\n## Usage",
            "npm install; npm run build; Quickstart; usage:",
            "./gradlew bootRun, build, installing, usage",
            "Установка, сборка, для запуска; использование",
        )
        for (text in texts) {
            dir.readme(text)
            assertTrue("4/4" in analyze(dir).summary, text)
        }
    }

    @Test
    fun `keywords inside other words do not count as sections`(@TempDir dir: Path) {
        dir.readme("runtime builder uninstalled")
        assertEquals(0.0, analyze(dir).score)
    }
}
