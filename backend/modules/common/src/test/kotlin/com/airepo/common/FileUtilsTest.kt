package com.airepo.common

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileUtilsTest {

    @Test
    fun `listFilesRecursively возвращает обычные файлы рекурсивно и скрывает файлы с точкой`(@TempDir root: Path) {
        Files.createDirectories(root.resolve("src/nested"))
        val top = Files.writeString(root.resolve("README.md"), "readme")
        val nested = Files.writeString(root.resolve("src/nested/App.kt"), "fun main() {}")
        Files.writeString(root.resolve(".gitignore"), "*.log")
        Files.writeString(root.resolve("src/.hidden"), "secret")

        val files = FileUtils.listFilesRecursively(root)

        assertEquals(setOf(top, nested), files.toSet())
    }

    @Test
    fun `listFilesRecursively для несуществующей или пустой директории возвращает пустой список`(@TempDir root: Path) {
        assertTrue(FileUtils.listFilesRecursively(root).isEmpty())
        assertTrue(FileUtils.listFilesRecursively(root.resolve("missing")).isEmpty())
    }

    @Test
    fun `extensionOf корректно определяет расширения в нижнем регистре`() {
        assertEquals("kt", FileUtils.extensionOf(Path.of("Main.kt")))
        assertEquals("kts", FileUtils.extensionOf(Path.of("dir/build.gradle.kts")))
        assertEquals("md", FileUtils.extensionOf(Path.of("README.MD")))
        assertEquals("", FileUtils.extensionOf(Path.of("Makefile")))
        assertEquals("gitignore", FileUtils.extensionOf(Path.of(".gitignore")))
    }

    @Test
    fun `readTextSafely учитывает ограничение maxBytes и отсутствующие или невалидные файлы`(@TempDir root: Path) {
        val exact = Files.writeString(root.resolve("exact.txt"), "12345")
        val tooBig = Files.writeString(root.resolve("big.txt"), "123456")
        val invalidUtf8 = Files.write(
            root.resolve("binary.bin"),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()),
        )

        assertEquals("12345", FileUtils.readTextSafely(exact, maxBytes = 5))
        assertNull(FileUtils.readTextSafely(tooBig, maxBytes = 5))
        assertNull(FileUtils.readTextSafely(root.resolve("missing.txt")))
        assertNull(FileUtils.readTextSafely(invalidUtf8))
    }
}