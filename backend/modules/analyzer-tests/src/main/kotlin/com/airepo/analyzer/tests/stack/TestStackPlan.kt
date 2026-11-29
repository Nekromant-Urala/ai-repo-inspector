package com.airepo.analyzer.tests.stack

/**
 * Формат файла с результатом покрытия.
 */
enum class CoverageFormat {
    JACOCO_XML,
    COBERTURA_XML,
    LCOV,
    GO_COVER,
    CLOVER_XML,
    SIMPLECOV_JSON,
    ISTANBUL_JSON,
}

/**
 * Ожидаемый файл покрытия.
 *
 * @param glob   путь относительно корня проекта, допускает `*` и `**`
 * @param format формат содержимого
 */
data class CoverageArtifact(
    val glob: String,
    val format: CoverageFormat,
) {
    init {
        require(glob.isNotBlank()) { "Coverage artifact glob must not be blank" }
    }

    /** Имя файла без каталогов. */
    val fileName: String get() = glob.substringAfterLast('/').ifBlank { glob }

    /**
     * Шаблоны для `find . -type f -path ...` относительно `/workspace`.
     * Не цепляет посторонние `*.xml` по всему репозиторию.
     */
    fun findPathPatterns(): List<String> {
        val normalized = glob.trim().replace('\\', '/').trimStart('/')
        val base = if (normalized.startsWith("**/")) {
            "*/" + normalized.removePrefix("**/")
        } else {
            "./$normalized"
        }
        return expandDoubleStar(base).distinct()
    }

    private fun expandDoubleStar(pattern: String): List<String> {
        val idx = pattern.indexOf("/**/")
        if (idx < 0) return listOf(pattern.replace("**", "*"))
        val prefix = pattern.substring(0, idx)
        val suffix = pattern.substring(idx + 4)
        return expandDoubleStar("$prefix/$suffix") + expandDoubleStar("$prefix/*/$suffix")
    }
}

/**
 * Описание одного проекта/стека, который нужно прогнать в изолированной среде.
 *
 * @param id                идентификатор стека (`gradle`, `maven`, `node`, ...) — ключ для переопределения образа
 * @param displayName       человекочитаемое имя для отчёта
 * @param image             Docker-образ по умолчанию
 * @param workingDirectory  каталог проекта относительно корня репозитория (`"."` — корень)
 * @param bootstrapCommands команды подготовки (зависимости и инструменты покрытия; выполняются в фазе 1)
 * @param testCommand       команда запуска тестов с флагами сбора покрытия (выполняется в фазе 2 без сети)
 * @param postTestCommands  команды генерации отчёта после тестов (выполняются даже при падении тестов)
 * @param coverageArtifacts файлы покрытия, которые нужно забрать из контейнера
 * @param injectedFiles     файлы, которые нужно доложить в копию проекта (init-скрипт JaCoCo, preload и т.п.)
 * @param environment       переменные окружения для контейнера
 * @param notes             пояснения, попадающие в отчёт при отсутствии покрытия
 */
data class TestStackPlan(
    val id: String,
    val displayName: String,
    val image: String,
    val workingDirectory: String = ".",
    val bootstrapCommands: List<List<String>> = emptyList(),
    val testCommand: List<String>,
    val postTestCommands: List<List<String>> = emptyList(),
    val coverageArtifacts: List<CoverageArtifact> = emptyList(),
    val injectedFiles: Map<String, String> = emptyMap(),
    val environment: Map<String, String> = emptyMap(),
    val notes: List<String> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "Stack id must not be blank" }
        require(image.isNotBlank()) { "Docker image must not be blank" }
        require(testCommand.isNotEmpty()) { "Test command must not be empty" }
        require(!workingDirectory.contains("..")) { "Working directory must stay inside the workspace" }
    }

    /** Абсолютный путь к рабочему каталогу внутри контейнера. */
    val containerWorkingDirectory: String
        get() {
            val normalized = workingDirectory.trim().trim('/')
            return if (normalized.isEmpty() || normalized == ".") "/workspace" else "/workspace/$normalized"
        }

    /** Полное имя проекта для отчёта. */
    val label: String
        get() = if (workingDirectory.trim().trim('/').let { it.isEmpty() || it == "." }) {
            "$displayName (корень)"
        } else {
            "$displayName ($workingDirectory)"
        }
}
