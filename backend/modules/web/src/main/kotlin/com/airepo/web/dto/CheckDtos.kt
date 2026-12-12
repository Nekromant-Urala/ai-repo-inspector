package com.airepo.web.dto

import com.airepo.domain.CheckStatus
import com.airepo.domain.LlmProvider
import com.airepo.domain.SourceType

data class CustomCriterionDto(
    val name: String,
    val scale: String,
    val description: String,
)

/**
 * Настройки подключения к внешней LLM, передаваемые с фронта.
 * Не сохраняются в БД.
 */
data class LlmConfigDto(
    val provider: LlmProvider? = null,
    val apiKey: String? = null,
    val model: String? = null,
) {
    override fun toString(): String =
        "LlmConfigDto(provider=$provider, apiKey=${if (apiKey.isNullOrBlank()) "<empty>" else "***"}, model=$model)"
}

data class CreateCheckRequest(
    val type: SourceType,
    val value: String,
    val customCriteria: List<CustomCriterionDto> = emptyList(),
    val llmConfig: LlmConfigDto? = null,
)

data class RunCheckRequest(
    val llmConfig: LlmConfigDto? = null,
)

data class CheckResponse(
    val id: Long,
    val status: CheckStatus,
    val sourceType: SourceType,
    val sourceValue: String,
)
