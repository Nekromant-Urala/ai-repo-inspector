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

data class LoadedFileContent(
    val path: String,
    val content: String,
)

data class SelectedFilesPayload(
    val files: List<LoadedFileContent>,
    val missingPaths: List<String>,
)

/**
 * Формирует промпты для двухшаговой оценки кастомных критериев и рекомендаций.
 */
@Component
class AgentPromptBuilder {

    /**
     * Собирает отсортированный список относительных путей текстовых файлов проекта
     * (с пропуском служебных директорий и бинарников).
     */
    fun collectProjectFiles(root: Path): List<String> {
        val result = mutableListOf<String>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != root && dir.fileName?.toString() in IGNORED_DIRS) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    val rel = root.relativize(file).toString().replace("\\", "/")
                    if (isCandidate(rel)) {
                        result.add(rel)
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                FileVisitResult.CONTINUE
        })
        return result.sorted()
    }

    /**
     * Формирует текстовое представление иерархии проекта с ограничением на число записей.
     */
    fun formatProjectTree(files: List<String>, maxFiles: Int = DEFAULT_MAX_TREE_FILES): String {
        if (files.isEmpty()) return "(файлы не найдены)"
        val shown = files.take(maxFiles)
        return buildString {
            shown.forEach { appendLine(it) }
            if (files.size > maxFiles) {
                appendLine("... [показано $maxFiles из ${files.size} файлов]")
            }
        }.trimEnd()
    }

    /**
     * Ищет README в корне проекта (без учёта регистра) и возвращает его обрезанный текст.
     */
    fun readReadme(root: Path, maxChars: Int = DEFAULT_MAX_README_CHARS): String? {
        val candidates = runCatching {
            Files.list(root).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) }
                    .filter { it.fileName.toString().lowercase().startsWith("readme") }
                    .sorted(compareBy<Path> {
                        val name = it.fileName.toString().lowercase()
                        when (name) {
                            "readme.md" -> 0
                            "readme.txt" -> 1
                            "readme" -> 2
                            else -> 3
                        }
                    }.thenBy { it.fileName.toString() })
                    .toList()
            }
        }.getOrDefault(emptyList())

        val readmeFile = candidates.firstOrNull() ?: return null
        return readClipped(readmeFile, maxChars)
    }

    /**
     * Безопасно вычитывает запрошенные моделью файлы с защитой от path traversal
     * и лимитами на количество и общий объём текста.
     */
    fun readRequestedFiles(
        root: Path,
        requestedPaths: List<String>,
        projectFiles: List<String>,
        maxFiles: Int = DEFAULT_MAX_SELECTED_FILES,
        maxFileChars: Int = DEFAULT_MAX_FILE_CHARS,
        maxTotalChars: Int = DEFAULT_MAX_TOTAL_FILES_CHARS,
    ): SelectedFilesPayload {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val exactSet = projectFiles.toSet()
        val lowerMap = projectFiles.associateBy { it.lowercase() }

        val loaded = mutableListOf<LoadedFileContent>()
        val missing = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var totalChars = 0

        for (rawPath in requestedPaths) {
            if (loaded.size >= maxFiles || totalChars >= maxTotalChars) break

            val normalizedRel = rawPath.trim()
                .replace("\\", "/")
                .removePrefix("./")
                .removePrefix("/")
            if (normalizedRel.isBlank()) continue

            val matchedRel = when {
                normalizedRel in exactSet -> normalizedRel
                normalizedRel.lowercase() in lowerMap -> lowerMap.getValue(normalizedRel.lowercase())
                else -> normalizedRel
            }
            if (!seen.add(matchedRel)) continue

            val resolved = normalizedRoot.resolve(matchedRel).normalize()
            if (!resolved.startsWith(normalizedRoot) || !Files.isRegularFile(resolved)) {
                missing += normalizedRel
                continue
            }

            val remainingBudget = (maxTotalChars - totalChars).coerceAtLeast(0)
            if (remainingBudget == 0) break

            val limit = minOf(maxFileChars, remainingBudget)
            val content = readClipped(resolved, limit)
            if (content == null) {
                missing += matchedRel
                continue
            }

            loaded += LoadedFileContent(path = matchedRel, content = content)
            totalChars += content.length
        }

        return SelectedFilesPayload(files = loaded, missingPaths = missing)
    }

    /**
     * Шаг 1: выбор файлов по критерию, иерархии проекта и README.
     */
    fun selectFilesPrompt(
        criterion: CustomCriterion,
        projectTree: String,
        readme: String?,
        maxSelectedFiles: Int = DEFAULT_MAX_SELECTED_FILES,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода.
            Тебе передан пользовательский критерий, список файлов проекта и README (если есть).
            Определи, какие конкретные файлы проекта нужно прочитать, чтобы точно оценить этот критерий.
            Выбери не более $maxSelectedFiles файлов строго из переданного списка путей.
            Если иерархии и README уже достаточно, верни пустой массив [].
            Верни ТОЛЬКО валидный JSON вида:
            {"files":["path/to/file1","path/to/file2"]}
            Никакого текста вне JSON.
        """.trimIndent()

        val user = buildString {
            appendLine("Критерий проверки:")
            appendLine("Название: ${criterion.name}")
            appendLine("Шкала оценивания: ${criterion.scale}")
            appendLine("Что проверить: ${criterion.description}")
            appendLine()
            appendLine("Иерархия файлов проекта:")
            appendLine(projectTree)
            appendLine()
            if (!readme.isNullOrBlank()) {
                appendLine("Содержимое README:")
                appendLine(readme)
            } else {
                appendLine("README в корне проекта отсутствует.")
            }
        }
        return system to user
    }

    /**
     * Шаг 2: финальная оценка критерия по содержимому выбранных файлов.
     */
    fun evaluateWithSelectedFilesPrompt(
        criterion: CustomCriterion,
        projectTree: String,
        readme: String?,
        payload: SelectedFilesPayload,
    ): Pair<String, String> {
        val system = """
            Ты — инженер-аудитор качества кода.
            Оцени проект по заданному пользовательскому критерию на русском языке,
            опираясь на переданные файлы, структуру проекта и README.
            Дай конкретный, аргументированный вывод (3–6 предложений) с указанием просмотренных файлов
            и явной оценкой в рамках указанной шкалы.
            Не выдумывай факты о файлах, которых нет в контексте.
            Верни ТОЛЬКО валидный JSON вида:
            {"description":"итоговое описание проверки и оценка по шкале"}
            Никакого текста вне JSON.
        """.trimIndent()

        val user = buildString {
            appendLine("Критерий проверки:")
            appendLine("Название: ${criterion.name}")
            appendLine("Шкала оценивания: ${criterion.scale}")
            appendLine("Что проверить: ${criterion.description}")
            appendLine()
            appendLine("Иерархия файлов проекта:")
            appendLine(projectTree)
            appendLine()
            if (!readme.isNullOrBlank()) {
                appendLine("README:")
                appendLine(readme)
                appendLine()
            }
            if (payload.files.isNotEmpty()) {
                appendLine("Содержимое запрошенных файлов:")
                payload.files.forEach { file ->
                    appendLine("=== ${file.path} ===")
                    appendLine(file.content)
                    appendLine()
                }
            } else {
                appendLine("Дополнительные файлы не запрашивались или не найдены; опирайся на иерархию и README.")
            }
            if (payload.missingPaths.isNotEmpty()) {
                appendLine("Не удалось прочитать пути: ${payload.missingPaths.joinToString(", ")}")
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

    private fun readClipped(file: Path, maxChars: Int): String? {
        val text = runCatching { Files.readString(file) }.getOrNull() ?: return null
        if (text.contains('\u0000')) return null
        return if (text.length <= maxChars) {
            text
        } else {
            text.take(maxChars) + "\n... [обрезано]"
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

    private companion object {
        const val DEFAULT_MAX_TREE_FILES = 300
        const val DEFAULT_MAX_README_CHARS = 8_000
        const val DEFAULT_MAX_SELECTED_FILES = 10
        const val DEFAULT_MAX_FILE_CHARS = 8_000
        const val DEFAULT_MAX_TOTAL_FILES_CHARS = 40_000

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
