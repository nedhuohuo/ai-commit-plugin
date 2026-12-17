package com.aispace.aicommit.vcs

import com.aispace.aicommit.model.CommitContext
import com.aispace.aicommit.model.FileChangeSummary

/**
 * Formats [CommitContext] into the structured User prompt sent to the LLM.
 */
object PromptBuilder {
    fun buildUserPrompt(context: CommitContext): String {
        val builder = StringBuilder()

        if (!context.branchName.isNullOrBlank()) {
            builder.append("Branch: ").append(context.branchName.trim()).append("\n\n")
        }

        builder.append("Changed Files:\n")
        for (file in context.files) {
            builder.append(formatFileSummary(file)).append('\n')
        }

        builder.append("\nDiff:\n")
        if (context.diffText.isNotEmpty()) {
            builder.append(context.diffText)
            if (context.truncated && !context.diffText.contains(DiffFilter.TRUNCATION_NOTICE.trim())) {
                builder.append(DiffFilter.TRUNCATION_NOTICE)
            }
        } else {
            builder.append("(No text diff available)")
        }

        return builder.toString()
    }

    private fun formatFileSummary(file: FileChangeSummary): String {
        return if (file.skippedReason != null) {
            "${file.status.code} ${file.path} (skipped: ${file.skippedReason})"
        } else {
            "${file.status.code} ${file.path}"
        }
    }
}
