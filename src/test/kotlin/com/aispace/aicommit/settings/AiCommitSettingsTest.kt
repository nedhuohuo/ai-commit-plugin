package com.aispace.aicommit.settings

import com.aispace.aicommit.model.ModelProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiCommitSettingsTest {

    @Test
    fun `default state matches confirmed defaults`() {
        val settings = AiCommitSettings()
        val state = settings.state

        assertTrue(state.profiles.isEmpty())
        assertNull(state.activeProfileId)
        assertEquals(AiCommitSettings.DEFAULT_SYSTEM_PROMPT, state.systemPrompt)
        assertTrue(state.streamEnabled)
        assertEquals(60, state.timeoutSeconds)
        assertEquals(24000, state.maxDiffChars)
        assertNull(settings.getActiveProfile())
    }

    @Test
    fun `default system prompt includes conventional commit example and output constraints`() {
        val prompt = AiCommitSettings.DEFAULT_SYSTEM_PROMPT

        assertTrue(prompt.contains("feat(asr): 支持关闭语音识别时接收完成回调"))
        assertTrue(prompt.contains("- 将关闭完成回调传递给当前识别会话"))
        assertTrue(prompt.contains("- 无活动会话时在主线程通知关闭完成"))
        assertTrue(prompt.contains("Markdown"))
    }

    @Test
    fun `getActiveProfile returns matching profile by activeProfileId`() {
        val settings = AiCommitSettings()
        val first = ModelProfile(id = "profile-1", name = "DeepSeek", baseUrl = "https://api.deepseek.com/v1", model = "deepseek-chat")
        val second = ModelProfile(id = "profile-2", name = "Ollama", baseUrl = "http://localhost:11434/v1", model = "qwen2.5-coder")
        settings.loadState(
            AiCommitSettings.State(
                profiles = mutableListOf(first, second),
                activeProfileId = "profile-2",
            ),
        )

        assertEquals(second, settings.getActiveProfile())
    }

    @Test
    fun `getActiveProfile returns null when activeProfileId is null even if profiles exist`() {
        val settings = AiCommitSettings()
        val profile = ModelProfile(id = "profile-1", name = "OpenAI", model = "gpt-4o-mini")
        settings.loadState(
            AiCommitSettings.State(
                profiles = mutableListOf(profile),
                activeProfileId = null,
            ),
        )

        assertNull(settings.getActiveProfile())
    }

    @Test
    fun `getActiveProfile returns null instead of falling back when activeProfileId does not match`() {
        val settings = AiCommitSettings()
        val profile = ModelProfile(id = "profile-1", name = "OpenAI", model = "gpt-4o-mini")
        settings.loadState(
            AiCommitSettings.State(
                profiles = mutableListOf(profile),
                activeProfileId = "missing-id",
            ),
        )

        assertNull(settings.getActiveProfile())
    }

    @Test
    fun `loadState replaces persisted settings`() {
        val settings = AiCommitSettings()
        val customState = AiCommitSettings.State(
            profiles = mutableListOf(ModelProfile(id = "p1", name = "Local", baseUrl = "http://127.0.0.1:11434/v1", model = "llama3")),
            activeProfileId = "p1",
            systemPrompt = "custom prompt",
            streamEnabled = false,
            timeoutSeconds = 120,
            maxDiffChars = 16000,
        )

        settings.loadState(customState)

        assertEquals(customState, settings.state)
        assertEquals("p1", settings.getActiveProfile()?.id)
    }

    @Test
    fun `model profile defaults use OpenAI v1 base URL and non-blank generated id`() {
        val profile = ModelProfile()

        assertTrue(profile.id.isNotBlank())
        assertEquals("", profile.name)
        assertEquals("https://api.openai.com/v1", profile.baseUrl)
        assertEquals("", profile.model)
    }
}
