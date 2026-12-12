package com.airepo.agent

import com.airepo.domain.LlmRequestConfig

/**
 * Абстракция над внешней чат-моделью.
 */
interface LlmClient {

    /**
     * Проверяет, доступны ли параметры подключения (провайдер + ключ)
     * для данного запроса.
     */
    fun isConfigured(config: LlmRequestConfig? = null): Boolean = true

    /**
     * Выполняет чат-запрос с системным и пользовательским сообщениями
     * и возвращает текст ответа модели.
     */
    fun chat(system: String, user: String, config: LlmRequestConfig? = null): String
}