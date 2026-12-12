package com.airepo.agent

import com.airepo.domain.LlmProvider
import com.airepo.domain.LlmRequestConfig
import org.springframework.stereotype.Component

data class ResolvedLlmConnection(
    val provider: LlmProvider,
    val endpointUrl: String,
    val model: String,
    val apiKey: String,
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    override fun toString(): String =
        "ResolvedLlmConnection(provider=$provider, endpointUrl=$endpointUrl, model=$model, apiKey=***)"
}

/**
 * Вычисляет итоговую конфигурацию подключения (URL, модель, ключ, заголовки),
 * объединяя встроенные шаблоны, настройки из application.yml и параметры пользователя.
 */
@Component
class LlmProviderResolver(
    private val props: AgentProperties,
) {

    fun hasServerKey(provider: LlmProvider): Boolean =
        resolveServerKey(provider).isNotBlank()

    fun resolveOrNull(override: LlmRequestConfig? = null): ResolvedLlmConnection? {
        val provider = override?.provider ?: props.defaultProvider
        val userKey = override?.apiKey?.trim().orEmpty()
        val apiKey = userKey.ifBlank { resolveServerKey(provider) }
        if (apiKey.isBlank()) return null

        val template = LlmProviderTemplate.forProvider(provider)
        val providerSettings = props.providers[provider]

        val rawUrl = providerSettings?.baseUrl?.trim()?.takeIf { it.isNotBlank() }
            ?: props.baseUrl.trim().takeIf { provider == props.defaultProvider && it.isNotBlank() }
            ?: template.defaultEndpointUrl

        val model = override?.model?.trim()?.takeIf { it.isNotBlank() }
            ?: providerSettings?.model?.trim()?.takeIf { it.isNotBlank() }
            ?: props.model.trim().takeIf { provider == props.defaultProvider && it.isNotBlank() }
            ?: template.defaultModel

        val extraHeaders = buildMap {
            if (provider == LlmProvider.OPENROUTER) {
                if (props.openRouterReferer.isNotBlank()) {
                    put("HTTP-Referer", props.openRouterReferer.trim())
                }
                if (props.openRouterTitle.isNotBlank()) {
                    put("X-Title", props.openRouterTitle.trim())
                }
            }
        }

        return ResolvedLlmConnection(
            provider = provider,
            endpointUrl = normalizeChatCompletionsUrl(rawUrl),
            model = model,
            apiKey = apiKey,
            extraHeaders = extraHeaders,
        )
    }

    private fun resolveServerKey(provider: LlmProvider): String {
        val providerKey = props.providers[provider]?.apiKey?.trim().orEmpty()
        if (providerKey.isNotBlank()) return providerKey
        return if (provider == props.defaultProvider) props.apiKey.trim() else ""
    }
}

internal fun normalizeChatCompletionsUrl(url: String): String {
    val trimmed = url.trim().trimEnd('/')
    return if (trimmed.endsWith("/chat/completions")) {
        trimmed
    } else {
        "$trimmed/chat/completions"
    }
}