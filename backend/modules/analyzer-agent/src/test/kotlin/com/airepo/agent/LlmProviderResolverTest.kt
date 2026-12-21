package com.airepo.agent

import com.airepo.domain.LlmProvider
import com.airepo.domain.LlmRequestConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LlmProviderResolverTest {

    @Test
    fun `LlmProviderTemplate содержит шаблоны для всех провайдеров`() {
        LlmProvider.entries.forEach { provider ->
            val template = LlmProviderTemplate.forProvider(provider)
            assertEquals(provider, template.provider)
            assertTrue(template.defaultEndpointUrl.startsWith("https://"))
            assertTrue(template.defaultModel.isNotBlank())
        }
    }

    @Test
    fun `resolveOrNull возвращает null без ключа и маскирует ключ в toString`() {
        val resolver = LlmProviderResolver(AgentProperties())
        assertNull(resolver.resolveOrNull())
        assertFalse(resolver.hasServerKey(LlmProvider.OPENROUTER))

        val resolved = resolver.resolveOrNull(
            LlmRequestConfig(provider = LlmProvider.OPENAI, apiKey = "super-secret-key"),
        )
        assertNotNull(resolved)
        assertFalse(resolved.toString().contains("super-secret-key"))
        assertTrue(resolved.toString().contains("***"))
    }

    @Test
    fun `resolveOrNull применяет приоритеты ключей, моделей, URL и OpenRouter-заголовков`() {
        val props = AgentProperties().apply {
            defaultProvider = LlmProvider.OPENROUTER
            apiKey = "server-default-key"
            baseUrl = "https://proxy.example/v1/"
            model = "custom-default-model"
            openRouterReferer = "https://airepo.local"
            openRouterTitle = "Inspector"
            providers = mapOf(
                LlmProvider.DEEPSEEK to AgentProperties.ProviderSettings().apply {
                    baseUrl = "https://ds.example/api/chat/completions"
                    model = "deepseek-reasoner"
                    apiKey = "ds-server-key"
                },
            )
        }
        val resolver = LlmProviderResolver(props)

        assertTrue(resolver.hasServerKey(LlmProvider.OPENROUTER))
        assertTrue(resolver.hasServerKey(LlmProvider.DEEPSEEK))
        assertFalse(resolver.hasServerKey(LlmProvider.GEMINI))

        val openRouter = resolver.resolveOrNull()
        assertNotNull(openRouter)
        assertEquals("https://proxy.example/v1/chat/completions", openRouter.endpointUrl)
        assertEquals("custom-default-model", openRouter.model)
        assertEquals("server-default-key", openRouter.apiKey)
        assertEquals(
            mapOf("HTTP-Referer" to "https://airepo.local", "X-Title" to "Inspector"),
            openRouter.extraHeaders,
        )

        val deepseek = resolver.resolveOrNull(
            LlmRequestConfig(provider = LlmProvider.DEEPSEEK, apiKey = "user-ds-key", model = "deepseek-chat"),
        )
        assertNotNull(deepseek)
        assertEquals("https://ds.example/api/chat/completions", deepseek.endpointUrl)
        assertEquals("deepseek-chat", deepseek.model)
        assertEquals("user-ds-key", deepseek.apiKey)
        assertTrue(deepseek.extraHeaders.isEmpty())

        val gemini = resolver.resolveOrNull(
            LlmRequestConfig(provider = LlmProvider.GEMINI, apiKey = "gem-key"),
        )
        assertNotNull(gemini)
        // props.baseUrl не должен подмешиваться в не-default провайдер
        assertEquals(LlmProviderTemplate.forProvider(LlmProvider.GEMINI).defaultEndpointUrl, gemini.endpointUrl)
        assertEquals(LlmProviderTemplate.forProvider(LlmProvider.GEMINI).defaultModel, gemini.model)
    }
}