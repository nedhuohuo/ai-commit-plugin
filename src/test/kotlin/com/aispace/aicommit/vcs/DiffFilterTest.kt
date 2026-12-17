package com.aispace.aicommit.vcs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiffFilterTest {

    @Test
    fun `detects binary files by extension case-insensitively`() {
        val binaryPaths = listOf(
            "assets/logo.png",
            "assets/BANNER.JPG",
            "app/release/app.apk",
            "libs/native.so",
            "fonts/inter.woff2",
            "docs/spec.pdf",
            "build/archive.zip",
        )
        for (path in binaryPaths) {
            assertEquals(DiffFilter.REASON_BINARY, DiffFilter.findSkipReason(path), "Expected binary for $path")
        }
    }

    @Test
    fun `detects lockfiles and generated files`() {
        val skippedPaths = listOf(
            "gradle.lockfile",
            "frontend/package-lock.json",
            "yarn.lock",
            "pnpm-lock.yaml",
            "rust/Cargo.lock",
            "ios/Podfile.lock",
            "composer.lock",
            "poetry.lock",
            "web/dist/app.min.js",
            "web/dist/theme.min.css",
            "web/dist/app.js.map",
            "proto/user.pb.go",
            "lib/model.g.dart",
            "lib/state.freezed.dart",
        )
        for (path in skippedPaths) {
            assertEquals(
                DiffFilter.REASON_LOCK_OR_GENERATED,
                DiffFilter.findSkipReason(path),
                "Expected lock/generated for $path",
            )
        }
    }

    @Test
    fun `does not skip normal source and text files`() {
        val textPaths = listOf(
            "src/main/kotlin/App.kt",
            "src/main/resources/icons/aiCommit.svg",
            "build.gradle.kts",
            "README.md",
            "package.json",
            "Dockerfile",
        )
        for (path in textPaths) {
            assertNull(DiffFilter.findSkipReason(path, content = "plain utf-8 text\n"), "Expected null for $path")
        }
    }

    @Test
    fun `detects binary content by NUL byte or char`() {
        assertTrue(DiffFilter.isBinaryBytes(byteArrayOf(0x41, 0x42, 0x00, 0x43)))
        assertFalse(DiffFilter.isBinaryBytes("hello world\n".toByteArray()))
        assertEquals(
            DiffFilter.REASON_BINARY,
            DiffFilter.findSkipReason("assets/custom.dat", content = "header\u0000payload"),
        )
    }

    @Test
    fun `leaves non-truncated diff untouched`() {
        val diff = "diff --git a/A.kt b/A.kt\n+val x = 1"
        val (resultUnder, truncatedUnder) = DiffFilter.truncateDiff(diff, diff.length + 10)
        assertEquals(diff, resultUnder)
        assertFalse(truncatedUnder)

        val (resultExact, truncatedExact) = DiffFilter.truncateDiff(diff, diff.length)
        assertEquals(diff, resultExact)
        assertFalse(truncatedExact)
    }

    @Test
    fun `truncates diff cleanly at line boundary with omission marker`() {
        val diff = "line1\nline2\nline3\nline4"
        // Limit falls mid-way through "line3" (index 14), so cut should snap back to end of "line2".
        val (result, truncated) = DiffFilter.truncateDiff(diff, 14)

        assertTrue(truncated)
        assertEquals("line1\nline2" + DiffFilter.TRUNCATION_NOTICE, result)
    }

    @Test
    fun `truncates diff cleanly when limit lands directly on newline`() {
        val diff = "line1\nline2\nline3"
        // Index 11 is the '\n' right after "line2".
        val (result, truncated) = DiffFilter.truncateDiff(diff, 11)

        assertTrue(truncated)
        assertEquals("line1\nline2" + DiffFilter.TRUNCATION_NOTICE, result)
    }

    @Test
    fun `truncates single long line without newlines at exact limit`() {
        val diff = "abcdefghij"
        val (result, truncated) = DiffFilter.truncateDiff(diff, 5)

        assertTrue(truncated)
        assertEquals("abcde" + DiffFilter.TRUNCATION_NOTICE, result)
    }
}
