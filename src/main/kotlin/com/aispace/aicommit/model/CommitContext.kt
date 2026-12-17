package com.aispace.aicommit.model

enum class FileChangeStatus(val code: String) {
    ADDED("A"),
    MODIFIED("M"),
    DELETED("D"),
    RENAMED("R"),
}

data class FileChangeSummary(
    val path: String,
    val status: FileChangeStatus,
    val skippedReason: String? = null,
)

data class CommitContext(
    val branchName: String?,
    val files: List<FileChangeSummary>,
    val diffText: String,
    val truncated: Boolean,
)
