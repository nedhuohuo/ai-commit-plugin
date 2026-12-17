package com.aispace.aicommit.vcs

import com.aispace.aicommit.model.CommitContext
import com.aispace.aicommit.model.FileChangeStatus
import com.aispace.aicommit.model.FileChangeSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PromptBuilderTest {

    @Test
    fun `formats branch, file list with skipped annotations, and diff`() {
        val context = CommitContext(
            branchName = "feat/asr-callback",
            files = listOf(
                FileChangeSummary("src/AsrSession.kt", FileChangeStatus.MODIFIED),
                FileChangeSummary("src/NewFile.kt", FileChangeStatus.ADDED),
                FileChangeSummary("src/Old.kt", FileChangeStatus.DELETED),
                FileChangeSummary("src/A.kt -> src/B.kt", FileChangeStatus.RENAMED),
                FileChangeSummary("assets/icon.png", FileChangeStatus.ADDED, DiffFilter.REASON_BINARY),
                FileChangeSummary("package-lock.json", FileChangeStatus.MODIFIED, DiffFilter.REASON_LOCK_OR_GENERATED),
            ),
            diffText = "diff --git a/src/AsrSession.kt b/src/AsrSession.kt\n+onCloseComplete()",
            truncated = false,
        )

        val prompt = PromptBuilder.buildUserPrompt(context)

        val expected = """
            Branch: feat/asr-callback

            Changed Files:
            M src/AsrSession.kt
            A src/NewFile.kt
            D src/Old.kt
            R src/A.kt -> src/B.kt
            A assets/icon.png (skipped: binary)
            M package-lock.json (skipped: lock/generated)

            Diff:
            diff --git a/src/AsrSession.kt b/src/AsrSession.kt
            +onCloseComplete()
        """.trimIndent()
        assertEquals(expected, prompt)
    }

    @Test
    fun `omits branch section when branchName is null or blank`() {
        val contextWithNull = CommitContext(
            branchName = null,
            files = listOf(FileChangeSummary("README.md", FileChangeStatus.MODIFIED)),
            diffText = "+updated docs",
            truncated = false,
        )
        val promptWithNull = PromptBuilder.buildUserPrompt(contextWithNull)
        assertFalse(promptWithNull.contains("Branch:"))
        assertTrue(promptWithNull.startsWith("Changed Files:\nM README.md\n"))

        val contextWithBlank = contextWithNull.copy(branchName = "   ")
        assertFalse(PromptBuilder.buildUserPrompt(contextWithBlank).contains("Branch:"))
    }

    @Test
    fun `appends truncation notice once when context is truncated`() {
        val alreadyNoticed = CommitContext(
            branchName = "main",
            files = listOf(FileChangeSummary("A.kt", FileChangeStatus.MODIFIED)),
            diffText = "+line1" + DiffFilter.TRUNCATION_NOTICE,
            truncated = true,
        )
        val prompt1 = PromptBuilder.buildUserPrompt(alreadyNoticed)
        val occurrences = prompt1.windowed(DiffFilter.TRUNCATION_NOTICE.trim().length)
            .count { it == DiffFilter.TRUNCATION_NOTICE.trim() }
        assertEquals(1, occurrences)

        val withoutNotice = CommitContext(
            branchName = "main",
            files = listOf(FileChangeSummary("A.kt", FileChangeStatus.MODIFIED)),
            diffText = "+line1",
            truncated = true,
        )
        val prompt2 = PromptBuilder.buildUserPrompt(withoutNotice)
        assertTrue(prompt2.endsWith(DiffFilter.TRUNCATION_NOTICE))
    }

    @Test
    fun `handles empty diff when all checked files were skipped`() {
        val context = CommitContext(
            branchName = "main",
            files = listOf(FileChangeSummary("icons/app.png", FileChangeStatus.ADDED, DiffFilter.REASON_BINARY)),
            diffText = "",
            truncated = false,
        )

        val prompt = PromptBuilder.buildUserPrompt(context)
        assertTrue(prompt.contains("A icons/app.png (skipped: binary)"))
        assertTrue(prompt.endsWith("Diff:\n(No text diff available)"))
    }

    @Test
    fun `formats unversioned text file as unified new-file diff`() {
        val diff = CheckedDiffCollector.formatUnversionedFileDiff("src/Hello.kt", "package demo\nfun hi() = Unit\n")
        val expected = """
            diff --git a/src/Hello.kt b/src/Hello.kt
            new file mode 100644
            --- /dev/null
            +++ b/src/Hello.kt
            @@ -0,0 +1,2 @@
            +package demo
            +fun hi() = Unit
        """.trimIndent()
        assertEquals(expected, diff)
    }
}
