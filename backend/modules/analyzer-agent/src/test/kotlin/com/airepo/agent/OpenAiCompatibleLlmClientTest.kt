package com.airepo.agent

import com.airepo.domain.LlmProvider
import com.airepo.domain.LlmRequestConfig
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenAiCompatibleLlmClientTest {

    private val mapper = ObjectMapper()

    private fun withServer(
        handler: (body: String, headers: Map<String, List<String>>, attempt: Int) -> Pair<Int, String>,
        block: (baseUrl: String) -> Unit,
    ) {
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val requestBody = exchange.requestBody.bufferedReader().readText()
            val reqHeaders = exchange.requestHeaders.entries.associate { it.key to it.value }
            val (status, respBody) = handler(requestBody, reqHeaders, attempts.incrementAndGet())
            val bytes = respBody.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/v1")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `isConfigured и chat бросает исключение при отсутствии ключа`() {
        val props = AgentProperties()
        val client = OpenAiCompatibleLlmClient(props, LlmProviderResolver(props))

        assertFalse(client.isConfigured())
        assertFailsWith<IllegalStateException> {
            client.chat("sys", "usr")
        }
    }

    @Test
    fun `chat отправляет OpenAI-payload, заголовки OpenRouter и разбирает строковый ответ`() {
        var capturedBody = ""
        var capturedAuth = ""
        var capturedTitle = ""

        withServer({ body, headers, _ ->
            capturedBody = body
            capturedAuth = headers["Authorization"]?.firstOrNull().orEmpty()
            capturedTitle = headers["X-title"]?.firstOrNull()
                ?: headers["X-Title"]?.firstOrNull().orEmpty()
            200 to """{"choices":[{"message":{"content":"готово"}}]}"""
        }) { baseUrl ->
            val props = AgentProperties().apply {
                defaultProvider = LlmProvider.OPENROUTER
                apiKey = "secret-token"
                this.baseUrl = baseUrl
                model = "test-model"
                openRouterTitle = "AI-Repo"
            }
            val client = OpenAiCompatibleLlmClient(props, LlmProviderResolver(props))

            assertTrue(client.isConfigured())
            val reply = client.chat("system-msg", "user-msg")

            assertEquals("готово", reply)
            assertEquals("Bearer secret-token", capturedAuth)
            assertEquals("AI-Repo", capturedTitle)

            val sent = mapper.readTree(capturedBody)
            assertEquals("test-model", sent["model"].asText())
            assertEquals("system-msg", sent["messages"][0]["content"].asText())
            assertEquals("user-msg", sent["messages"][1]["content"].asText())
        }
    }

    @Test
    fun `chat разбирает массивный content и повторяет запрос при 503`() {
        val callCount = AtomicInteger(0)

        withServer({ _, _, attempt ->
            callCount.set(attempt)
            if (attempt == 1) {
                503 to """{"error":"temporary"}"""
            } else {
                200 to """{"choices":[{"message":{"content":[{"type":"text","text":"часть 1"},{"type":"text","text":"часть 2"}]}}]}"""
            }
        }) { baseUrl ->
            val props = AgentProperties().apply {
                retryMaxAttempts = 3
                retryBaseDelay = Duration.ofMillis(10)
                providers = mapOf(
                    LlmProvider.OPENAI to AgentProperties.ProviderSettings().apply {
                        this.baseUrl = baseUrl
                    },
                )
            }
            val client = OpenAiCompatibleLlmClient(props, LlmProviderResolver(props))

            val reply = client.chat(
                "sys",
                "usr",
                LlmRequestConfig(provider = LlmProvider.OPENAI, apiKey = "user-key"),
            )

            assertEquals(2, callCount.get())
            assertEquals("часть 1\nчасть 2", reply)
        }
    }

    @Test
    fun `chat выбрасывает IllegalStateException при 401 или пустых choices`() {
        withServer({ _, _, _ -> 401 to """{"error":"bad key"}""" }) { baseUrl ->
            val props = AgentProperties().apply {
                this.baseUrl = baseUrl
                this.apiKey = "bad"
                this.retryMaxAttempts = 2
            }
            val client = OpenAiCompatibleLlmClient(props, LlmProviderResolver(props))
            assertFailsWith<IllegalStateException> { client.chat("s", "u") }
        }

        withServer({ _, _, _ -> 200 to """{"choices":[]}""" }) { baseUrl ->
            val props = AgentProperties().apply {
                this.baseUrl = baseUrl
                this.apiKey = "ok"
            }
            val client = OpenAiCompatibleLlmClient(props, LlmProviderResolver(props))
            assertFailsWith<IllegalStateException> { client.chat("s", "u") }
        }
    }
}