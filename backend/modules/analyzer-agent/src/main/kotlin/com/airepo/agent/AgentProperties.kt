package com.airepo.agent

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Настройки ИИ-агента.
 *
 * По умолчанию агент выключен (graceful degradation): без `agent.enabled=true`
 * кастомные критерии не оцениваются, рекомендации не формируются.
 */
@ConfigurationProperties(prefix = "agent")
class AgentProperties {

    /** Включает вызовы LLM. Когда false, агент возвращает пустые результаты. */
    var enabled: Boolean = false

    /** Базовый URL OpenAI-совместимого эндпоинта (Ollama: `http://host:11434`). */
    var baseUrl: String = "http://localhost:11434"

    /** Имя модели (для CPU оптимальна компактная модель `llama3.2:3b`). */
    var model: String = "llama3.2:3b"

    /** Ключ доступа для внешнего OpenAI-совместимого API. */
    var apiKey: String = ""

    /** Таймаут HTTP-запроса к LLM. */
    var timeout: Duration = Duration.ofMinutes(5)

    /** Максимальное число токенов в ответе модели. */
    var maxTokens: Int = 512

    /** Максимальное число чанков исходного кода на одну проверку. */
    var maxChunks: Int = 4

    /** Максимальный размер одного чанка в символах (~1800–2200 токенов). */
    var chunkChars: Int = 6_000
}