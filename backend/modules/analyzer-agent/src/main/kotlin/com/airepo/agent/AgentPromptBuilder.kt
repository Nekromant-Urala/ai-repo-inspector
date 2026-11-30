package com.airepo.agent

import com.airepo.domain.CriterionResult
import com.airepo.domain.CustomCriterion
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Формирует компактные промпты для ИИ-агента, укладывающиеся в окно контекста модели.
 */
@Component
class AgentPromptBuilder {

    /**
     * Разбивает файлы проекта на чанки ограниченного размера.
     * Игнорируемые директории пропускаются при обходе дерева, крупные текстовые файлы
     * обрезаются до [MAX_FILE_CHARS], чтобы не терять ключевые исходники.
     */
    fun splitIntoChunks(
        root: Path,
        maxChunks: Int = DEFAULT_MAX_CHUNKS,
        chunkChars: Int = DEFAULT_CHUNK_CHARS,
    ): List<String> {
        val candidateFiles = mutableListOf<Path>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != root && dir.fileName?.toString() in IGNORED_DIRS) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && attrs.size() > 0) {
                    val rel = root.relativize(file).toString().replace("\\", "/")
                    if (isCandidate(rel)) {
                        candidateFiles.add(file)
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                FileVisitResult.CONTINUE
        })

        val sorted = candidateFiles.sortedWith(
            compareBy<Path> { depthOf(root, it) }
                .thenByDescending { isPriorityFile(it.fileName?.toString().orEmpty()) }
                .thenBy { it.toString() }
        )

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (file in sorted) {
            if (chunks.size >= maxChunks) break
            val rel = root.relativize(file).toString().replace("\\", "/")
            val content = readClipped(file) ?: continue
            val block = "=== $rel ===\n$content\n"
            if (current.isNotEmpty() && current.length + block.length > chunkChars) {
                chunks += current.toString()
                current.setLength(0)
                if (chunks.size >= maxChunks) break
            }
            current.append(block)
        }
        if (current.isNotEmpty() && chunks.size < maxChunks) {
            chunks += current.toString()
        }
        return chunks
    }

    /** Промпт для оценки всех критериев сразу, когда проект целиком поместился в 1 чанк. */
    fun evaluateSingleChunkAllPrompt(
        criteria: List<CustomCriterion>,
        chunk: String,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода. Оцени проект по каждому пользовательскому критерию.
            Отвечай кратко и по делу на русском языке (2–4 предложения на критерий).
            Верни ТОЛЬКО валидный JSON вида:
            {"results":[{"name":"точное название критерия","description":"итоговое описание проверки"}]}
            Никакого текста вне JSON.
        """.trimIndent()

        val user = buildString {
            appendLine("Критерии проверки:")
            criteria.forEachIndexed { idx, c ->
                appendLine("${idx + 1}. Название: ${c.name} | Шкала: ${c.scale} | Что проверить: ${c.description}")
            }
            appendLine()
            appendLine("Исходный код проекта:")
            appendLine(chunk)
        }
        return system to user
    }

    /** Промпт оценки всех критериев по одному чанку (этап map при нескольких чанках). */
    fun evaluateAllChunkPrompt(
        criteria: List<CustomCriterion>,
        chunkIndex: Int,
        chunkCount: Int,
        chunk: String,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода. Проверь фрагмент проекта по каждому критерию.
            Пиши кратко (1–2 предложения на критерий, только факты из этого фрагмента).
            Верни ТОЛЬКО валидный JSON вида:
            {"results":[{"name":"точное название критерия","description":"наблюдения по фрагменту"}]}
            Никакого текста вне JSON.
        """.trimIndent()

        val user = buildString {
            appendLine("Критерии проверки:")
            criteria.forEachIndexed { idx, c ->
                appendLine("${idx + 1}. Название: ${c.name} | Шкала: ${c.scale} | Что проверить: ${c.description}")
            }
            appendLine()
            appendLine("Фрагмент $chunkIndex из $chunkCount:")
            appendLine(chunk)
        }
        return system to user
    }

    /** Промпт агрегации наблюдений по всем критериям за один запрос (этап reduce). */
    fun aggregateAllPrompt(
        criteria: List<CustomCriterion>,
        partialsByCriterion: Map<String, List<String>>,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода. Объедини наблюдения по фрагментам проекта
            в краткое итоговое описание для каждого критерия (2–4 предложения на критерий).
            Верни ТОЛЬКО валидный JSON вида:
            {"results":[{"name":"точное название критерия","description":"итоговое описание"}]}
            Никакого текста вне JSON.
        """.trimIndent()

        val user = buildString {
            criteria.forEachIndexed { idx, c ->
                appendLine("${idx + 1}. Критерий: ${c.name} (шкала: ${c.scale}; суть: ${c.description})")
                val notes = partialsByCriterion[c.name].orEmpty()
                if (notes.isEmpty()) {
                    appendLine("   Наблюдения: отсутствуют.")
                } else {
                    notes.forEachIndexed { nIdx, note ->
                        appendLine("   Фрагмент ${nIdx + 1}: $note")
                    }
                }
            }
        }
        return system to user
    }

    /** Промпт оценки одного чанка по одному критерию (оставлен для обратной совместимости). */
    fun evaluateChunkPrompt(
        criterion: CustomCriterion,
        chunkIndex: Int,
        chunkCount: Int,
        chunk: String,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода. Оцениваешь фрагмент проекта по одному
            пользовательскому критерию. Верни краткие наблюдения по этому фрагменту (2–3 предложения).
        """.trimIndent()

        val user = buildString {
            appendLine("Критерий: ${criterion.name}")
            appendLine("Шкала: ${criterion.scale}")
            appendLine("Что проверить: ${criterion.description}")
            appendLine()
            appendLine("Фрагмент файлов $chunkIndex из $chunkCount:")
            appendLine(chunk)
        }
        return system to user
    }

    /** Промпт агрегации по одному критерию (оставлен для обратной совместимости). */
    fun aggregatePrompt(
        criterion: CustomCriterion,
        partials: List<String>,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода. Объедини наблюдения в единое краткое описание.
            Верни ТОЛЬКО валидный JSON: {"description": "итоговое описание"}.
        """.trimIndent()

        val user = buildString {
            appendLine("Критерий: ${criterion.name}")
            appendLine("Шкала: ${criterion.scale}")
            appendLine("Что проверить: ${criterion.description}")
            partials.forEachIndexed { index, partial ->
                appendLine()
                appendLine("Наблюдение ${index + 1}:")
                appendLine(partial)
            }
        }
        return system to user
    }

    /** Компактный промпт формирования «todo исправлений» по результатам проверки. */
    fun recommendationsPrompt(
        criteria: List<CriterionResult>,
        customCriteria: List<CustomCriterion>,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода. По результатам проверки репозитория
            составь краткий список конкретных исправлений (todo). Верни ТОЛЬКО валидный JSON:
            массивом строк, например ["Исправить A", "Добавить B"]. Никакого текста вне JSON.
        """.trimIndent()

        val user = buildString {
            appendLine("Результаты проверки:")
            criteria.forEach { result ->
                appendLine("- ${result.criterionName} (${result.score}/100): ${result.summary}")
                result.findings
                    .filter { it.severity.name in setOf("ERROR", "WARNING") }
                    .take(3)
                    .forEach { f ->
                        val loc = f.file?.let { " [$it]" }.orEmpty()
                        appendLine("  * ${f.severity.name}$loc: ${f.message}")
                    }
            }
            if (customCriteria.isNotEmpty()) {
                appendLine("Пользовательские критерии: ${customCriteria.joinToString("; ") { it.name }}")
            }
            appendLine("Сформируй до 8 конкретных, коротких исправлений по важности.")
        }
        return system to user
    }

    private fun readClipped(file: Path): String? {
        val text = runCatching { Files.readString(file) }.getOrNull() ?: return null
        if (text.contains('\u0000')) return null
        return if (text.length <= MAX_FILE_CHARS) {
            text
        } else {
            text.take(MAX_FILE_CHARS) + "\n... [обрезано]"
        }
    }

    private fun isCandidate(rel: String): Boolean {
        val fileName = rel.substringAfterLast('/').lowercase()
        if (fileName in IGNORED_FILES || fileName.endsWith(".min.js") || fileName.endsWith(".min.css")) {
            return false
        }
        val ext = fileName.substringAfterLast('.', "")
        return ext !in BINARY_EXTENSIONS
    }

    private fun isPriorityFile(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return lower.startsWith("readme") ||
                lower in setOf("pom.xml", "build.gradle.kts", "build.gradle", "package.json", "dockerfile", "docker-compose.yml")
    }

    private fun depthOf(root: Path, file: Path): Int =
        root.relativize(file).nameCount

    private companion object {
        const val MAX_FILE_CHARS = 4_000
        const val DEFAULT_CHUNK_CHARS = 6_000
        const val DEFAULT_MAX_CHUNKS = 4

        val IGNORED_DIRS = setOf(
            ".git", ".idea", ".vscode", ".mvn", ".gradle", ".venv", "venv", "__pycache__",
            "node_modules", "build", "dist", "target", "out", "bin", "coverage", "vendor", ".next", ".nuxt",
        )
        val IGNORED_FILES = setOf(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "cargo.lock", "poetry.lock", "composer.lock",
            "gradlew", "gradlew.bat", "mvnw", "mvnw.cmd",
        )
        val BINARY_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "gif", "ico", "webp", "svg", "woff", "woff2", "ttf", "otf",
            "jar", "zip", "tar", "gz", "class", "pyc", "so", "dylib", "dll", "exe", "pdf", "db", "lock", "map",
        )
    }
}