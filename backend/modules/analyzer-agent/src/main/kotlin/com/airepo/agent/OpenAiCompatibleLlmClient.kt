package com.airepo.agent

import com.airepo.domain.LlmRequestConfig
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * Клиент для внешних OpenAI-совместимых провайдеров:
 * OpenRouter, OpenAI, DeepSeek и Gemini (OpenAI compatibility endpoint).
 */
@Component
class OpenAiCompatibleLlmClient(
    private val props: AgentProperties,
    private val resolver: LlmProviderResolver,
) : LlmClient {

    private val log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient::class.java)
    private val mapper = ObjectMapper()
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(props.timeout)
        .build()

    override fun isConfigured(config: LlmRequestConfig?): Boolean =
        resolver.resolveOrNull(config) != null

    override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
        val connection = resolver.resolveOrNull(config)
            ?: throw IllegalStateException(
                "API-ключ для провайдера ${(config?.provider ?: props.defaultProvider).name} не задан"
            )

        val payload = mapper.writeValueAsString(
            mapOf(
                "model" to connection.model,
                "stream" to false,
                "temperature" to 0.2,
                "max_tokens" to props.maxTokens,
                "messages" to listOf(
                    mapOf("role" to "system", "content" to system),
                    mapOf("role" to "user", "content" to user),
                ),
            )
        )

        val requestBuilder = HttpRequest.newBuilder(URI.create(connection.endpointUrl))
            .timeout(props.timeout)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${connection.apiKey}")

        connection.extraHeaders.forEach { (name, value) ->
            requestBuilder.header(name, value)
        }

        val request = requestBuilder
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()

        val response = sendWithRetry(request, connection.provider.name)
        if (response.statusCode() !in 200..299) {
            val snippet = response.body().take(400)
            throw IllegalStateException(
                "LLM request to ${connection.provider.name} failed (${response.statusCode()}):$snippet"
            )
        }

        val tree = mapper.readTree(response.body())
        val choices = tree.path("choices")
        if (!choices.isArray || choices.isEmpty) {
            throw IllegalStateException("LLM response from ${connection.provider.name} contains no choices")
        }

        val message = choices[0].path("message")
        val contentNode = message.path("content")
        return when {
            contentNode.isTextual -> contentNode.asText("")
            contentNode.isArray -> contentNode
                .mapNotNull { it.path("text").takeIf { t -> t.isTextual }?.asText() }
                .joinToString("\n")
            else -> ""
        }
    }

    private fun sendWithRetry(request: HttpRequest, providerName: String): HttpResponse<String> {
        val maxAttempts = props.retryMaxAttempts.coerceAtLeast(1)
        var lastResponse: HttpResponse<String>? = null

        for (attempt in 1..maxAttempts) {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            lastResponse = response

            if (response.statusCode() !in RETRYABLE_STATUSES || attempt == maxAttempts) {
                return response
            }

            val delayMs = computeBackoffMs(response, attempt)
            log.warn(
                "LLM {} вернул HTTP {}, повторная попытка {}/{} через {} мс",
                providerName,
                response.statusCode(),
                attempt + 1,
                maxAttempts,
                delayMs,
            )
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return response
                }
            }
        }
        return requireNotNull(lastResponse)
    }

    private fun computeBackoffMs(response: HttpResponse<String>, attempt: Int): Long {
        val baseMs = props.retryBaseDelay.toMillis().coerceAtLeast(0L)
        if (baseMs == 0L) return 0L

        val retryAfterSec = response.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull()
        if (retryAfterSec != null && retryAfterSec > 0) {
            return (retryAfterSec * 1_000L).coerceAtMost(MAX_BACKOFF_MS)
        }
        val exp = baseMs * (1L shl (attempt - 1).coerceAtMost(4))
        return exp.coerceAtMost(MAX_BACKOFF_MS)
    }

    private companion object {
        val RETRYABLE_STATUSES = setOf(429, 502, 503, 504)
        const val MAX_BACKOFF_MS = 15_000L
    }
}