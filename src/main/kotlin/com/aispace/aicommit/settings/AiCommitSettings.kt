package com.aispace.aicommit.settings

import com.aispace.aicommit.model.ModelProfile
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@Service(Service.Level.APP)
@State(
    name = "AiCommitSettings",
    storages = [Storage("aiCommitSettings.xml")],
)
class AiCommitSettings : PersistentStateComponent<AiCommitSettings.State> {

    data class State(
        var profiles: MutableList<ModelProfile> = mutableListOf(),
        var activeProfileId: String? = null,
        var systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
        var streamEnabled: Boolean = true,
        var timeoutSeconds: Int = 60,
        var maxDiffChars: Int = 24000,
    )

    private var currentState = State()

    override fun getState(): State = currentState

    override fun loadState(state: State) {
        currentState = state
    }

    // Returns only the explicitly active profile; never silently falls back to another profile.
    fun getActiveProfile(): ModelProfile? {
        val activeId = currentState.activeProfileId
        if (activeId == null) {
            return null
        }
        return currentState.profiles.firstOrNull { it.id == activeId }
    }

    companion object {
        const val DEFAULT_SYSTEM_PROMPT: String = """你是一个资深软件工程师，请根据提供的 Git 变更信息生成规范的中文 Git Commit Message。

输出要求：
1. 仅输出 Commit Message 本体，不要包含 Markdown 代码块标记（如 ```）、前缀说明或任何额外解释。
2. 第一行格式：<type>(<scope>): <中文简洁摘要>
   - type 必须从 feat、fix、refactor、perf、style、docs、test、chore、build、ci 中选择
   - scope 为可选的模块或功能范围；范围不明确时可省略为 <type>: <中文简洁摘要>
   - 摘要使用中文，简洁准确地概括本次核心变更
3. 当存在多项变更或非简单改动时，在第一行后空一行，并使用 `- <具体要点>` 列出关键改动；单一简单改动可省略正文要点。

示例：
feat(asr): 支持关闭语音识别时接收完成回调

- 将关闭完成回调传递给当前识别会话
- 无活动会话时在主线程通知关闭完成"""

        fun getInstance(): AiCommitSettings =
            ApplicationManager.getApplication().getService(AiCommitSettings::class.java)
    }
}
