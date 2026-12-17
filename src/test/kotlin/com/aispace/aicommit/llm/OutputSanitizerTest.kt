package com.aispace.aicommit.llm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class OutputSanitizerTest {

    @Test
    fun preservesNormalCommitMessageVerbatim() {
        val raw = "feat(asr): 支持关闭语音识别时接收完成回调\n\n- 将关闭完成回调传递给当前识别会话\n- 修复 `a < b` 边界判断"
        assertEquals(raw, OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun stripsSingleChunkThinkBlock() {
        val raw = "<think>分析一下 diff，这里涉及认证逻辑。</think>\n\nfix(auth): 修复令牌刷新竞态"
        assertEquals("fix(auth): 修复令牌刷新竞态", OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun stripsThinkBlockSplitAcrossChunksWithoutFlashingThinkingText() {
        val sanitizer = StreamingOutputSanitizer()
        val chunks = listOf(
            "<th",
            "ink>内部推理",
            "步骤一\n步骤二</t",
            "hin",
            "k>\n\n",
            "feat(llm): ",
            "支持流式解析"
        )

        val emissions = mutableListOf<String>()
        for (chunk in chunks) {
            val visible = sanitizer.append(chunk)
            assertFalse(visible.contains("内部推理"), "Thinking text must never appear while streaming: $visible")
            assertFalse(visible.contains("<think"), "Opening think tag must never appear: $visible")
            emissions.add(visible)
        }

        assertEquals("", emissions[0])
        assertEquals("", emissions[1])
        assertEquals("", emissions[2])
        assertEquals("", emissions[3])
        assertEquals("", emissions[4])
        assertEquals("feat(llm): ", emissions[5])
        assertEquals("feat(llm): 支持流式解析", emissions[6])
        assertEquals("feat(llm): 支持流式解析", sanitizer.finish())
    }

    @Test
    fun suppressesUnclosedThinkBlockDuringStreamingAndFinish() {
        val sanitizer = StreamingOutputSanitizer()
        assertEquals("", sanitizer.append("<think>还在思考中..."))
        assertEquals("", sanitizer.append("继续思考"))
        assertEquals("", sanitizer.finish())
    }

    @Test
    fun stripsMultipleThinkBlocks() {
        val raw = "<think>first</think>feat(core): 标题<think>second</think>\n\n- 要点"
        assertEquals("feat(core): 标题\n\n- 要点", OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun preservesNonThinkAngleBracketsAtEndOfStream() {
        val sanitizer = StreamingOutputSanitizer()
        assertEquals("fix(math): handle a ", sanitizer.append("fix(math): handle a <th"))
        assertEquals("fix(math): handle a <th", sanitizer.finish())
    }

    @Test
    fun handlesDoubleAngleBracketBeforeThinkTag() {
        val raw = "<<think>hidden</think>ok"
        assertEquals("<ok", OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun stripsPlainOuterMarkdownCodeFence() {
        val raw = "```\nfeat(ui): 优化设置面板布局\n\n- 调整间距\n```"
        assertEquals("feat(ui): 优化设置面板布局\n\n- 调整间距", OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun stripsLanguageTaggedOuterMarkdownCodeFence() {
        val markdownRaw = "```markdown\nfix(vcs): 仅收集已勾选变更\n```"
        assertEquals("fix(vcs): 仅收集已勾选变更", OutputSanitizer.sanitizeFinal(markdownRaw))

        val textCrlfRaw = "```text\r\nchore(build): 升级 Gradle\r\n```\r\n"
        assertEquals("chore(build): 升级 Gradle", OutputSanitizer.sanitizeFinal(textCrlfRaw))
    }

    @Test
    fun stripsOuterCodeFenceWhileStreamingWithoutFlashingFence() {
        val sanitizer = StreamingOutputSanitizer()
        val chunks = listOf("`", "``", "markdown", "\n", "feat(vcs): ", "新增过滤\n", "`", "``\n")

        for (chunk in chunks) {
            val visible = sanitizer.append(chunk)
            assertFalse(visible.contains("```"), "Code fence marker must not flash during streaming: $visible")
        }

        assertEquals("feat(vcs): 新增过滤", sanitizer.finish())
    }

    @Test
    fun stripsCombinedThinkBlockAndOuterCodeFence() {
        val raw = "<think>参考代码:\n```kotlin\nval x = 1\n```\n</think>\n\n```markdown\nrefactor(llm): 抽离 SSE 解析\n\n- 清理思考标签\n```\n"
        assertEquals("refactor(llm): 抽离 SSE 解析\n\n- 清理思考标签", OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun preservesInternalCodeFenceWhenNoOuterFencePresent() {
        val raw = "docs(readme): 添加示例\n\n```kotlin\nval x = 1\n```"
        assertEquals(raw, OutputSanitizer.sanitizeFinal(raw))
    }

    @Test
    fun trimsLeadingBlankLinesWhileStreamingAndTrailingOnFinish() {
        val sanitizer = StreamingOutputSanitizer()
        assertEquals("", sanitizer.append("\n\n   "))
        assertEquals("feat: 第一行\n", sanitizer.append("feat: 第一行\n"))
        assertEquals("feat: 第一行", sanitizer.finish())
    }
}
