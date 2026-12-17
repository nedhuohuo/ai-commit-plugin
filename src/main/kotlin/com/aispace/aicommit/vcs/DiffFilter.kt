package com.aispace.aicommit.vcs

import com.intellij.openapi.vfs.VirtualFile

/**
 * Classifies binary and lock/generated files whose diff bodies should be omitted while keeping
 * their file summaries, and truncates assembled diffs cleanly at line boundaries.
 */
object DiffFilter {
    const val REASON_BINARY: String = "binary"
    const val REASON_LOCK_OR_GENERATED: String = "lock/generated"
    const val TRUNCATION_NOTICE: String =
        "\n... [Diff truncated: omitted remaining changes due to maxDiffChars limit]"

    private const val BINARY_SAMPLE_LIMIT: Int = 8192

    private val LOCK_FILE_NAMES: Set<String> = setOf(
        "gradle.lockfile",
        "package-lock.json",
        "yarn.lock",
        "pnpm-lock.yaml",
        "cargo.lock",
        "podfile.lock",
        "composer.lock",
        "poetry.lock",
        "gemfile.lock",
        "flake.lock",
        "packages.lock.json",
        "uv.lock",
    )

    private val GENERATED_SUFFIXES: List<String> = listOf(
        ".min.js",
        ".min.css",
        ".map",
        ".pb.go",
        ".g.dart",
        ".freezed.dart",
    )

    private val BINARY_EXTENSIONS: Set<String> = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "icns", "tiff", "tif", "psd",
        "pdf", "zip", "jar", "aar", "war", "ear", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
        "class", "dex", "so", "dylib", "dll", "exe", "bin", "o", "a", "obj", "lib", "pyc", "pyo", "wasm",
        "ttf", "otf", "woff", "woff2", "eot",
        "mp3", "mp4", "wav", "ogg", "flac", "avi", "mov", "mkv", "webm",
        "sqlite", "db", "keystore", "jks", "p12", "pfx",
        "apk", "aab", "ipa", "dmg", "hprof", "parquet",
    )

    /**
     * Returns a short skip reason when the diff body should be omitted, or null when the file
     * should be included in the textual diff.
     */
    fun findSkipReason(
        path: String,
        virtualFile: VirtualFile? = null,
        content: String? = null,
    ): String? {
        if (isLockOrGeneratedFile(path)) return REASON_LOCK_OR_GENERATED
        if (isBinaryExtension(path)) return REASON_BINARY
        if (virtualFile != null && virtualFile.fileType.isBinary) return REASON_BINARY
        if (content != null && containsNulChar(content)) return REASON_BINARY
        return null
    }

    fun isLockOrGeneratedFile(path: String): Boolean {
        val fileName = extractFileName(path).lowercase()
        if (fileName in LOCK_FILE_NAMES) return true
        return GENERATED_SUFFIXES.any { fileName.endsWith(it) }
    }

    fun isBinaryExtension(path: String): Boolean {
        val fileName = extractFileName(path)
        val dotIndex = fileName.lastIndexOf('.')
        if (dotIndex <= 0 || dotIndex == fileName.lastIndex) return false
        return fileName.substring(dotIndex + 1).lowercase() in BINARY_EXTENSIONS
    }

    fun isBinaryBytes(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, BINARY_SAMPLE_LIMIT)
        for (i in 0 until limit) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    fun containsNulChar(content: String): Boolean {
        val limit = minOf(content.length, BINARY_SAMPLE_LIMIT)
        for (i in 0 until limit) {
            if (content[i] == '\u0000') return true
        }
        return false
    }

    /**
     * Truncates [diff] to at most [maxChars] characters at a line boundary when possible and
     * appends [TRUNCATION_NOTICE]. Returns the untouched diff with `false` when within limit.
     */
    fun truncateDiff(diff: String, maxChars: Int): Pair<String, Boolean> {
        if (maxChars <= 0) {
            return if (diff.isEmpty()) "" to false else TRUNCATION_NOTICE.trimStart() to true
        }
        if (diff.length <= maxChars) return diff to false

        val cutIndex = findLineBoundary(diff, maxChars)
        return diff.substring(0, cutIndex) + TRUNCATION_NOTICE to true
    }

    private fun findLineBoundary(text: String, maxChars: Int): Int {
        // When the character at maxChars is a newline, [0, maxChars) already ends a full line.
        if (text[maxChars] == '\n') return maxChars
        val lastNewline = text.lastIndexOf('\n', maxChars - 1)
        return if (lastNewline > 0) lastNewline else maxChars
    }

    private fun extractFileName(path: String): String {
        val normalized = path.replace('\\', '/')
        val slashIndex = normalized.lastIndexOf('/')
        return if (slashIndex >= 0) normalized.substring(slashIndex + 1) else normalized
    }
}
