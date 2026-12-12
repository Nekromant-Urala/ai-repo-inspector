package com.airepo.agent

import com.airepo.analyzer.AnalysisContext
import com.airepo.domain.CriterionResult
import com.airepo.domain.CustomCriterion
import com.airepo.domain.CustomCriterionAssessment
import com.airepo.domain.LlmRequestConfig
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component

/**
 * ИИ-агент: оценивает пользовательские критерии в два шага
 * (1. выбор файлов по дереву проекта + README; 2. оценка по выбранным файлам)
 * и формирует список рекомендаций.
 */
@Component
class AnalysisAgent(
    private val client: LlmClient,
    private val props: AgentProperties,
    private val promptBuilder: AgentPromptBuilder,
    private val parser: AgentResultParser,
) {
    private val log = LoggerFactory.getLogger(AnalysisAgent::class.java)

    fun evaluateCustomCriteria(
        context: AnalysisContext,
        customCriteria: List<CustomCriterion>,
        llmConfig: LlmRequestConfig? = null,
    ): List<CustomCriterionAssessment> {
        if (!props.enabled || customCriteria.isEmpty()) return emptyList()

        if (!client.isConfigured(llmConfig)) {
            return customCriteria.map { criterion ->
                CustomCriterionAssessment(
                    name = criterion.name,
                    description = "API-ключ для внешней LLM не настроен — критерий «${criterion.name}» не оценён.",
                )
            }
        }

        val projectFiles = promptBuilder.collectProjectFiles(context.rootDir)
        if (projectFiles.isEmpty()) {
            return customCriteria.map { criterion ->
                CustomCriterionAssessment(
                    name = criterion.name,
                    description = "В проекте не найдено текстовых файлов для оценки критерия «${criterion.name}».",
                )
            }
        }

        val projectTree = promptBuilder.formatProjectTree(projectFiles, props.maxTreeFiles)
        val readme = promptBuilder.readReadme(context.rootDir, props.maxReadmeChars)

        return customCriteria.map { criterion ->
            evaluateSingleCriterionTwoStep(
                context = context,
                criterion = criterion,
                projectFiles = projectFiles,
                projectTree = projectTree,
                readme = readme,
                llmConfig = llmConfig,
            )
        }
    }

    private fun evaluateSingleCriterionTwoStep(
        context: AnalysisContext,
        criterion: CustomCriterion,
        projectFiles: List<String>,
        projectTree: String,
        readme: String?,
        llmConfig: LlmRequestConfig?,
    ): CustomCriterionAssessment {
        // Шаг 1: отправляем критерий, иерархию и README -> получаем список нужных файлов
        val (selectSystem, selectUser) = promptBuilder.selectFilesPrompt(
            criterion = criterion,
            projectTree = projectTree,
            readme = readme,
            maxSelectedFiles = props.maxSelectedFiles,
        )
        val selectRaw = runCatching { client.chat(selectSystem, selectUser, llmConfig) }
            .onFailure { log.warn("Ошибка LLM на шаге выбора файлов для «{}»: {}", criterion.name, it.message) }
            .getOrElse {
                return CustomCriterionAssessment(
                    name = criterion.name,
                    description = "Не удалось обратиться к внешней LLM по критерию «${criterion.name}».",
                )
            }

        val requestedPaths = parser.parseSelectedFiles(selectRaw)
        val selectedFiles = promptBuilder.readRequestedFiles(
            root = context.rootDir,
            requestedPaths = requestedPaths,
            projectFiles = projectFiles,
            maxFiles = props.maxSelectedFiles,
            maxFileChars = props.maxFileChars,
            maxTotalChars = props.maxTotalFilesChars,
        )

        // Шаг 2: отправляем выбранные файлы -> получаем итоговое описание для отчёта
        val (evalSystem, evalUser) = promptBuilder.evaluateWithSelectedFilesPrompt(
            criterion = criterion,
            projectTree = projectTree,
            readme = readme,
            payload = selectedFiles,
        )
        val evalRaw = runCatching { client.chat(evalSystem, evalUser, llmConfig) }
            .onFailure { log.warn("Ошибка LLM на шаге оценки для «{}»: {}", criterion.name, it.message) }
            .getOrDefault("")

        val description = parser.parseDescription(evalRaw)
        return CustomCriterionAssessment(
            name = criterion.name,
            description = description.ifBlank {
                "Не удалось получить описание от ИИ-агента по критерию «${criterion.name}»."
            },
        )
    }

    fun recommendFixes(
        criteria: List<CriterionResult>,
        customCriteria: List<CustomCriterion>,
        llmConfig: LlmRequestConfig? = null,
    ): List<String> {
        if (!props.enabled || !client.isConfigured(llmConfig)) return emptyList()

        val (system, user) = promptBuilder.recommendationsPrompt(criteria, customCriteria)
        val fromLlm = runCatching { parser.parseStrings(client.chat(system, user, llmConfig)) }
            .onFailure { log.warn("Ошибка LLM при генерации рекомендаций: {}", it.message) }
            .getOrDefault(emptyList())
            .take(MAX_RECOMMENDATIONS)

        if (fromLlm.isNotEmpty()) return fromLlm

        log.info("LLM не вернула список рекомендаций — используется фолбэк по замечаниям встроенных критериев")
        return fallbackRecommendations(criteria)
    }

    private fun fallbackRecommendations(criteria: List<CriterionResult>): List<String> {
        val fromFindings = criteria
            .flatMap { result ->
                result.findings
                    .filter { it.severity.name in setOf("ERROR", "WARNING") }
                    .map { finding ->
                        val priority = if (finding.severity.name == "ERROR") 0 else 1
                        val loc = finding.file?.let { " ($it)" }.orEmpty()
                        priority to "${result.criterionName}: ${finding.message}$loc"
                    }
            }
            .sortedBy { it.first }
            .map { it.second }
            .distinct()
            .take(MAX_RECOMMENDATIONS)

        if (fromFindings.isNotEmpty()) return fromFindings

        return criteria
            .filter { it.score < 80.0 }
            .sortedBy { it.score }
            .map { "${it.criterionName}: ${it.summary}" }
            .distinct()
            .take(MAX_RECOMMENDATIONS)
    }

    private companion object {
        const val MAX_RECOMMENDATIONS = 8
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AgentProperties::class)
class AgentConfiguration