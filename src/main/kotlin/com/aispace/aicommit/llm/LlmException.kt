package com.aispace.aicommit.llm

/**
 * Base exception for errors raised while communicating with an OpenAI-compatible LLM endpoint.
 */
open class LlmException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Raised when an in-flight LLM request is cancelled by the user or calling task.
 */
class LlmCancelledException : LlmException("Request cancelled")
