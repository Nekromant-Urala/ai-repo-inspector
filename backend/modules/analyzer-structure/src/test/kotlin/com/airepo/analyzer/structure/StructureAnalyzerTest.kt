package com.airepo.analyzer.structure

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

class StructureAnalyzerTest {

    private fun Path.file(path: String, text: String = "") {
        val target = resolve(path)
        target.parent.createDirectories()
        target.writeText(text)
    }

    private fun analyze(root: Path) = StructureAnalyzer().analyze(
        AnalysisContext(root, RepositorySource(SourceType.GIT_URL, "https://github.com/test/repo")),
    )

    private fun Path.nested(vararg dirs: String) = dirs.forEach { file("$it/File.kt") }

    @Test
    fun `empty project gets error and zero`(@TempDir dir: Path) {
        val result = analyze(dir)
        assertEquals("structure", result.criterionId)
        assertEquals(0.0, result.score)
        assertEquals(Severity.ERROR, result.findings.single().severity)
    }

    @Test
    fun `nonexistent root does not throw`(@TempDir dir: Path) {
        assertEquals(0.0, analyze(dir.resolve("missing")).score)
    }

    @Test
    fun `flat project gets error and warning`(@TempDir dir: Path) {
        dir.file("Main.kt")
        val result = analyze(dir)
        assertEquals(0.0, result.score)
        assertEquals(listOf(Severity.ERROR, Severity.WARNING), result.findings.map { it.severity })
    }

    @Test
    fun `score grows with meaningful directories up to 100`(@TempDir dir: Path) {
        val names = listOf("src", "lib", "app", "core", "docs", "config")
        val expected = listOf(25.0, 50.0, 75.0, 100.0, 100.0, 100.0)
        names.zip(expected).forEach { (name, score) ->
            dir.nested(name)
            assertEquals(score, analyze(dir).score, name)
        }
    }

    @Test
    fun `unknown directories give no points`(@TempDir dir: Path) {
        dir.nested("foo", "bar")
        val result = analyze(dir)
        assertEquals(0.0, result.score)
        assertTrue(result.findings.isEmpty())
    }

    @Test
    fun `exactly half of files in root is not flat`(@TempDir dir: Path) {
        dir.nested("src", "lib")
        dir.file("a.txt")
        dir.file("b.txt")
        assertEquals(50.0, analyze(dir).score)
    }

    @Test
    fun `flat project loses 20 points`(@TempDir dir: Path) {
        dir.nested("src", "lib")
        listOf("a", "b", "c").forEach { dir.file("$it.txt") }
        val result = analyze(dir)
        assertEquals(30.0, result.score)
        assertEquals(Severity.WARNING, result.findings.single().severity)
    }

    @Test
    fun `penalty does not make score negative`(@TempDir dir: Path) {
        dir.nested("foo")
        dir.file("a.txt")
        dir.file("b.txt")
        assertEquals(0.0, analyze(dir).score)
    }

    @Test
    fun `hidden directories are not counted as root directories`(@TempDir dir: Path) {
        dir.nested(".github", ".idea")
        assertTrue(analyze(dir).findings.any { it.severity == Severity.ERROR })
    }

    @Test
    fun `git internals do not hide a flat layout`(@TempDir dir: Path) {
        dir.nested("src")
        listOf("a", "b", "c").forEach { dir.file("$it.txt") }
        repeat(10) { dir.file(".git/objects/object$it") }
        assertTrue(analyze(dir).findings.any { "плоским" in it.message })
    }

    @Test
    fun `well structured project can reach 100`(@TempDir dir: Path) {
        dir.nested("src", "lib", "docs", "config")
        assertEquals(100.0, analyze(dir).score)
    }
}
