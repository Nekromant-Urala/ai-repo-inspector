package com.airepo.agent

import com.airepo.analyzer.AnalysisContext
import com.airepo.domain.CriterionResult
import com.airepo.domain.CustomCriterion
import com.airepo.domain.CustomCriterionAssessment
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component

/**
 * ИИ-агент: оценивает пользовательские критерии и формирует список рекомендаций.
 *
 * Все кастомные критерии оцениваются пакетно за один проход по чанкам,
 * чтобы минимизировать количество обращений к LLM.
 */
@Component
class AnalysisAgent(
    private val client: LlmClient,
    private val props: AgentProperties,
    private val promptBuilder: AgentPromptBuilder,
    private val parser: AgentResultParser,
) {

    fun evaluateCustomCriteria(
        context: AnalysisContext,
        customCriteria: List<CustomCriterion>,
    ): List<CustomCriterionAssessment> {
        if (!props.enabled || customCriteria.isEmpty()) return emptyList()

        val chunks = promptBuilder.splitIntoChunks(
            root = context.rootDir,
            maxChunks = props.maxChunks,
            chunkChars = props.chunkChars,
        )
        if (chunks.isEmpty()) {
            return customCriteria.map { criterion ->
                CustomCriterionAssessment(
                    name = criterion.name,
                    description = "Не удалось прочитать исходники проекта по критерию «${criterion.name}».",
                )
            }
        }

        // Если весь проект влез в 1 чанк — оцениваем все критерии за один вызов без агрегации
        if (chunks.size == 1) {
            val (system, user) = promptBuilder.evaluateSingleChunkAllPrompt(customCriteria, chunks.single())
            val raw = runCatching { client.chat(system, user) }.getOrDefault("")
            val parsed = parser.parseBatchDescriptions(raw, customCriteria)
            return customCriteria.map { criterion ->
                CustomCriterionAssessment(
                    name = criterion.name,
                    description = parsed[criterion.name].orEmpty().ifBlank {
                        "Не удалось получить описание от ИИ-агента по критерию «${criterion.name}»."
                    },
                )
            }
        }

        // Если чанков несколько — собираем наблюдения по всем критериям за 1 запрос на чанк
        val partialsByCriterion = customCriteria.associate { it.name to mutableListOf<String>() }
        chunks.forEachIndexed { index, chunk ->
            val (system, user) = promptBuilder.evaluateAllChunkPrompt(
                criteria = customCriteria,
                chunkIndex = index + 1,
                chunkCount = chunks.size,
                chunk = chunk,
            )
            val raw = runCatching { client.chat(system, user) }.getOrDefault("")
            val chunkObservations = parser.parseBatchDescriptions(raw, customCriteria)
            for (criterion in customCriteria) {
                val note = chunkObservations[criterion.name].orEmpty()
                if (note.isNotBlank()) {
                    partialsByCriterion.getValue(criterion.name) += note
                }
            }
        }

        // Финальная агрегация сразу по всем критериям за 1 запрос
        val (aggSystem, aggUser) = promptBuilder.aggregateAllPrompt(customCriteria, partialsByCriterion)
        val aggRaw = runCatching { client.chat(aggSystem, aggUser) }.getOrDefault("")
        val aggregated = parser.parseBatchDescriptions(aggRaw, customCriteria)

        return customCriteria.map { criterion ->
            val fallbackFromPartials = partialsByCriterion[criterion.name].orEmpty().joinToString(" ")
            val description = aggregated[criterion.name].orEmpty().ifBlank { fallbackFromPartials }
            CustomCriterionAssessment(
                name = criterion.name,
                description = description.ifBlank {
                    "Не удалось получить описание от ИИ-агента по критерию «${criterion.name}»."
                },
            )
        }
    }

    fun recommendFixes(
        criteria: List<CriterionResult>,
        customCriteria: List<CustomCriterion>,
    ): List<String> {
        if (!props.enabled) return emptyList()

        val (system, user) = promptBuilder.recommendationsPrompt(criteria, customCriteria)
        return runCatching { parser.parseStrings(client.chat(system, user)) }
            .getOrDefault(emptyList())
            .take(MAX_RECOMMENDATIONS)
    }

    private companion object {
        const val MAX_RECOMMENDATIONS = 8
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AgentProperties::class)
class AgentConfiguration