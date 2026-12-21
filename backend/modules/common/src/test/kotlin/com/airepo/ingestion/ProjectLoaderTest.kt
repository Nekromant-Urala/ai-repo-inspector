package com.airepo.ingestion

import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectLoaderTest {

    private fun newLoader(baseDir: Path): Pair<ProjectLoader, MutableList<Path>> {
        val created = mutableListOf<Path>()
        val loader = ProjectLoader {
            Files.createTempDirectory(baseDir, "ws-").also { created += it }
        }
        return loader to created
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) {
                    zip.write(content)
                }
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `ARCHIVE с одной корневой папкой разворачивается в неё и удаляется при close`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)
        val archive = zipOf(
            linkedMapOf(
                "my-project/" to byteArrayOf(),
                "my-project/README.md" to "# Demo".toByteArray(),
                "my-project/src/Main.kt" to "fun main() {}".toByteArray(),
            ),
        )

        val loaded = loader.load(RepositorySource(SourceType.ARCHIVE, "demo.zip"), archive)
        try {
            assertEquals(workspaces.single().resolve("my-project"), loaded.rootDir)
            assertEquals(workspaces.single(), loaded.workspace)
            assertEquals("# Demo", Files.readString(loaded.rootDir.resolve("README.md")))
            assertTrue(Files.isRegularFile(loaded.rootDir.resolve("src/Main.kt")))
        } finally {
            loaded.close()
        }

        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `ARCHIVE с несколькими корневыми файлами оставляет rootDir равным workspace`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)
        val archive = zipOf(
            linkedMapOf(
                "README.md" to "hello".toByteArray(),
                "src/App.kt" to "class App".toByteArray(),
            ),
        )

        loader.load(RepositorySource(SourceType.ARCHIVE, "flat.zip"), archive).use { loaded ->
            assertEquals(workspaces.single(), loaded.rootDir)
            assertTrue(Files.isRegularFile(loaded.rootDir.resolve("README.md")))
            assertTrue(Files.isRegularFile(loaded.rootDir.resolve("src/App.kt")))
        }
    }

    @Test
    fun `ARCHIVE без массива байтов или с пустым ZIP отклоняется с очисткой workspace`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)

        assertFailsWith<IllegalArgumentException> {
            loader.load(RepositorySource(SourceType.ARCHIVE, "empty.zip"), null)
        }
        assertFailsWith<IllegalArgumentException> {
            loader.load(RepositorySource(SourceType.ARCHIVE, "broken.zip"), byteArrayOf(1, 2, 3))
        }
        assertTrue(workspaces.all { !Files.exists(it) })
    }

    @Test
    fun `ARCHIVE с path traversal выбрасывает SecurityException и очищает workspace`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)
        val maliciousZip = zipOf(mapOf("../../escaped.txt" to "pwn".toByteArray()))

        assertFailsWith<SecurityException> {
            loader.load(RepositorySource(SourceType.ARCHIVE, "evil.zip"), maliciousZip)
        }
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `ARCHIVE с более чем 10000 записями отклоняется и очищает workspace`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            repeat(10_001) { idx ->
                zip.putNextEntry(ZipEntry("f$idx.txt"))
                zip.closeEntry()
            }
        }

        assertFailsWith<IllegalArgumentException> {
            loader.load(RepositorySource(SourceType.ARCHIVE, "many.zip"), out.toByteArray())
        }
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `GIT_URL отклоняет опасные или неподдерживаемые схемы URL и очищает workspace`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)

        val invalidUrls = listOf(
            "-uext::evil",
            "file:///etc/passwd",
            "ssh://git@github.com/owner/repo.git",
            "ftp://example.com/repo.git",
            "not a url",
        )

        invalidUrls.forEach { url ->
            assertFailsWith<IllegalArgumentException>("Ожидалась ошибка для $url") {
                loader.load(RepositorySource(SourceType.GIT_URL, url))
            }
        }
        assertTrue(workspaces.all { !Files.exists(it) })
    }

    @Test
    fun `GIT_URL при недоступном репозитории выбрасывает IllegalStateException и очищает workspace`(@TempDir tempDir: Path) {
        val (loader, workspaces) = newLoader(tempDir)
        val unusedPort = ServerSocket(0).use { it.localPort }

        assertFailsWith<IllegalStateException> {
            loader.load(RepositorySource(SourceType.GIT_URL, "http://127.0.0.1:$unusedPort/owner/repo.git"))
        }
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `LoadedProject close удаляет read-only файлы и допускает повторный вызов`(@TempDir tempDir: Path) {
        val workspace = Files.createDirectory(tempDir.resolve("ws"))
        val readOnly = Files.writeString(workspace.resolve("locked.txt"), "data")
        readOnly.toFile().setReadOnly()

        val loaded = LoadedProject(
            rootDir = workspace,
            source = RepositorySource(SourceType.ARCHIVE, "demo.zip"),
            workspace = workspace,
        )

        loaded.close()
        assertFalse(Files.exists(workspace))

        loaded.close() // повторный вызов не падает
    }
}