package com.airepo.analyzer.tests.coverage

/**
 * Покрытие отдельного исходного файла (используется в отчёте и для будущего ИИ-агента).
 */
data class FileCoverage(
    val path: String,
    val covered: Long,
    val total: Long,
) {
    val percent: Double
        get() = if (total <= 0L) 0.0 else covered.toDouble() * 100.0 / total
}

/**
 * Агрегированное покрытие проекта.
 *
 * @param covered       число покрытых строк/инструкций
 * @param total         общее число строк/инструкций, участвующих в покрытии
 * @param format        человекочитаемое имя инструмента, отдавшего данные
 * @param files         сколько файлов покрытия было разобрано
 * @param fileCoverages детализация покрытия по отдельным исходникам
 */
data class CoverageReport(
    val covered: Long,
    val total: Long,
    val format: String,
    val files: Int = 1,
    val fileCoverages: List<FileCoverage> = emptyList(),
) {
    /** Процент покрытия в диапазоне 0..100. */
    val percent: Double
        get() = if (total <= 0L) 0.0 else covered.toDouble() * 100.0 / total

    /** Складывает отчёты (например, по модулям многомодульной сборки или разным стекам). */
    operator fun plus(other: CoverageReport): CoverageReport {
        val mergedFormat = if (format == other.format) format else "$format + ${other.format}"
        val mergedFiles = LinkedHashMap<String, FileCoverage>()
        (fileCoverages + other.fileCoverages).forEach { entry ->
            val existing = mergedFiles[entry.path]
            mergedFiles[entry.path] = if (existing == null) {
                entry
            } else {
                FileCoverage(
                    path = entry.path,
                    covered = (existing.covered + entry.covered).coerceAtMost(existing.total + entry.total),
                    total = existing.total + entry.total,
                )
            }
        }
        return CoverageReport(
            covered = covered + other.covered,
            total = total + other.total,
            format = mergedFormat,
            files = files + other.files,
            fileCoverages = mergedFiles.values.toList(),
        )
    }

    companion object {
        /** Создаёт отчёт, только если есть осмысленные данные (total > 0). */
        fun of(
            covered: Long,
            total: Long,
            format: String,
            files: Int = 1,
            fileCoverages: List<FileCoverage> = emptyList(),
        ): CoverageReport? {
            if (total <= 0L) return null
            return CoverageReport(
                covered = covered.coerceIn(0L, total),
                total = total,
                format = format,
                files = files,
                fileCoverages = fileCoverages,
            )
        }
    }
}
