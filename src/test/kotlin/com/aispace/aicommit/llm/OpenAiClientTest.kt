package com.aispace.aicommit.llm

import com.aispace.aicommit.model.ModelProfile
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class OpenAiClientTest {

    private var server: HttpServer? = null

    @AfterEach
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun normalizeBaseUrlStripsTrailingSlashesWithoutAppendingV1() {
        assertEquals("https://api.openai.com/v1", OpenAiClient.normalizeBaseUrl("  https://api.openai.com/v1/  "))
        assertEquals("https://api.openai.com", OpenAiClient.normalizeBaseUrl("https://api.openai.com///"))
        assertEquals("http://localhost:11434/v1", OpenAiClient.normalizeBaseUrl("http://localhost:11434/v1/"))
    }

    @Test
    fun normalizeBaseUrlRejectsInvalidValues() {
        assertThrows(LlmException::class.java) { OpenAiClient.normalizeBaseUrl("") }
        assertThrows(LlmException::class.java) { OpenAiClient.normalizeBaseUrl("   ") }
        assertThrows(LlmException::class.java) { OpenAiClient.normalizeBaseUrl("api.openai.com/v1") }
        assertThrows(LlmException::class.java) { OpenAiClient.normalizeBaseUrl("ftp://api.openai.com/v1") }
        assertThrows(LlmException::class.java) { OpenAiClient.normalizeBaseUrl("https://") }
    }

    @Test
    fun fetchModelsWithApiKeyReturnsSortedDistinctModelIds() {
        val capturedAuth = AtomicReference<String?>()
        val capturedPath = AtomicReference<String?>()

        val baseUrl = startServer { exchange ->
            capturedAuth.set(exchange.requestHeaders.getFirst("Authorization"))
            capturedPath.set(exchange.requestURI.path)
            val json = """
                {
                  "data": [
                    {"id": "gpt-4o-mini"},
                    {"id": "deepseek-chat"},
                    {"id": "gpt-4o-mini"},
                    {"id": "   "},
                    {"id": "claude-3-5-sonnet"}
                  ]
                }
            """.trimIndent()
            sendResponse(exchange, 200, "application/json", json)
        }

        val models = OpenAiClient.fetchModels("$baseUrl/v1/", "sk-test-123", 10)

        assertEquals("/v1/models", capturedPath.get())
        assertEquals("Bearer sk-test-123", capturedAuth.get())
        assertEquals(listOf("claude-3-5-sonnet", "deepseek-chat", "gpt-4o-mini"), models)
    }

    @Test
    fun fetchModelsWithoutApiKeyOmitsAuthorizationHeader() {
        val capturedAuth = AtomicReference<String?>("UNSET")

        val baseUrl = startServer { exchange ->
            capturedAuth.set(exchange.requestHeaders.getFirst("Authorization"))
            sendResponse(exchange, 200, "application/json", """{"data":[{"id":"qwen2.5-coder:7b"}]}""")
        }

        val models = OpenAiClient.fetchModels("$baseUrl/v1", "   ", 10)

        assertNull(capturedAuth.get())
        assertEquals(listOf("qwen2.5-coder:7b"), models)
    }

    @Test
    fun fetchModelsThrowsLlmExceptionWithStatusAndErrorDetail() {
        val baseUrl = startServer { exchange ->
            sendResponse(
                exchange,
                401,
                "application/json",
                """{"error":{"message":"Incorrect API key provided"}}"""
            )
        }

        val ex = assertThrows(LlmException::class.java) {
            OpenAiClient.fetchModels("$baseUrl/v1", "bad-key", 10)
        }

        assertTrue(ex.message!!.contains("401"))
        assertTrue(ex.message!!.contains("Incorrect API key provided"))
    }

    @Test
    fun fetchModelsThrowsLlmExceptionOnInvalidJson() {
        val baseUrl = startServer { exchange ->
            sendResponse(exchange, 200, "application/json", "not-json")
        }

        assertThrows(LlmException::class.java) {
            OpenAiClient.fetchModels("$baseUrl/v1", null, 10)
        }
    }

    @Test
    fun generateCommitMessageNonStreamingIgnoresReasoningAndSanitizesContent() {
        val capturedBody = AtomicReference<String>()
        val capturedAuth = AtomicReference<String?>()
        val capturedPath = AtomicReference<String?>()

        val baseUrl = startServer { exchange ->
            capturedPath.set(exchange.requestURI.path)
            capturedAuth.set(exchange.requestHeaders.getFirst("Authorization"))
            capturedBody.set(String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8))

            val responseJson = """
                {
                  "choices": [
                    {
                      "message": {
                        "role": "assistant",
                        "reasoning_content": "这是思考内容，不应出现在结果里",
                        "content": "<think>内部思考</think>\n```markdown\nfeat(llm): 支持非流式提交生成\n\n- 解析标准 OpenAI 响应\n```"
                      }
                    }
                  ]
                }
            """.trimIndent()
            sendResponse(exchange, 200, "application/json", responseJson)
        }

        val profile = ModelProfile(id = "p1", name = "Test", baseUrl = "$baseUrl/v1/", model = "deepseek-reasoner")
        val partials = mutableListOf<String>()

        val result = OpenAiClient.generateCommitMessage(
            profile = profile,
            apiKey = "sk-live",
            systemPrompt = "SYS_PROMPT",
            userPrompt = "USER_DIFF",
            streamEnabled = false,
            timeoutSeconds = 10,
            isCancelled = { false },
            onPartialContent = { partials.add(it) }
        )

        assertEquals("/v1/chat/completions", capturedPath.get())
        assertEquals("Bearer sk-live", capturedAuth.get())

        val sentJson = JsonParser.parseString(capturedBody.get()).asJsonObject
        assertEquals("deepseek-reasoner", sentJson.get("model").asString)
        assertFalse(sentJson.get("stream").asBoolean)
        val messages = sentJson.getAsJsonArray("messages")
        assertEquals(2, messages.size())
        assertEquals("system", messages[0].asJsonObject.get("role").asString)
        assertEquals("SYS_PROMPT", messages[0].asJsonObject.get("content").asString)
        assertEquals("user", messages[1].asJsonObject.get("role").asString)
        assertEquals("USER_DIFF", messages[1].asJsonObject.get("content").asString)

        val expected = "feat(llm): 支持非流式提交生成\n\n- 解析标准 OpenAI 响应"
        assertEquals(expected, result)
        assertEquals(listOf(expected), partials)
    }

    @Test
    fun generateCommitMessageNonStreamingDoesNotFallbackToReasoningContent() {
        val baseUrl = startServer { exchange ->
            val responseJson = """
                {
                  "choices": [
                    {
                      "message": {
                        "role": "assistant",
                        "reasoning_content": "只有思考没有正文",
                        "content": ""
                      }
                    }
                  ]
                }
            """.trimIndent()
            sendResponse(exchange, 200, "application/json", responseJson)
        }

        val profile = ModelProfile(id = "p1", name = "Test", baseUrl = "$baseUrl/v1", model = "deepseek-r1")

        assertThrows(LlmException::class.java) {
            OpenAiClient.generateCommitMessage(
                profile = profile,
                apiKey = null,
                systemPrompt = "sys",
                userPrompt = "user",
                streamEnabled = false,
                timeoutSeconds = 10,
                isCancelled = { false },
                onPartialContent = {}
            )
        }
    }

    @Test
    fun generateCommitMessageStreamingParsesSseIgnoresReasoningAndStripsThinkAndFence() {
        val baseUrl = startServer { exchange ->
            exchange.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                val events = listOf(
                    ": keep-alive\n\n",
                    """data: {"choices":[{"delta":{"reasoning_content":"深度思考过程"}}]}""" + "\n\n",
                    """data: {"choices":[{"delta":{"content":"<thi"}}]}""" + "\n\n",
                    """data: {"choices":[{"delta":{"content":"nk>隐藏的思考</thi"}}]}""" + "\n\n",
                    """data: {"choices":[{"delta":{"content":"nk>\n```text\n"}}]}""" + "\n\n",
                    """data: {"choices":[{"delta":{"content":"fix(sse): "}}]}""" + "\n\n",
                    """data: {"choices":[{"delta":{"content":"修复流式"}}]}""" + "\n\n",
                    """data: {"choices":[{"delta":{"content":"输出清洗\n```"}}]}""" + "\n\n",
                    "data: [DONE]\n\n"
                )
                for (event in events) {
                    out.write(event.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            }
        }

        val profile = ModelProfile(id = "p1", name = "Local", baseUrl = "$baseUrl/v1", model = "qwen3")
        val partials = mutableListOf<String>()

        val result = OpenAiClient.generateCommitMessage(
            profile = profile,
            apiKey = null,
            systemPrompt = "sys",
            userPrompt = "user",
            streamEnabled = true,
            timeoutSeconds = 10,
            isCancelled = { false },
            onPartialContent = { partials.add(it) }
        )

        assertEquals("fix(sse): 修复流式输出清洗", result)
        assertTrue(partials.isNotEmpty())
        assertEquals("fix(sse): 修复流式输出清洗", partials.last())
        for (partial in partials) {
            assertFalse(partial.contains("深度思考过程"))
            assertFalse(partial.contains("隐藏的思考"))
            assertFalse(partial.contains("```"))
        }
    }

    @Test
    fun generateCommitMessageStreamingCancelsMidStreamPromptly() {
        val releaseServerLatch = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)

        val baseUrl = startServer { exchange ->
            exchange.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.use { out ->
                    val firstChunk = """data: {"choices":[{"delta":{"content":"feat(ui): 首块输出"}}]}""" + "\n\n"
                    out.write(firstChunk.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    // Keep stream open until test ends so cancellation must unblock readLine().
                    releaseServerLatch.await(10, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
                // Expected when client closes connection on cancel.
            }
        }

        val profile = ModelProfile(id = "p1", name = "Test", baseUrl = "$baseUrl/v1", model = "gpt-4o")
        val receivedPartials = mutableListOf<String>()

        try {
            assertThrows(LlmCancelledException::class.java) {
                OpenAiClient.generateCommitMessage(
                    profile = profile,
                    apiKey = "sk-test",
                    systemPrompt = "sys",
                    userPrompt = "user",
                    streamEnabled = true,
                    timeoutSeconds = 10,
                    isCancelled = { cancelled.get() },
                    onPartialContent = { text ->
                        receivedPartials.add(text)
                        cancelled.set(true)
                    }
                )
            }
            assertEquals(listOf("feat(ui): 首块输出"), receivedPartials)
        } finally {
            releaseServerLatch.countDown()
        }
    }

    @Test
    fun generateCommitMessageThrowsImmediatelyWhenPreCancelled() {
        val hitCount = AtomicInteger(0)
        val baseUrl = startServer { exchange ->
            hitCount.incrementAndGet()
            sendResponse(exchange, 200, "application/json", "{}")
        }

        val profile = ModelProfile(id = "p1", name = "Test", baseUrl = "$baseUrl/v1", model = "gpt-4o")

        assertThrows(LlmCancelledException::class.java) {
            OpenAiClient.generateCommitMessage(
                profile = profile,
                apiKey = "sk-test",
                systemPrompt = "sys",
                userPrompt = "user",
                streamEnabled = true,
                timeoutSeconds = 10,
                isCancelled = { true },
                onPartialContent = {}
            )
        }
        assertEquals(0, hitCount.get())
    }

    @Test
    fun generateCommitMessageThrowsLlmExceptionOnNon2xxStatus() {
        val baseUrl = startServer { exchange ->
            sendResponse(
                exchange,
                429,
                "application/json",
                """{"error":{"message":"Rate limit exceeded"}}"""
            )
        }

        val profile = ModelProfile(id = "p1", name = "Test", baseUrl = "$baseUrl/v1", model = "gpt-4o")

        val ex = assertThrows(LlmException::class.java) {
            OpenAiClient.generateCommitMessage(
                profile = profile,
                apiKey = "sk-test",
                systemPrompt = "sys",
                userPrompt = "user",
                streamEnabled = true,
                timeoutSeconds = 10,
                isCancelled = { false },
                onPartialContent = {}
            )
        }

        assertTrue(ex.message!!.contains("429"))
        assertTrue(ex.message!!.contains("Rate limit exceeded"))
    }

    private fun startServer(handler: (HttpExchange) -> Unit): String {
        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.executor = Executors.newCachedThreadPool()
        httpServer.createContext("/") { exchange -> handler(exchange) }
        httpServer.start()
        server = httpServer
        return "http://127.0.0.1:${httpServer.address.port}"
    }

    private fun sendResponse(exchange: HttpExchange, statusCode: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "$contentType; charset=utf-8")
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { out ->
            out.write(bytes)
        }
    }
}
