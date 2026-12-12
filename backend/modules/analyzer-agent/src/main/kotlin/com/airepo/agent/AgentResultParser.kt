package com.airepo.agent

import com.airepo.domain.CustomCriterion
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component

/**
 * Разбирает ответы LLM в нужные структуры.
 */
@Component
class AgentResultParser {

    private val mapper = ObjectMapper()

    /**
     * Извлекает итоговое описание для одного критерия.
     */
    fun parseDescription(raw: String): String {
        val text = stripFences(raw)
        if (text.startsWith("{") && text.endsWith("}")) {
            runCatching { mapper.readTree(text).path("description").asText("") }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it.trim() }
        }
        val regexMatch = DESCRIPTION_REGEX.find(raw)
        if (regexMatch != null) {
            return unescape(regexMatch.groupValues[1]).trim()
        }
        return text.trim().removePrefix("\"").removeSuffix("\"")
    }

    /**
     * Извлекает описания сразу для списка критериев из JSON вида:
     * `{"results":[{"name":"...","description":"..."}]}` или массива `[...]`.
     */
    fun parseBatchDescriptions(raw: String, criteria: List<CustomCriterion>): Map<String, String> {
        val text = stripFences(raw)
        val jsonBlock = extractJsonBlock(text)
        if (jsonBlock != null) {
            val tree = runCatching { mapper.readTree(jsonBlock) }.getOrNull()
            if (tree != null) {
                val parsed = extractFromTree(tree, criteria)
                if (parsed.isNotEmpty()) return parsed
            }
        }
        if (criteria.size == 1) {
            val single = parseDescription(raw)
            if (single.isNotBlank()) return mapOf(criteria.first().name to single)
        }
        return emptyMap()
    }

    /** Разбирает список строк (todo-список) из массива, обёрнутого объекта или маркированного списка. */
    fun parseStrings(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val text = stripFences(raw)

        val jsonBlock = extractJsonBlock(text)
        if (jsonBlock != null) {
            val tree = runCatching { mapper.readTree(jsonBlock) }.getOrNull()
            if (tree != null) {
                val parsed = extractStringList(tree)
                if (parsed.isNotEmpty()) return parsed
            }
        }

        return text.lines()
            .map { line ->
                line.trim()
                    .removePrefix("-")
                    .removePrefix("*")
                    .replace(Regex("^\\d+\\.\\s*"), "")
                    .trim()
                    .trim('"', ',')
            }
            .filter {
                it.isNotEmpty() &&
                        !it.startsWith("```") &&
                        it !in setOf("{", "}", "[", "]")
            }
            .distinct()
    }

    private fun extractStringList(tree: JsonNode): List<String> {
        val arrayNode = when {
            tree.isArray -> tree
            tree.isObject -> listOf("recommendations", "todos", "todo", "items", "fixes", "results")
                .firstNotNullOfOrNull { key -> tree[key]?.takeIf { it.isArray } }
                ?: tree.elements().asSequence().firstOrNull { it.isArray }
            else -> null
        } ?: return emptyList()

        return arrayNode.mapNotNull { node ->
            when {
                node.isTextual -> node.asText().trim().takeIf { it.isNotEmpty() }
                node.isObject -> listOf("text", "task", "recommendation", "title", "description", "message")
                    .firstNotNullOfOrNull { key -> node.path(key).takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.isNotEmpty() } }
                else -> null
            }
        }.distinct()
    }

    private fun extractFromTree(tree: JsonNode, criteria: List<CustomCriterion>): Map<String, String> {
        val byNormalizedName = criteria.associateBy { it.name.trim().lowercase() }
        val result = mutableMapOf<String, String>()

        val arrayNode = when {
            tree.isArray -> tree
            tree.has("results") && tree["results"].isArray -> tree["results"]
            else -> null
        }

        if (arrayNode != null) {
            arrayNode.forEachIndexed { idx, node ->
                val rawName = node.path("name").asText("").trim().lowercase()
                val desc = node.path("description").asText("").trim()
                if (desc.isNotBlank()) {
                    val target = byNormalizedName[rawName] ?: criteria.getOrNull(idx)
                    if (target != null) {
                        result[target.name] = desc
                    }
                }
            }
            return result
        }

        if (tree.isObject) {
            if (criteria.size == 1 && tree.has("description")) {
                val desc = tree["description"].asText("").trim()
                if (desc.isNotBlank()) return mapOf(criteria.first().name to desc)
            }
            for (criterion in criteria) {
                val value = tree.path(criterion.name).asText("").trim()
                if (value.isNotBlank()) {
                    result[criterion.name] = value
                }
            }
        }
        return result
    }

    private fun stripFences(raw: String): String =
        raw.trim().removePrefix("```json").removePrefix("```").trim().removeSuffix("```").trim()

    private fun extractJsonBlock(text: String): String? {
        val objStart = text.indexOf('{')
        val arrStart = text.indexOf('[')
        val start = listOf(objStart, arrStart).filter { it >= 0 }.minOrNull() ?: return null
        val endChar = if (text[start] == '{') '}' else ']'
        val end = text.lastIndexOf(endChar)
        return if (end > start) text.substring(start, end + 1) else null
    }

    private fun extractJsonArray(raw: String): String? {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        return if (start >= 0 && end > start) raw.substring(start, end + 1) else null
    }

    private fun unescape(value: String): String =
        value.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n")

    private companion object {
        val DESCRIPTION_REGEX = Regex("\"description\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    }

    /**
     * Извлекает список путей к файлам из ответа шага 1:
     * `{"files":["src/Main.kt","README.md"]}` или `["src/Main.kt"]`.
     */
    fun parseSelectedFiles(raw: String): List<String> {
        val text = stripFences(raw)
        val jsonBlock = extractJsonBlock(text)
        if (jsonBlock != null) {
            val tree = runCatching { mapper.readTree(jsonBlock) }.getOrNull()
            if (tree != null) {
                val arrayNode = when {
                    tree.isArray -> tree
                    tree.has("files") && tree["files"].isArray -> tree["files"]
                    tree.has("paths") && tree["paths"].isArray -> tree["paths"]
                    else -> null
                }
                if (arrayNode != null) {
                    return arrayNode
                        .filter { it.isTextual }
                        .map { normalizePathCandidate(it.asText()) }
                        .filter { it.isNotBlank() }
                        .distinct()
                }
            }
        }

        // Fallback, если модель вернула обычный маркированный список
        return text.lines()
            .map { line ->
                line.trim()
                    .removePrefix("-")
                    .removePrefix("*")
                    .replace(Regex("^\\d+\\.\\s*"), "")
                    .trim()
            }
            .map { normalizePathCandidate(it) }
            .filter { it.isNotBlank() && !it.startsWith("{") && !it.startsWith("}") }
            .distinct()
    }

    private fun normalizePathCandidate(value: String): String =
        value.trim()
            .trim('"', '\'', '`', ',')
            .replace("\\", "/")
            .removePrefix("./")
            .removePrefix("/")
}