package com.airepo.domain

data class LlmRequestConfig(
    val provider: LlmProvider? = null,
    val apiKey: String? = null,
    val model: String? = null,
) {
    override fun toString(): String =
        "LlmRequestConfig(provider=$provider, apiKey=${if (apiKey.isNullOrBlank()) "<empty>" else "***"}, model=$model)"
}
