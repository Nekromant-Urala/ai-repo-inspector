package com.airepo.agent

import com.airepo.analyzer.AnalysisContext
import com.airepo.domain.CriterionResult
import com.airepo.domain.CustomCriterion
import com.airepo.domain.Finding
import com.airepo.domain.LlmProvider
import com.airepo.domain.LlmRequestConfig
import com.airepo.domain.RepositorySource
import com.airepo.domain.Severity
import com.airepo.domain.SourceType
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnalysisAgentExtendedTest {

    private fun context(root: Path) = AnalysisContext(
        rootDir = root,
        source = RepositorySource(SourceType.GIT_URL, "https://github.com/owner/project"),
    )

    @Test
    fun `evaluateCustomCriteria при ненастроенном ключе не вызывает LLM и сообщает об этом`(@TempDir root: Path) {
        Files.writeString(root.resolve("Main.kt"), "fun main() {}")
        var chatCalled = false
        val client = object : LlmClient {
            override fun isConfigured(config: LlmRequestConfig?): Boolean = false
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
                chatCalled = true
                return ""
            }
        }
        val props = AgentProperties().apply { enabled = true }
        val agent = AnalysisAgent(client, props, AgentPromptBuilder(), AgentResultParser())

        val result = agent.evaluateCustomCriteria(
            context(root),
            listOf(CustomCriterion("Чистота", "0-10", "Проверить код")),
        )

        assertFalse(chatCalled)
        assertEquals(1, result.size)
        assertTrue(result.single().description.contains("не настроен"))
    }

    @Test
    fun `evaluateCustomCriteria при отсутствии текстовых файлов не вызывает LLM`(@TempDir root: Path) {
        Files.writeString(root.resolve("logo.png"), "png")
        var chatCalled = false
        val client = object : LlmClient {
            override fun isConfigured(config: LlmRequestConfig?): Boolean = true
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
                chatCalled = true
                return ""
            }
        }
        val props = AgentProperties().apply { enabled = true }
        val agent = AnalysisAgent(client, props, AgentPromptBuilder(), AgentResultParser())

        val result = agent.evaluateCustomCriteria(
            context(root),
            listOf(CustomCriterion("Документация", "0-10", "Проверить README")),
        )

        assertFalse(chatCalled)
        assertTrue(result.single().description.contains("не найдено текстовых файлов"))
    }

    @Test
    fun `evaluateCustomCriteria выполняет 2 шага и передаёт только выбранные файлы и llmConfig`(@TempDir root: Path) {
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("README.md"), "# Demo README")
        Files.writeString(root.resolve("src/Target.kt"), "val targetMarker = 42")
        Files.writeString(root.resolve("src/Other.kt"), "val ignoredMarker = 99")

        val calls = mutableListOf<Triple<String, String, LlmRequestConfig?>>()
        val client = object : LlmClient {
            override fun isConfigured(config: LlmRequestConfig?): Boolean = true
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
                calls += Triple(system, user, config)
                return if (calls.size == 1) {
                    """{"files":["src/Target.kt"]}"""
                } else {
                    """{"description":"Оценка 9/10 по Target.kt"}"""
                }
            }
        }
        val props = AgentProperties().apply { enabled = true }
        val agent = AnalysisAgent(client, props, AgentPromptBuilder(), AgentResultParser())
        val llmConfig = LlmRequestConfig(provider = LlmProvider.OPENAI, apiKey = "k")

        val result = agent.evaluateCustomCriteria(
            context(root),
            listOf(CustomCriterion("Качество", "0-10", "Проверить Target.kt")),
            llmConfig,
        )

        assertEquals(2, calls.size)
        assertTrue(calls[0].second.contains("# Demo README"))
        assertTrue(calls[1].second.contains("targetMarker"))
        assertFalse(calls[1].second.contains("ignoredMarker"))
        assertEquals(llmConfig, calls[0].third)
        assertEquals(llmConfig, calls[1].third)
        assertEquals("Оценка 9/10 по Target.kt", result.single().description)
    }

    @Test
    fun `evaluateCustomCriteria корректно обрабатывает сбои шага 1 и шага 2`(@TempDir root: Path) {
        Files.writeString(root.resolve("App.kt"), "fun main() {}")

        val failingStep1Client = object : LlmClient {
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
                throw RuntimeException("timeout")
            }
        }
        val props = AgentProperties().apply { enabled = true }
        val agent1 = AnalysisAgent(failingStep1Client, props, AgentPromptBuilder(), AgentResultParser())
        val res1 = agent1.evaluateCustomCriteria(
            context(root),
            listOf(CustomCriterion("Тест", "0-10", "описание")),
        )
        assertTrue(res1.single().description.contains("Не удалось обратиться"))

        var step = 0
        val failingStep2Client = object : LlmClient {
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
                step++
                if (step == 1) return """{"files":[]}"""
                throw RuntimeException("500")
            }
        }
        val agent2 = AnalysisAgent(failingStep2Client, props, AgentPromptBuilder(), AgentResultParser())
        val res2 = agent2.evaluateCustomCriteria(
            context(root),
            listOf(CustomCriterion("Тест", "0-10", "описание")),
        )
        assertTrue(res2.single().description.contains("Не удалось получить описание"))
    }

    @Test
    fun `recommendFixes ограничивает список 8 пунктами и использует фолбэк при пустом или ошибочном ответе LLM`() {
        val props = AgentProperties().apply { enabled = true }

        val tenItemsClient = object : LlmClient {
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String =
                (1..10).joinToString(prefix = "[", postfix = "]") { "\"Фикс $it\"" }
        }
        val limited = AnalysisAgent(tenItemsClient, props, AgentPromptBuilder(), AgentResultParser())
            .recommendFixes(emptyList(), emptyList())
        assertEquals(8, limited.size)

        val failingClient = object : LlmClient {
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String {
                throw IllegalStateException("LLM down")
            }
        }
        val criteria = listOf(
            CriterionResult(
                criterionId = "readme",
                criterionName = "README",
                score = 60.0,
                summary = "Мало разделов",
                findings = listOf(
                    Finding(file = "README.md", message = "Нет запуска", severity = Severity.WARNING),
                    Finding(file = null, message = "Просто заметка", severity = Severity.INFO),
                ),
            ),
            CriterionResult(
                criterionId = "sec",
                criterionName = "Безопасность",
                score = 40.0,
                summary = "Найден ключ",
                findings = listOf(
                    Finding(file = "Config.kt", message = "Утечка токена", severity = Severity.ERROR),
                ),
            ),
        )

        val fallback = AnalysisAgent(failingClient, props, AgentPromptBuilder(), AgentResultParser())
            .recommendFixes(criteria, emptyList())

        assertEquals(
            listOf(
                "Безопасность: Утечка токена (Config.kt)",
                "README: Нет запуска (README.md)",
            ),
            fallback,
        )

        val emptyAnswerClient = object : LlmClient {
            override fun chat(system: String, user: String, config: LlmRequestConfig?): String = "[]"
        }
        val scoreFallback = AnalysisAgent(emptyAnswerClient, props, AgentPromptBuilder(), AgentResultParser())
            .recommendFixes(
                listOf(
                    CriterionResult("a", "Критерий A", 70.0, "Нужно улучшить A"),
                    CriterionResult("b", "Критерий B", 95.0, "Отлично B"),
                    CriterionResult("c", "Критерий C", 30.0, "Плохо C"),
                ),
                emptyList(),
            )

        assertEquals(
            listOf("Критерий C: Плохо C", "Критерий A: Нужно улучшить A"),
            scoreFallback,
        )
    }
}