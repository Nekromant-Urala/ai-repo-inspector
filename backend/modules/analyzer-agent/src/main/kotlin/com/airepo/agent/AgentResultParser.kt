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

    /** Разбирает массив строк (todo-список), с fallback на построчный разбор. */
    fun parseStrings(raw: String): List<String> {
        val json = extractJsonArray(raw)
        if (json != null) {
            val parsed = runCatching { mapper.readValue(json, Array<String>::class.java) }.getOrNull()
            if (parsed != null && parsed.isNotEmpty()) {
                return parsed.map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        return raw.lines()
            .map { it.trim().removePrefix("-").trim().removePrefix("*").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("```") }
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
}