package com.airepo.agent

import com.airepo.domain.LlmProvider
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Настройки ИИ-агента и шаблонов внешних провайдеров.
 *
 * По умолчанию агент выключен (`agent.enabled=false`) для безопасного прогона тестов/CI.
 * Когда агент включён, по умолчанию используется OpenRouter, а при передаче
 * пользовательского ключа — выбранный пользователем провайдер.
 */
@ConfigurationProperties(prefix = "agent")
class AgentProperties {

    /** Максимальное число попыток HTTP-запроса к LLM при 429/5xx. */
    var retryMaxAttempts: Int = 3

    /** Базовая задержка перед повтором запроса (увеличивается экспоненциально). */
    var retryBaseDelay: Duration = Duration.ofMillis(1_500)

    /** Включает вызовы LLM. Когда false, агент возвращает пустые результаты. */
    var enabled: Boolean = false

    /** Провайдер по умолчанию, если пользователь не выбрал другого. */
    var defaultProvider: LlmProvider = LlmProvider.OPENROUTER

    /** Серверный ключ по умолчанию (обычно для OpenRouter). */
    var apiKey: String = ""

    /** Опциональное переопределение базового URL для провайдера по умолчанию. */
    var baseUrl: String = ""

    /** Опциональное переопределение модели для провайдера по умолчанию. */
    var model: String = ""

    /** Таймаут HTTP-запроса к LLM. */
    var timeout: Duration = Duration.ofMinutes(2)

    /** Максимальное число токенов в ответе модели. */
    var maxTokens: Int = 2_048

    /** Максимальное число файлов в дереве проекта на шаге 1. */
    var maxTreeFiles: Int = 300

    /** Максимальный размер README в символах на шаге 1 и 2. */
    var maxReadmeChars: Int = 8_000

    /** Максимальное количество файлов, которое LLM может запросить на шаге 1. */
    var maxSelectedFiles: Int = 10

    /** Максимальный размер одного запрошенного файла в символах. */
    var maxFileChars: Int = 8_000

    /** Суммарный лимит символов всех прочитанных файлов на шаге 2. */
    var maxTotalFilesChars: Int = 40_000

    /** Опциональные атрибуционные заголовки OpenRouter. */
    var openRouterReferer: String = ""
    var openRouterTitle: String = "AI-Repo Inspector"

    /** Настройки конкретных провайдеров (переопределяют встроенные шаблоны). */
    var providers: Map<LlmProvider, ProviderSettings> = emptyMap()

    class ProviderSettings {
        var baseUrl: String = ""
        var model: String = ""
        var apiKey: String = ""
    }
}