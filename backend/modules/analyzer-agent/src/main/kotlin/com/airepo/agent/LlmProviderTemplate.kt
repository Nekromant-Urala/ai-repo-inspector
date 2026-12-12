package com.airepo.agent

import com.airepo.domain.LlmProvider

data class LlmProviderTemplate(
    val provider: LlmProvider,
    val defaultEndpointUrl: String,
    val defaultModel: String,
) {
    companion object {
        private val TEMPLATES: Map<LlmProvider, LlmProviderTemplate> = mapOf(
            LlmProvider.OPENROUTER to LlmProviderTemplate(
                provider = LlmProvider.OPENROUTER,
                defaultEndpointUrl = "https://openrouter.ai/api/v1/chat/completions",
                defaultModel = "openai/gpt-4o-mini",
            ),
            LlmProvider.OPENAI to LlmProviderTemplate(
                provider = LlmProvider.OPENAI,
                defaultEndpointUrl = "https://api.openai.com/v1/chat/completions",
                defaultModel = "gpt-4o-mini",
            ),
            LlmProvider.DEEPSEEK to LlmProviderTemplate(
                provider = LlmProvider.DEEPSEEK,
                defaultEndpointUrl = "https://api.deepseek.com/chat/completions",
                defaultModel = "deepseek-chat",
            ),
            LlmProvider.GEMINI to LlmProviderTemplate(
                provider = LlmProvider.GEMINI,
                defaultEndpointUrl = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
                defaultModel = "gemini-2.5-flash",
            ),
        )

        fun forProvider(provider: LlmProvider): LlmProviderTemplate =
            TEMPLATES.getValue(provider)
    }
}
