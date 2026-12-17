package com.aispace.aicommit.llm

/**
 * Stateless entry point for sanitizing a complete LLM commit message response.
 */
object OutputSanitizer {

    /**
     * Strips `<think>...</think>` blocks (including unclosed trailing `<think>`),
     * removes an outer Markdown code fence if present, and trims surrounding whitespace.
     */
    fun sanitizeFinal(raw: String): String {
        val sanitizer = StreamingOutputSanitizer()
        sanitizer.append(raw)
        return sanitizer.finish()
    }
}

/**
 * Stateful sanitizer for incremental SSE output.
 *
 * Suppresses `<think>...</think>` content (even when tags are split across chunks or left unclosed),
 * strips an outer Markdown code fence wrapping the message, and avoids flashing leading blank lines.
 */
class StreamingOutputSanitizer {

    private var inThinkBlock: Boolean = false
    private val pendingTag = StringBuilder()
    private val visibleBuffer = StringBuilder()

    /**
     * Appends the next raw content delta and returns the cumulative sanitized text safe to display.
     */
    fun append(delta: String): String {
        for (i in 0 until delta.length) {
            processChar(delta[i])
        }
        return formatVisible(isFinal = false)
    }

    /**
     * Finalizes sanitization at end-of-stream, flushing any partial non-tag prefix and trimming outer whitespace.
     */
    fun finish(): String {
        if (!inThinkBlock && pendingTag.isNotEmpty()) {
            visibleBuffer.append(pendingTag)
            pendingTag.setLength(0)
        }
        return formatVisible(isFinal = true)
    }

    private fun processChar(ch: Char) {
        val targetTag = if (inThinkBlock) CLOSE_THINK_TAG else OPEN_THINK_TAG

        if (pendingTag.isEmpty()) {
            if (ch == targetTag[0]) {
                pendingTag.append(ch)
            } else if (!inThinkBlock) {
                visibleBuffer.append(ch)
            }
            return
        }

        pendingTag.append(ch)
        if (pendingTag.length == targetTag.length && targetTag.contentEquals(pendingTag)) {
            pendingTag.setLength(0)
            inThinkBlock = !inThinkBlock
            return
        }

        if (isPrefixOf(pendingTag, targetTag)) {
            return
        }

        // Shift mismatched leading characters out until the remaining suffix is a valid prefix of targetTag.
        while (pendingTag.isNotEmpty() && !isPrefixOf(pendingTag, targetTag)) {
            val dropped = pendingTag[0]
            pendingTag.deleteCharAt(0)
            if (!inThinkBlock) {
                visibleBuffer.append(dropped)
            }
        }
    }

    private fun isPrefixOf(candidate: CharSequence, target: String): Boolean {
        if (candidate.length > target.length) {
            return false
        }
        for (i in 0 until candidate.length) {
            if (candidate[i] != target[i]) {
                return false
            }
        }
        return true
    }

    private fun formatVisible(isFinal: Boolean): String {
        val trimmedStart = visibleBuffer.toString().trimStart()
        if (trimmedStart.isEmpty()) {
            return ""
        }

        // While streaming, hold back 1-2 leading backticks so an opening ``` fence never flashes.
        if (!isFinal && (trimmedStart == "`" || trimmedStart == "``")) {
            return ""
        }

        if (trimmedStart.startsWith(FENCE_MARKER)) {
            val newlineIdx = trimmedStart.indexOf('\n')
            if (newlineIdx < 0) {
                return if (isFinal) trimmedStart.trim() else ""
            }
            val fenceHeader = trimmedStart.substring(FENCE_MARKER.length, newlineIdx).trim()
            if (!fenceHeader.contains('`')) {
                val body = trimmedStart.substring(newlineIdx + 1)
                return stripTrailingFence(body, isFinal)
            }
        }

        return if (isFinal) trimmedStart.trim() else trimmedStart
    }

    private fun stripTrailingFence(body: String, isFinal: Boolean): String {
        val trimmedEnd = body.trimEnd()
        val lastNewlineInTrimmed = trimmedEnd.lastIndexOf('\n')
        val lastLineInTrimmed = if (lastNewlineInTrimmed >= 0) {
            trimmedEnd.substring(lastNewlineInTrimmed + 1)
        } else {
            trimmedEnd
        }

        if (lastLineInTrimmed.trim() == FENCE_MARKER) {
            val withoutClosing = if (lastNewlineInTrimmed >= 0) {
                trimmedEnd.substring(0, lastNewlineInTrimmed)
            } else {
                ""
            }
            return if (isFinal) withoutClosing.trim() else withoutClosing.trimStart().trimEnd('\r')
        }

        if (!isFinal) {
            val lastNewline = body.lastIndexOf('\n')
            val currentLine = if (lastNewline >= 0) body.substring(lastNewline + 1) else body
            val trimmedCurrentLine = currentLine.trim()
            if (trimmedCurrentLine == "`" || trimmedCurrentLine == "``") {
                val withoutPartial = if (lastNewline >= 0) body.substring(0, lastNewline) else ""
                return withoutPartial.trimStart().trimEnd('\r')
            }
            return body.trimStart()
        }

        return body.trim()
    }

    companion object {
        private const val OPEN_THINK_TAG = "<think>"
        private const val CLOSE_THINK_TAG = "</think>"
        private const val FENCE_MARKER = "```"
    }
}
