package com.airepo.web.service

import com.airepo.domain.LlmRequestConfig
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Краткоживущее in-memory хранилище пользовательского LLM-конфига между
 * вызовами `POST /api/checks` и `POST /api/checks/{id}/run`.
 * Ключи не записываются в БД и удаляются сразу после старта анализа (или по TTL).
 */
@Component
class InMemoryLlmConfigStore {

    private data class Entry(
        val config: LlmRequestConfig,
        val expiresAt: Instant,
    )

    private val entries = ConcurrentHashMap<Long, Entry>()

    fun put(checkId: Long, config: LlmRequestConfig) {
        evictExpired()
        entries[checkId] = Entry(config, Instant.now().plus(TTL))
    }

    fun consume(checkId: Long): LlmRequestConfig? {
        evictExpired()
        val entry = entries.remove(checkId) ?: return null
        return if (entry.expiresAt.isAfter(Instant.now())) entry.config else null
    }

    private fun evictExpired() {
        val now = Instant.now()
        entries.entries.removeIf { it.value.expiresAt.isBefore(now) }
    }

    private companion object {
        val TTL: Duration = Duration.ofMinutes(15)
    }
}