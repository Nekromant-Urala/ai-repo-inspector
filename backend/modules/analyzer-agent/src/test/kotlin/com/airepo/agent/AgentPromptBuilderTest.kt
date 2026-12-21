package com.airepo.agent

import com.airepo.domain.CriterionResult
import com.airepo.domain.CustomCriterion
import com.airepo.domain.Finding
import com.airepo.domain.Severity
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentPromptBuilderTest {

    private val builder = AgentPromptBuilder()

    @Test
    fun `collectProjectFiles пропускает служебные директории, lock-файлы и бинарники`(@TempDir root: Path) {
        Files.createDirectories(root.resolve(".git/objects"))
        Files.createDirectories(root.resolve("node_modules/pkg"))
        Files.createDirectories(root.resolve("build/libs"))
        Files.createDirectories(root.resolve("src/main"))

        Files.writeString(root.resolve(".git/objects/pack"), "git")
        Files.writeString(root.resolve("node_modules/pkg/index.js"), "js")
        Files.writeString(root.resolve("build/libs/app.jar"), "jar")
        Files.writeString(root.resolve("package-lock.json"), "{}")
        Files.writeString(root.resolve("gradlew"), "#!/bin/sh")
        Files.writeString(root.resolve("bundle.min.js"), "minified")
        Files.writeString(root.resolve("logo.png"), "png")
        Files.writeString(root.resolve("src/main/App.kt"), "fun main() {}")
        Files.writeString(root.resolve("README.md"), "# Demo")

        val files = builder.collectProjectFiles(root)

        assertEquals(listOf("README.md", "src/main/App.kt"), files)
    }

    @Test
    fun `formatProjectTree обрабатывает пустой список и обрезку по maxFiles`() {
        assertEquals("(файлы не найдены)", builder.formatProjectTree(emptyList()))

        val formatted = builder.formatProjectTree(listOf("a.kt", "b.kt", "c.kt"), maxFiles = 2)
        assertTrue(formatted.contains("a.kt"))
        assertTrue(formatted.contains("b.kt"))
        assertFalse(formatted.contains("\nc.kt"))
        assertTrue(formatted.contains("[показано 2 из 3 файлов]"))
    }

    @Test
    fun `readReadme выбирает приоритетный файл, игнорирует бинарники и обрезает длинный текст`(@TempDir root: Path) {
        assertNull(builder.readReadme(root))

        Files.writeString(root.resolve("README.txt"), "text readme")
        Files.writeString(root.resolve("readme.md"), "A".repeat(20))

        val readme = builder.readReadme(root, maxChars = 10)
        assertEquals("AAAAAAAAAA\n... [обрезано]", readme)
    }

    @Test
    fun `readReadme возвращает null если единственный README содержит нулевой байт`(@TempDir root: Path) {
        Files.writeString(root.resolve("README.md"), "abc\u0000def")
        assertNull(builder.readReadme(root))
    }

    @Test
    fun `readRequestedFiles защищает от path traversal и соблюдает бюджет и лимиты`(@TempDir root: Path) {
        val outside = Files.writeString(root.parent.resolve("secret.txt"), "top-secret")
        try {
            Files.createDirectories(root.resolve("src"))
            Files.writeString(root.resolve("src/A.kt"), "1234567890")
            Files.writeString(root.resolve("src/B.kt"), "abcdefghij")
            Files.writeString(root.resolve("src/C.kt"), "zzzzzzzzzz")
            Files.writeString(root.resolve("src/Bin.dat"), "ok\u0000bin")

            val projectFiles = listOf("src/A.kt", "src/B.kt", "src/C.kt", "src/Bin.dat")
            val payload = builder.readRequestedFiles(
                root = root,
                requestedPaths = listOf(
                    "./src/a.kt",
                    "src/A.kt", // дубликат
                    "../secret.txt",
                    "src/Bin.dat",
                    "src/Missing.kt",
                    "/src/B.kt",
                    "src/C.kt",
                ),
                projectFiles = projectFiles,
                maxFiles = 5,
                maxFileChars = 6,
                maxTotalChars = 25,
            )

            assertEquals(listOf("src/A.kt", "src/B.kt"), payload.files.map { it.path })
            assertTrue(payload.files[0].content.startsWith("123456"))
            assertTrue(payload.files[0].content.endsWith("... [обрезано]"))
            // После первого файла (~20 символов) остаётся ~5 символов бюджета -> src/B.kt режется до 5, src/C.kt не влезает
            assertTrue("../secret.txt" in payload.missingPaths)
            assertTrue("src/Bin.dat" in payload.missingPaths)
            assertTrue("src/Missing.kt" in payload.missingPaths)
        } finally {
            Files.deleteIfExists(outside)
        }
    }

    @Test
    fun `промпты шага 1, шага 2 и рекомендаций включают ожидаемый контекст`() {
        val criterion = CustomCriterion("Документация", "0-10", "Проверить примеры запуска")

        val (selSys, selUser) = builder.selectFilesPrompt(criterion, "src/App.kt", null, maxSelectedFiles = 5)
        assertTrue(selSys.contains("не более 5 файлов"))
        assertTrue(selUser.contains("README в корне проекта отсутствует"))
        assertTrue(selUser.contains("Документация"))

        val payload = SelectedFilesPayload(
            files = listOf(LoadedFileContent("src/App.kt", "fun main() {}")),
            missingPaths = listOf("docs/missing.md"),
        )
        val (_, evalUser) = builder.evaluateWithSelectedFilesPrompt(criterion, "src/App.kt", "# Readme", payload)
        assertTrue(evalUser.contains("=== src/App.kt ==="))
        assertTrue(evalUser.contains("fun main() {}"))
        assertTrue(evalUser.contains("docs/missing.md"))
        assertTrue(evalUser.contains("# Readme"))

        val criteriaResults = listOf(
            CriterionResult(
                criterionId = "sec",
                criterionName = "Безопасность",
                score = 50.0,
                summary = "Есть ошибки",
                findings = listOf(
                    Finding(file = "a.kt", message = "info msg", severity = Severity.INFO),
                    Finding(file = "b.kt", message = "err 1", severity = Severity.ERROR),
                    Finding(file = "c.kt", message = "warn 2", severity = Severity.WARNING),
                    Finding(file = "d.kt", message = "err 3", severity = Severity.ERROR),
                    Finding(file = "e.kt", message = "warn 4", severity = Severity.WARNING),
                ),
            ),
        )
        val (_, recUser) = builder.recommendationsPrompt(criteriaResults, listOf(criterion))
        assertFalse(recUser.contains("info msg"))
        assertTrue(recUser.contains("err 1"))
        assertTrue(recUser.contains("err 3"))
        assertFalse(recUser.contains("warn 4")) // не более 3 замечаний на критерий
        assertTrue(recUser.contains("Документация"))
    }
}