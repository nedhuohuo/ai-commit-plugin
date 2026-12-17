package com.aispace.aicommit.llm

import com.aispace.aicommit.model.ModelProfile
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * OpenAI-compatible HTTP client supporting `/models` discovery and `/chat/completions`
 * (both SSE streaming and non-streaming).
 */
object OpenAiClient {

    private const val CANCEL_POLL_INTERVAL_MS = 100L
    private const val MAX_RAW_ERROR_LENGTH = 300
    private const val SSE_DATA_PREFIX = "data:"
    private const val SSE_DONE_SENTINEL = "[DONE]"

    private val cancelWatcherExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ai-commit-llm-cancel-watcher").apply { isDaemon = true }
    }

    /**
     * Normalizes a user-configured Base URL by trimming whitespace and removing trailing slashes only.
     * Intentionally never appends `/v1` or guesses path segments.
     */
    fun normalizeBaseUrl(baseUrl: String): String {
        val normalized = baseUrl.trim().trimEnd('/')
        if (normalized.isEmpty()) {
            throw LlmException("Base URL must not be blank")
        }
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            throw LlmException("Base URL must start with http:// or https://")
        }
        val uri = try {
            URI.create(normalized)
        } catch (e: IllegalArgumentException) {
            throw LlmException("Invalid Base URL: ${e.message}", e)
        }
        if (uri.host.isNullOrBlank()) {
            throw LlmException("Invalid Base URL: missing host")
        }
        return normalized
    }

    /**
     * Fetches available model IDs from `GET <normalizedBaseUrl>/models`.
     */
    fun fetchModels(baseUrl: String, apiKey: String?, timeoutSeconds: Int): List<String> {
        validateTimeout(timeoutSeconds)
        val normalizedUrl = normalizeBaseUrl(baseUrl)
        val timeout = Duration.ofSeconds(timeoutSeconds.toLong())

        val requestBuilder = HttpRequest.newBuilder()
            .uri(URI.create("$normalizedUrl/models"))
            .timeout(timeout)
            .header("Accept", "application/json")
            .GET()
        applyAuthHeader(requestBuilder, apiKey)

        val client = createHttpClient(timeout)
        return try {
            val response = client.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() !in 200..299) {
                throw buildHttpStatusException(response.statusCode(), response.body())
            }
            parseModelsResponse(response.body())
        } catch (e: LlmException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LlmCancelledException()
        } catch (e: HttpTimeoutException) {
            throw LlmException("Request timed out after ${timeoutSeconds}s", e)
        } catch (e: IOException) {
            throw LlmException("Failed to fetch models: ${e.message}", e)
        } finally {
            client.shutdownNow()
        }
    }

    /**
     * Generates a commit message via `POST <normalizedBaseUrl>/chat/completions`.
     *
     * Explicitly reads only `content` (ignoring `reasoning_content`) and applies [OutputSanitizer]
     * / [StreamingOutputSanitizer].
     */
    fun generateCommitMessage(
        profile: ModelProfile,
        apiKey: String?,
        systemPrompt: String,
        userPrompt: String,
        streamEnabled: Boolean,
        timeoutSeconds: Int,
        isCancelled: () -> Boolean,
        onPartialContent: (String) -> Unit
    ): String {
        checkNotCancelled(isCancelled)
        validateTimeout(timeoutSeconds)
        if (profile.model.isBlank()) {
            throw LlmException("Model must not be blank")
        }

        val normalizedUrl = normalizeBaseUrl(profile.baseUrl)
        val timeout = Duration.ofSeconds(timeoutSeconds.toLong())
        val requestBody = buildChatCompletionsRequestBody(profile.model, systemPrompt, userPrompt, streamEnabled)

        val requestBuilder = HttpRequest.newBuilder()
            .uri(URI.create("$normalizedUrl/chat/completions"))
            .timeout(timeout)
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", if (streamEnabled) "text/event-stream" else "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
        applyAuthHeader(requestBuilder, apiKey)

        val client = createHttpClient(timeout)
        return try {
            if (streamEnabled) {
                executeStreamingRequest(client, requestBuilder.build(), timeoutSeconds, isCancelled, onPartialContent)
            } else {
                executeNonStreamingRequest(client, requestBuilder.build(), timeoutSeconds, isCancelled, onPartialContent)
            }
        } finally {
            client.shutdownNow()
        }
    }

    private fun executeStreamingRequest(
        client: HttpClient,
        request: HttpRequest,
        timeoutSeconds: Int,
        isCancelled: () -> Boolean,
        onPartialContent: (String) -> Unit
    ): String {
        val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        val response = awaitCancellable(future, timeoutSeconds, isCancelled)

        val inputStream = response.body()
        if (response.statusCode() !in 200..299) {
            val errorBody = readStreamAsStringSafely(inputStream)
            throw buildHttpStatusException(response.statusCode(), errorBody)
        }

        return readSseStream(inputStream, isCancelled, onPartialContent)
    }

    private fun executeNonStreamingRequest(
        client: HttpClient,
        request: HttpRequest,
        timeoutSeconds: Int,
        isCancelled: () -> Boolean,
        onPartialContent: (String) -> Unit
    ): String {
        val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        val response = awaitCancellable(future, timeoutSeconds, isCancelled)

        if (response.statusCode() !in 200..299) {
            throw buildHttpStatusException(response.statusCode(), response.body())
        }

        checkNotCancelled(isCancelled)
        val rawContent = extractNonStreamingContent(response.body())
        val finalText = OutputSanitizer.sanitizeFinal(rawContent)
        if (finalText.isBlank()) {
            throw LlmException("Model returned empty commit message")
        }

        checkNotCancelled(isCancelled)
        onPartialContent(finalText)
        return finalText
    }

    private fun readSseStream(
        inputStream: InputStream,
        isCancelled: () -> Boolean,
        onPartialContent: (String) -> Unit
    ): String {
        val sanitizer = StreamingOutputSanitizer()
        var lastEmitted = ""

        // Close the stream promptly if cancellation fires while readLine() is blocked on socket I/O.
        val watcher = cancelWatcherExecutor.scheduleAtFixedRate(
            {
                if (isCancelled()) {
                    closeQuietly(inputStream)
                }
            },
            CANCEL_POLL_INTERVAL_MS,
            CANCEL_POLL_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )

        try {
            BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    checkNotCancelled(isCancelled)
                    val line = reader.readLine() ?: break
                    checkNotCancelled(isCancelled)

                    if (!line.startsWith(SSE_DATA_PREFIX)) {
                        continue
                    }

                    val payload = line.substring(SSE_DATA_PREFIX.length).trim()
                    if (payload.isEmpty()) {
                        continue
                    }
                    if (payload == SSE_DONE_SENTINEL) {
                        break
                    }

                    val contentDelta = extractStreamingDeltaContent(payload) ?: continue
                    val cumulative = sanitizer.append(contentDelta)
                    if (cumulative != lastEmitted) {
                        lastEmitted = cumulative
                        checkNotCancelled(isCancelled)
                        onPartialContent(cumulative)
                    }
                }
            }
        } catch (e: LlmException) {
            throw e
        } catch (e: IOException) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw LlmCancelledException()
            }
            throw LlmException("Error reading SSE stream: ${e.message}", e)
        } finally {
            watcher.cancel(false)
            closeQuietly(inputStream)
        }

        checkNotCancelled(isCancelled)
        val finalText = sanitizer.finish()
        if (finalText.isBlank()) {
            throw LlmException("Model returned empty commit message")
        }
        if (finalText != lastEmitted) {
            onPartialContent(finalText)
        }
        return finalText
    }

    private fun <T> awaitCancellable(
        future: CompletableFuture<T>,
        timeoutSeconds: Int,
        isCancelled: () -> Boolean
    ): T {
        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                future.cancel(true)
                throw LlmCancelledException()
            }
            try {
                return future.get(CANCEL_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Continue polling cancellation flag until HTTP response or HttpClient timeout fires.
            } catch (e: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw LlmCancelledException()
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (isCancelled()) {
                    throw LlmCancelledException()
                }
                when (cause) {
                    is LlmException -> throw cause
                    is HttpTimeoutException -> throw LlmException("Request timed out after ${timeoutSeconds}s", cause)
                    is IOException -> throw LlmException("Network error: ${cause.message}", cause)
                    else -> throw LlmException("LLM request failed: ${cause?.message ?: e.message}", cause ?: e)
                }
            }
        }
    }

    private fun createHttpClient(connectTimeout: Duration): HttpClient {
        return HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    private fun applyAuthHeader(builder: HttpRequest.Builder, apiKey: String?) {
        if (!apiKey.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
    }

    private fun validateTimeout(timeoutSeconds: Int) {
        if (timeoutSeconds <= 0) {
            throw LlmException("Timeout must be greater than 0 seconds")
        }
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw LlmCancelledException()
        }
    }

    private fun buildChatCompletionsRequestBody(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        streamEnabled: Boolean
    ): String {
        val messages = JsonArray()
        messages.add(buildMessageObject("system", systemPrompt))
        messages.add(buildMessageObject("user", userPrompt))

        val root = JsonObject()
        root.addProperty("model", model)
        root.add("messages", messages)
        root.addProperty("stream", streamEnabled)
        return root.toString()
    }

    private fun buildMessageObject(role: String, content: String): JsonObject {
        val message = JsonObject()
        message.addProperty("role", role)
        message.addProperty("content", content)
        return message
    }

    private fun parseModelsResponse(body: String): List<String> {
        val root = parseJsonObject(body, "Invalid /models JSON response")
        val dataElement = root.get("data")
        if (dataElement == null || !dataElement.isJsonArray) {
            throw LlmException("Invalid /models response: missing 'data' array")
        }

        val modelIds = LinkedHashSet<String>()
        for (element in dataElement.asJsonArray) {
            if (!element.isJsonObject) {
                continue
            }
            val id = readStringField(element.asJsonObject, "id")
            if (!id.isNullOrBlank()) {
                modelIds.add(id)
            }
        }
        return modelIds.sorted()
    }

    private fun extractStreamingDeltaContent(payload: String): String? {
        val root = parseJsonObject(payload, "Invalid SSE chunk JSON")
        val errorElement = root.get("error")
        if (errorElement != null && !errorElement.isJsonNull) {
            val detail = extractErrorMessageFromJson(root) ?: payload
            throw LlmException("Stream error: $detail")
        }

        val choicesElement = root.get("choices")
        if (choicesElement == null || !choicesElement.isJsonArray) {
            return null
        }
        val choices = choicesElement.asJsonArray
        if (choices.size() == 0 || !choices[0].isJsonObject) {
            return null
        }
        val deltaElement = choices[0].asJsonObject.get("delta")
        if (deltaElement == null || !deltaElement.isJsonObject) {
            return null
        }
        // Strictly read `content` only; `reasoning_content` is intentionally ignored.
        return readStringField(deltaElement.asJsonObject, "content")
    }

    private fun extractNonStreamingContent(body: String): String {
        val root = parseJsonObject(body, "Invalid chat completion JSON response")
        val choicesElement = root.get("choices")
        if (choicesElement == null || !choicesElement.isJsonArray || choicesElement.asJsonArray.size() == 0) {
            throw LlmException("Invalid chat completion response: missing 'choices'")
        }
        val firstChoice = choicesElement.asJsonArray[0]
        if (!firstChoice.isJsonObject) {
            throw LlmException("Invalid chat completion response: invalid choice entry")
        }
        val messageElement = firstChoice.asJsonObject.get("message")
        if (messageElement == null || !messageElement.isJsonObject) {
            throw LlmException("Invalid chat completion response: missing 'message'")
        }
        // Strictly read `content` only; never fall back to `reasoning_content`.
        return readStringField(messageElement.asJsonObject, "content") ?: ""
    }

    private fun parseJsonObject(json: String, errorPrefix: String): JsonObject {
        val parsed = try {
            JsonParser.parseString(json)
        } catch (e: JsonParseException) {
            throw LlmException("$errorPrefix: ${e.message}", e)
        }
        if (!parsed.isJsonObject) {
            throw LlmException("$errorPrefix: expected JSON object")
        }
        return parsed.asJsonObject
    }

    private fun readStringField(obj: JsonObject, fieldName: String): String? {
        val element = obj.get(fieldName) ?: return null
        if (!element.isJsonPrimitive) {
            return null
        }
        val primitive = element.asJsonPrimitive
        return if (primitive.isString) primitive.asString else null
    }

    private fun buildHttpStatusException(statusCode: Int, body: String): LlmException {
        val detail = extractErrorMessage(body)
        val message = if (detail.isNullOrBlank()) {
            "HTTP $statusCode"
        } else {
            "HTTP $statusCode: $detail"
        }
        return LlmException(message)
    }

    private fun extractErrorMessage(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        val parsed = try {
            JsonParser.parseString(trimmed)
        } catch (_: JsonParseException) {
            null
        }
        if (parsed != null && parsed.isJsonObject) {
            val extracted = extractErrorMessageFromJson(parsed.asJsonObject)
            if (!extracted.isNullOrBlank()) {
                return extracted
            }
        }
        return if (trimmed.length > MAX_RAW_ERROR_LENGTH) {
            trimmed.substring(0, MAX_RAW_ERROR_LENGTH) + "..."
        } else {
            trimmed
        }
    }

    private fun extractErrorMessageFromJson(root: JsonObject): String? {
        val errorElement = root.get("error")
        if (errorElement != null && !errorElement.isJsonNull) {
            if (errorElement.isJsonObject) {
                val nestedMessage = readStringField(errorElement.asJsonObject, "message")
                if (!nestedMessage.isNullOrBlank()) {
                    return nestedMessage
                }
            } else if (errorElement.isJsonPrimitive && errorElement.asJsonPrimitive.isString) {
                val primitiveMessage = errorElement.asJsonPrimitive.asString
                if (primitiveMessage.isNotBlank()) {
                    return primitiveMessage
                }
            }
        }
        return readStringField(root, "message")
    }

    private fun readStreamAsStringSafely(inputStream: InputStream): String {
        return try {
            inputStream.use { stream ->
                String(stream.readAllBytes(), StandardCharsets.UTF_8)
            }
        } catch (_: IOException) {
            ""
        }
    }

    private fun closeQuietly(inputStream: InputStream) {
        try {
            inputStream.close()
        } catch (_: IOException) {
            // Ignore close errors during cancellation cleanup.
        }
    }
}
