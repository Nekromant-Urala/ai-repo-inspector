package com.airepo.analyzer.tests.coverage

import com.airepo.analyzer.tests.stack.CoverageArtifact
import com.airepo.analyzer.tests.stack.CoverageFormat
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Разбирает файлы покрытия разных форматов в единый [CoverageReport].
 *
 * Артефакты перебираются по порядку: первый формат, для которого нашлись
 * файлы и получились данные, считается основным (чтобы не сложить один
 * и тот же результат дважды — например, `coverage.xml` и `lcov.info`).
 * Внутри одного формата отчёты по модулям складываются.
 */
@Component
class CoverageParser {

    private val objectMapper = ObjectMapper()

    /**
     * Ищет файлы по [artifacts] внутри [root] и агрегирует покрытие.
     *
     * @return `null`, если ни один файл не найден или все оказались пустыми
     */
    fun parse(artifacts: List<CoverageArtifact>, root: Path): CoverageReport? {
        if (artifacts.isEmpty() || !Files.isDirectory(root)) return null
        for (artifact in artifacts) {
            val matched = findFiles(root, artifact.glob)
            if (matched.isEmpty()) continue
            val reports = matched.mapNotNull { file -> parseFile(file, artifact.format) }
            if (reports.isNotEmpty()) return reports.reduce { acc, report -> acc + report }
        }
        return null
    }

    /** Разбирает один файл покрытия. Ошибка разбора не роняет анализ — возвращается `null`. */
    fun parseFile(file: Path, format: CoverageFormat): CoverageReport? = runCatching {
        when (format) {
            CoverageFormat.JACOCO_XML -> parseJacoco(file)
            CoverageFormat.COBERTURA_XML -> parseCobertura(file)
            CoverageFormat.LCOV -> parseLcov(file)
            CoverageFormat.GO_COVER -> parseGoCover(file)
            CoverageFormat.CLOVER_XML -> parseClover(file)
            CoverageFormat.SIMPLECOV_JSON -> parseSimpleCov(file)
            CoverageFormat.ISTANBUL_JSON -> parseIstanbul(file)
        }
    }.getOrNull()

    // ------------------------------------------------------------------ XML

    private fun parseJacoco(file: Path): CoverageReport? {
        val root = xmlRoot(file) ?: return null
        val fileCoverages = mutableListOf<FileCoverage>()
        var pkgCovered = 0L
        var pkgMissed = 0L

        val children = root.childNodes
        for (i in 0 until children.length) {
            val pkg = children.item(i) as? Element ?: continue
            if (pkg.tagName != "package") continue
            val pkgName = pkg.getAttribute("name").trim('/')

            val pkgCounter = directCounters(pkg, "LINE").firstOrNull()
                ?: directCounters(pkg, "INSTRUCTION").firstOrNull()
            if (pkgCounter != null) {
                pkgCovered += pkgCounter.getAttribute("covered").toLongOrNull() ?: 0L
                pkgMissed += pkgCounter.getAttribute("missed").toLongOrNull() ?: 0L
            }

            val pkgChildren = pkg.childNodes
            for (j in 0 until pkgChildren.length) {
                val sf = pkgChildren.item(j) as? Element ?: continue
                if (sf.tagName != "sourcefile") continue
                val sfName = sf.getAttribute("name").ifBlank { continue }
                val sfCounter = directCounters(sf, "LINE").firstOrNull() ?: continue
                val sfCovered = sfCounter.getAttribute("covered").toLongOrNull() ?: continue
                val sfMissed = sfCounter.getAttribute("missed").toLongOrNull() ?: 0L
                val sfTotal = sfCovered + sfMissed
                if (sfTotal > 0L) {
                    val path = if (pkgName.isEmpty()) sfName else "$pkgName/$sfName"
                    fileCoverages += FileCoverage(path, sfCovered.coerceIn(0L, sfTotal), sfTotal)
                }
            }
        }

        val rootCounter = directCounters(root, "LINE").firstOrNull()
            ?: directCounters(root, "INSTRUCTION").firstOrNull()
        if (rootCounter != null) {
            val covered = rootCounter.getAttribute("covered").toLongOrNull() ?: return null
            val missed = rootCounter.getAttribute("missed").toLongOrNull() ?: 0L
            return CoverageReport.of(covered, covered + missed, "JaCoCo", fileCoverages = fileCoverages)
        }

        if (pkgCovered + pkgMissed > 0L) {
            return CoverageReport.of(pkgCovered, pkgCovered + pkgMissed, "JaCoCo", fileCoverages = fileCoverages)
        }

        val fallback = allCounters(root, "LINE").firstOrNull() ?: return null
        val covered = fallback.getAttribute("covered").toLongOrNull() ?: return null
        val missed = fallback.getAttribute("missed").toLongOrNull() ?: 0L
        return CoverageReport.of(covered, covered + missed, "JaCoCo", fileCoverages = fileCoverages)
    }

    private fun parseCobertura(file: Path): CoverageReport? {
        val root = xmlRoot(file) ?: return null

        // Собираем строки по файлам из прямого блока <lines> каждого <class>,
        // чтобы не считать повторно строки из вложенных <method>/<lines>.
        val linesByFile = LinkedHashMap<String, MutableMap<Int, Long>>()
        val classes = root.getElementsByTagName("class")
        for (i in 0 until classes.length) {
            val cls = classes.item(i) as? Element ?: continue
            val filename = cls.getAttribute("filename").ifBlank { cls.getAttribute("name") }.ifBlank { "unknown" }
            val linesBlock = firstChild(cls, "lines") ?: continue
            val fileLines = linesByFile.getOrPut(filename) { LinkedHashMap() }
            val lineNodes = linesBlock.childNodes
            for (j in 0 until lineNodes.length) {
                val line = lineNodes.item(j) as? Element ?: continue
                if (line.tagName != "line") continue
                val number = line.getAttribute("number").toIntOrNull() ?: j
                val hits = line.getAttribute("hits").toLongOrNull() ?: continue
                val prev = fileLines[number] ?: 0L
                fileLines[number] = maxOf(prev, hits)
            }
        }

        val fileCoverages = linesByFile.mapNotNull { (filename, lineHits) ->
            val total = lineHits.size.toLong()
            if (total <= 0L) return@mapNotNull null
            val covered = lineHits.values.count { it > 0L }.toLong()
            FileCoverage(filename, covered, total)
        }

        val coveredAttr = root.getAttribute("lines-covered").toLongOrNull()
        val totalAttr = root.getAttribute("lines-valid").toLongOrNull()
        if (coveredAttr != null && totalAttr != null && totalAttr > 0L) {
            return CoverageReport.of(coveredAttr, totalAttr, "Cobertura", fileCoverages = fileCoverages)
        }

        val totalLines = fileCoverages.sumOf { it.total }
        val coveredLines = fileCoverages.sumOf { it.covered }
        return CoverageReport.of(coveredLines, totalLines, "Cobertura", fileCoverages = fileCoverages)
    }

    private fun parseClover(file: Path): CoverageReport? {
        val root = xmlRoot(file) ?: return null
        val fileCoverages = mutableListOf<FileCoverage>()
        var sumCovered = 0L
        var sumTotal = 0L

        val files = root.getElementsByTagName("file")
        for (index in 0 until files.length) {
            val element = files.item(index) as? Element ?: continue
            val fileMetrics = firstChild(element, "metrics") ?: continue
            val fc = fileMetrics.getAttribute("coveredstatements").toLongOrNull() ?: 0L
            val ft = fileMetrics.getAttribute("statements").toLongOrNull() ?: 0L
            sumCovered += fc
            sumTotal += ft
            if (ft > 0L) {
                val name = element.getAttribute("path").ifBlank { element.getAttribute("name") }
                if (name.isNotBlank()) {
                    fileCoverages += FileCoverage(name, fc.coerceIn(0L, ft), ft)
                }
            }
        }

        val project = firstChild(root, "project") ?: root
        val metrics = firstChild(project, "metrics")
        val covered = metrics?.getAttribute("coveredstatements")?.toLongOrNull()
        val total = metrics?.getAttribute("statements")?.toLongOrNull()
        if (covered != null && total != null && total > 0L) {
            return CoverageReport.of(covered, total, "Clover", fileCoverages = fileCoverages)
        }

        return CoverageReport.of(sumCovered, sumTotal, "Clover", fileCoverages = fileCoverages)
    }

    /**
     * Парсит XML с защитой от XXE и внешних DTD, не запрещая легитимный
     * `<!DOCTYPE ...>` в стандартных отчётах JaCoCo и Cobertura.
     */
    private fun xmlRoot(file: Path): Element? = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            isExpandEntityReferences = false
            isXIncludeAware = false
        }
        runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        runCatching { factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
        runCatching { factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }

        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        builder.parse(file.toFile()).documentElement
    }.getOrNull()

    private fun directCounters(element: Element, type: String): List<Element> {
        val result = mutableListOf<Element>()
        val children = element.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index) as? Element ?: continue
            if (child.tagName == "counter" && child.getAttribute("type") == type) result += child
        }
        return result
    }

    private fun allCounters(root: Element, type: String): List<Element> {
        val nodes = root.getElementsByTagName("counter")
        val result = mutableListOf<Element>()
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            if (element.getAttribute("type") == type) result += element
        }
        return result
    }

    private fun firstChild(element: Element, name: String): Element? {
        val children = element.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index) as? Element ?: continue
            if (child.tagName == name) return child
        }
        return null
    }

    // ------------------------------------------------------------------ LCOV

    private fun parseLcov(file: Path): CoverageReport? {
        var total = 0L
        var covered = 0L
        val fileCoverages = mutableListOf<FileCoverage>()

        var currentFile: String? = null
        var sectionLf: Long? = null
        var sectionLh: Long? = null
        var sectionDaTotal = 0L
        var sectionDaCovered = 0L

        fun flushSection() {
            val lf = sectionLf
            val lh = sectionLh
            val secTotal = if (lf != null && lh != null) lf else sectionDaTotal
            val secCovered = if (lf != null && lh != null) lh else sectionDaCovered
            if (secTotal > 0L) {
                total += secTotal
                covered += secCovered.coerceIn(0L, secTotal)
                currentFile?.takeIf { it.isNotBlank() }?.let { path ->
                    fileCoverages += FileCoverage(path, secCovered.coerceIn(0L, secTotal), secTotal)
                }
            }
            currentFile = null
            sectionLf = null
            sectionLh = null
            sectionDaTotal = 0L
            sectionDaCovered = 0L
        }

        Files.newBufferedReader(file).useLines { lines ->
            lines.forEach { raw ->
                val line = raw.trim()
                when {
                    line == "end_of_record" -> flushSection()
                    line.startsWith("SF:") -> currentFile = line.substringAfter(':').trim()
                    line.startsWith("LF:") -> sectionLf = line.substringAfter(':').trim().toLongOrNull()
                    line.startsWith("LH:") -> sectionLh = line.substringAfter(':').trim().toLongOrNull()
                    line.startsWith("DA:") -> {
                        val hits = line.substringAfter(',').substringBefore(',').trim().toLongOrNull()
                            ?: return@forEach
                        sectionDaTotal++
                        if (hits > 0L) sectionDaCovered++
                    }
                }
            }
        }
        flushSection()
        return CoverageReport.of(covered, total, "LCOV", fileCoverages = fileCoverages)
    }

    // -------------------------------------------------------------------- Go

    private fun parseGoCover(file: Path): CoverageReport? {
        // Ключ "<file>:<start>,<end>" -> Triple(file, statements, maxCount)
        val blocks = LinkedHashMap<String, Triple<String, Long, Long>>()
        Files.newBufferedReader(file).useLines { lines ->
            lines.drop(1).forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty()) return@forEach
                val match = GO_COVER_LINE.find(line) ?: return@forEach
                val fileName = match.groupValues[1]
                val range = match.groupValues[2]
                val statements = match.groupValues[3].toLongOrNull() ?: return@forEach
                val count = match.groupValues[4].toLongOrNull() ?: return@forEach
                val key = "$fileName:$range"
                val prev = blocks[key]
                blocks[key] = if (prev == null) {
                    Triple(fileName, statements, count)
                } else {
                    Triple(fileName, statements, maxOf(prev.third, count))
                }
            }
        }

        var total = 0L
        var covered = 0L
        val perFile = LinkedHashMap<String, Pair<Long, Long>>() // path -> (covered, total)
        blocks.values.forEach { (fileName, statements, count) ->
            total += statements
            val hit = if (count > 0L) statements else 0L
            covered += hit
            val prev = perFile[fileName] ?: (0L to 0L)
            perFile[fileName] = (prev.first + hit) to (prev.second + statements)
        }
        val fileCoverages = perFile.mapNotNull { (path, counts) ->
            if (counts.second > 0L) FileCoverage(path, counts.first, counts.second) else null
        }
        return CoverageReport.of(covered, total, "Go cover", fileCoverages = fileCoverages)
    }

    // ------------------------------------------------------------------ JSON

    private fun parseIstanbul(file: Path): CoverageReport? {
        val tree = objectMapper.readTree(file.toFile()) ?: return null
        val fileCoverages = mutableListOf<FileCoverage>()
        if (tree.isObject) {
            for (entry in tree.properties()) {
                if (entry.key == "total") continue
                val lines = entry.value.path("lines")
                val ft = lines.path("total").asLong(0)
                if (ft > 0L) {
                    val fc = lines.path("covered").asLong(0)
                    fileCoverages += FileCoverage(entry.key, fc.coerceIn(0L, ft), ft)
                }
            }
        }

        val total = tree.path("total")
        val lines = total.path("lines")
        val lineTotal = lines.path("total").asLong(0)
        if (lineTotal > 0L) {
            return CoverageReport.of(lines.path("covered").asLong(0), lineTotal, "Istanbul", fileCoverages = fileCoverages)
        }

        val statements = total.path("statements")
        val statementTotal = statements.path("total").asLong(0)
        return CoverageReport.of(
            statements.path("covered").asLong(0),
            statementTotal,
            "Istanbul",
            fileCoverages = fileCoverages,
        )
    }

    private fun parseSimpleCov(file: Path): CoverageReport? {
        val tree = objectMapper.readTree(file.toFile()) ?: return null
        var total = 0L
        var covered = 0L
        val fileCoverages = mutableListOf<FileCoverage>()

        for (command in tree.properties()) {
            collectSimpleCovFiles(command.value.path("coverage")) { path, fc, ft ->
                total += ft
                covered += fc
                fileCoverages += FileCoverage(path, fc, ft)
            }
        }
        if (total == 0L) {
            collectSimpleCovFiles(tree) { path, fc, ft ->
                total += ft
                covered += fc
                fileCoverages += FileCoverage(path, fc, ft)
            }
        }
        return CoverageReport.of(covered, total, "SimpleCov", fileCoverages = fileCoverages)
    }

    private fun collectSimpleCovFiles(node: JsonNode, onFile: (String, Long, Long) -> Unit) {
        if (!node.isObject) return
        for (entry in node.properties()) {
            val lines = entry.value.path("lines")
            if (!lines.isArray) continue
            var ft = 0L
            var fc = 0L
            for (line in lines) {
                if (line.isNull) continue
                ft++
                if (line.isNumber && line.asLong() > 0L) fc++
            }
            if (ft > 0L) onFile(entry.key, fc, ft)
        }
    }

    // ----------------------------------------------------------------- files

    private fun findFiles(root: Path, glob: String): List<Path> = runCatching {
        Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }
                .filter { file -> GlobMatcher.matches(glob, root.relativize(file).toString().replace('\\', '/')) }
                .sorted()
                .toList()
        }
    }.getOrDefault(emptyList())

    private companion object {
        /** `<file>:<начало>,<конец> <инструкций> <срабатываний>` — формат Go cover profile. */
        val GO_COVER_LINE = Regex("""^(.+?):(\d+\.\d+,\d+\.\d+)\s+(\d+)\s+(\d+)\s*$""")
    }
}

/**
 * Сопоставление пути с glob-шаблоном (`*`, `?`, `**`).
 *
 * Собственная реализация вместо `PathMatcher` нужна, чтобы результат
 * не зависел от платформенного разделителя путей (Windows/Linux).
 */
internal object GlobMatcher {

    private val cache = ConcurrentHashMap<String, Regex>()

    fun matches(glob: String, path: String): Boolean =
        cache.computeIfAbsent(glob) { toRegex(it) }.matches(path)

    fun toRegex(glob: String): Regex {
        val builder = StringBuilder("^")
        var index = 0
        while (index < glob.length) {
            val char = glob[index]
            when {
                char == '*' && index + 1 < glob.length && glob[index + 1] == '*' -> {
                    if (index + 2 < glob.length && glob[index + 2] == '/') {
                        builder.append("(?:.*/)?")
                        index += 3
                    } else {
                        builder.append(".*")
                        index += 2
                    }
                }
                char == '*' -> {
                    builder.append("[^/]*")
                    index++
                }
                char == '?' -> {
                    builder.append("[^/]")
                    index++
                }
                char in "\\^$.|+()[]{}" -> {
                    builder.append('\\').append(char)
                    index++
                }
                else -> {
                    builder.append(char)
                    index++
                }
            }
        }
        builder.append('$')
        return Regex(builder.toString())
    }
}
