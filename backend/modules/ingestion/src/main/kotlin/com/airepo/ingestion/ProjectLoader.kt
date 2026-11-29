package com.airepo.ingestion

import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

@Component
class ProjectLoader(
    /** Фабрика временной рабочей директории. В проде — из конфига, в тестах — в `build/`. */
    private val workDirProvider: () -> Path = { Files.createTempDirectory("airepo-") },
) {
    private val log = LoggerFactory.getLogger(ProjectLoader::class.java)

    private val cloneTimeoutSeconds = 180L

    fun load(source: RepositorySource, archive: ByteArray? = null): LoadedProject {
        val target = workDirProvider()
        return try {
            when (source.type) {
                SourceType.GIT_URL -> cloneGit(source, target)
                SourceType.ARCHIVE -> extractArchive(source, target, requireNotNull(archive))
            }
        } catch (e: Exception) {
            removeWorkspace(target)
            throw e
        }
    }

    /**
     * Клонирует репозиторий по [source.value] с полной историей и всеми ветками,
     * чтобы analyzer-git мог оценить дерево коммитов и вклад участников.
     */
    private fun cloneGit(source: RepositorySource, target: Path): LoadedProject {
        val url = source.value.trim()
        validateGitUrl(url)

        val dest = target.resolve("repository")
        val process = ProcessBuilder(
            "git",
            "clone",
            "--no-single-branch",
            "--",
            url,
            dest.absolutePathString(),
        ).apply {
            redirectErrorStream(true)
            environment()["GIT_TERMINAL_PROMPT"] = "0"
        }.start()

        // Читаем stdout/stderr асинхронно, чтобы процесс не завис при переполнении буфера
        val outputFuture = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader().use { it.readText() }
        }

        val finished = process.waitFor(cloneTimeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("git clone timed out after ${cloneTimeoutSeconds}s for $url")
        }

        val output = runCatching { outputFuture.get(5, TimeUnit.SECONDS) }.getOrDefault("")
        val exit = process.exitValue()
        if (exit != 0) {
            throw IllegalStateException("git clone failed ($exit): $output")
        }

        log.info("Cloned {} into {}", url, dest)
        return LoadedProject(rootDir = dest, source = source, workspace = target)
    }

    private fun validateGitUrl(url: String) {
        require(!url.startsWith("-")) { "Некорректный URL репозитория: $url" }
        val scheme = runCatching { URI(url).scheme?.lowercase() }.getOrNull()
        require(scheme == "http" || scheme == "https") {
            "Поддерживаются только http/https ссылки на Git-репозиторий, получено: $url"
        }
    }

    // extractArchive остаётся без изменений
    private fun extractArchive(source: RepositorySource, target: Path, bytes: ByteArray): LoadedProject {
        var count = 0
        var total = 0L
        val buffer = ByteArray(8192)

        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                require(++count <= 10000) { "Слишком много файлов" }
                val out = target.resolve(entry.name).normalize()
                if (!out.startsWith(target)) throw SecurityException("Unsafe zip entry: ${entry.name}")

                if (entry.isDirectory) {
                    Files.createDirectories(out)
                } else {
                    Files.createDirectories(out.parent)
                    Files.newOutputStream(out, java.nio.file.StandardOpenOption.CREATE_NEW).use { stream ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            total += n
                            require(total <= 256L * 1024 * 1024) { "Архив слишком большой после распаковки" }
                            stream.write(buffer, 0, n)
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        require(count > 0) { "Пустой или повреждённый ZIP" }
        val folder = target.toFile().listFiles()?.singleOrNull()?.takeIf { it.isDirectory }
        return LoadedProject(rootDir = folder?.toPath() ?: target, source = source, workspace = target)
    }
}

private fun Path.absolutePathString(): String = toAbsolutePath().toString()
