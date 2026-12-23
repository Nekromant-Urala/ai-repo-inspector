package com.airepo.analyzer.code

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

class CodeQualityAnalyzerEdgeCasesTest {

    private fun Path.file(path: String, text: String = "") {
        val target = resolve(path)
        target.parent.createDirectories()
        target.writeText(text)
    }

    private fun analyze(root: Path) = CodeQualityAnalyzer().analyze(
        AnalysisContext(root, RepositorySource(SourceType.GIT_URL, "https://github.com/test/repo")),
    )

    private fun Path.config() = file(".editorconfig", "root = true")

    @Test
    fun `missing linter config costs 40 points`(@TempDir dir: Path) {
        val result = analyze(dir)
        assertEquals(60.0, result.score)
        assertEquals(Severity.WARNING, result.findings.single().severity)
    }

    @Test
    fun `every listed linter config is recognised`(@TempDir dir: Path) {
        val configs = listOf(
            ".editorconfig", ".eslintrc", ".eslintrc.js", ".eslintrc.json", ".eslintrc.yml",
            "eslint.config.js", ".prettierrc", ".prettierrc.json", ".ktlint", "pyproject.toml",
            "setup.cfg", "tox.ini", ".flake8", ".golangci.yml", "rustfmt.toml", "clippy.toml",
        )
        configs.forEachIndexed { i, config ->
            val root = dir.resolve("case$i")
            root.file(config)
            assertEquals(100.0, analyze(root).score, config)
        }
    }

    @Test
    fun `FIXME and HACK are warnings and TODO is info`(@TempDir dir: Path) {
        val expected = mapOf("TODO" to Severity.INFO, "FIXME" to Severity.WARNING, "HACK" to Severity.WARNING)
        for ((marker, severity) in expected) {
            val root = dir.resolve(marker)
            root.config()
            root.file("Main.kt", "// $marker")
            assertEquals(severity, analyze(root).findings.single().severity, marker)
        }
    }

    @Test
    fun `lowercase markers are ignored`(@TempDir dir: Path) {
        dir.config()
        dir.file("Main.kt", "// todo fixme hack")
        assertEquals(100.0, analyze(dir).score)
    }

    @Test
    fun `several markers in one file count once`(@TempDir dir: Path) {
        dir.config()
        dir.file("Main.kt", "// TODO\n// FIXME\n// HACK")
        val result = analyze(dir)
        assertEquals(95.0, result.score)
        assertEquals(1, result.findings.single().line)
    }

    @Test
    fun `marker penalty is capped at 30 and findings at 10`(@TempDir dir: Path) {
        repeat(12) { dir.file("File$it.kt", "// TODO") }
        val withoutConfig = analyze(dir)
        assertEquals(30.0, withoutConfig.score)
        assertEquals(10, withoutConfig.findings.size)
        assertTrue("12" in withoutConfig.summary)

        dir.config()
        val withConfig = analyze(dir)
        assertEquals(70.0, withConfig.score)
        assertEquals(10, withConfig.findings.size)
    }

    @Test
    fun `all ignored directories are skipped at any depth`(@TempDir dir: Path) {
        dir.config()
        for (ignored in listOf("node_modules", "build", "dist", "target", ".git", "vendor", "out", "bin")) {
            dir.file("$ignored/A.kt", "// TODO")
            dir.file("module/$ignored/B.kt", "// TODO")
        }
        assertEquals(100.0, analyze(dir).score)
    }

    @Test
    fun `only source extensions are scanned regardless of case`(@TempDir dir: Path) {
        dir.config()
        dir.file("notes.md", "TODO")
        dir.file("data.json", "TODO")
        dir.file("Main.KT", "// TODO")
        assertEquals(95.0, analyze(dir).score)
    }

    @Test
    fun `files over 2 MB are skipped`(@TempDir dir: Path) {
        dir.config()
        dir.file("Huge.kt", "// TODO\n" + "x".repeat(2 * 1024 * 1024))
        assertEquals(100.0, analyze(dir).score)
    }

    @Test
    fun `directories only ending with an ignored name are scanned`(@TempDir dir: Path) {
        dir.config()
        for (folder in listOf("rebuild", "layout", "cabin")) dir.file("$folder/Main.kt", "// TODO")
        assertEquals(85.0, analyze(dir).score)
    }

    @Test
    fun `files between 1 and 2 MB are scanned`(@TempDir dir: Path) {
        dir.config()
        dir.file("Big.kt", "// TODO\n" + "x".repeat(1_500_000))
        assertEquals(95.0, analyze(dir).score)
    }
}
