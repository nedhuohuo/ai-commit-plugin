package com.aispace.aicommit.vcs

import com.aispace.aicommit.model.CommitContext
import com.aispace.aicommit.model.FileChangeStatus
import com.aispace.aicommit.model.FileChangeSummary
import com.intellij.diff.util.Side
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.diff.impl.patch.BinaryFilePatch
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder
import com.intellij.openapi.diff.impl.patch.TextFilePatch
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListChange
import com.intellij.openapi.vcs.changes.SimpleContentRevision
import com.intellij.openapi.vcs.ex.PartialLocalLineStatusTracker
import com.intellij.openapi.vcs.impl.LineStatusTrackerManager
import com.intellij.openapi.vcs.ui.Refreshable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.commit.AbstractCommitWorkflowHandler
import git4idea.repo.GitRepositoryManager
import java.io.IOException
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Snapshot of the exact items currently checked in the Commit tool window or modal commit dialog.
 */
data class CheckedSelection(
    val changes: List<Change>,
    val unversionedFiles: List<FilePath>,
) {
    fun isEmpty(): Boolean = changes.isEmpty() && unversionedFiles.isEmpty()
}

/**
 * Strictly collects ONLY the checked changes (including checked unversioned files and partial
 * checked hunks) from the active Commit UI. Never falls back to unchecked files or all repo changes.
 */
object CheckedDiffCollector {
    private val LOG = Logger.getInstance(CheckedDiffCollector::class.java)

    /**
     * Checks whether the current action event comes from a Commit workflow UI or modal Commit panel.
     */
    fun hasCommitPanel(e: AnActionEvent): Boolean {
        if (e.getData(VcsDataKeys.COMMIT_WORKFLOW_HANDLER) is AbstractCommitWorkflowHandler<*, *>) {
            return true
        }
        if (e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) != null) {
            return true
        }
        return e.getData(Refreshable.PANEL_KEY) is CheckinProjectPanel
    }

    /**
     * Captures the currently checked changes and checked unversioned files from [AnActionEvent].
     * Must be invoked during `actionPerformed` while the action DataContext is active.
     */
    fun captureCheckedSelection(e: AnActionEvent): CheckedSelection? {
        val handler = e.getData(VcsDataKeys.COMMIT_WORKFLOW_HANDLER)
        if (handler is AbstractCommitWorkflowHandler<*, *>) {
            return CheckedSelection(
                changes = handler.ui.getIncludedChanges().toList(),
                unversionedFiles = handler.ui.getIncludedUnversionedFiles().toList(),
            )
        }

        val workflowUi = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)
        if (workflowUi != null) {
            return CheckedSelection(
                changes = workflowUi.getIncludedChanges().toList(),
                unversionedFiles = workflowUi.getIncludedUnversionedFiles().toList(),
            )
        }

        val panel = e.getData(Refreshable.PANEL_KEY)
        if (panel is CheckinProjectPanel) {
            val panelHandler = panel.commitWorkflowHandler
            if (panelHandler is AbstractCommitWorkflowHandler<*, *>) {
                return CheckedSelection(
                    changes = panelHandler.ui.getIncludedChanges().toList(),
                    unversionedFiles = panelHandler.ui.getIncludedUnversionedFiles().toList(),
                )
            }
            return CheckedSelection(
                changes = panel.selectedChanges.toList(),
                unversionedFiles = emptyList(),
            )
        }

        return null
    }

    /**
     * Builds a [CommitContext] from the captured [selection] off the EDT.
     * Returns null when no checked changes or unversioned files exist.
     */
    fun collectCommitContext(
        project: Project,
        selection: CheckedSelection,
        maxDiffChars: Int,
    ): CommitContext? {
        if (selection.isEmpty()) return null

        val basePath = findBasePath(project, selection)
        val summariesByPath = LinkedHashMap<String, FileChangeSummary>()
        val diffableChanges = mutableListOf<Change>()
        val diffSections = mutableListOf<String>()

        collectTrackedChanges(project, selection.changes, basePath, summariesByPath, diffableChanges)
        appendTrackedPatches(project, diffableChanges, basePath, summariesByPath, diffSections)
        collectUnversionedFiles(selection.unversionedFiles, basePath, summariesByPath, diffSections)

        val files = summariesByPath.values.toList()
        if (files.isEmpty()) return null

        val combinedDiff = diffSections.joinToString("\n").trimEnd()
        val (finalDiff, truncated) = DiffFilter.truncateDiff(combinedDiff, maxDiffChars)
        val branchName = findCurrentBranchName(project, selection)

        return CommitContext(
            branchName = branchName,
            files = files,
            diffText = finalDiff,
            truncated = truncated,
        )
    }

    private fun collectTrackedChanges(
        project: Project,
        changes: List<Change>,
        basePath: Path,
        summariesByPath: LinkedHashMap<String, FileChangeSummary>,
        diffableChanges: MutableList<Change>,
    ) {
        for (change in changes) {
            val targetPath = change.afterRevision?.file ?: change.beforeRevision?.file ?: continue
            val relativeTarget = toRelativePath(basePath, targetPath)
            val status = mapChangeStatus(change)
            val summaryPath = formatSummaryPath(change, basePath, relativeTarget)
            val virtualFile = change.virtualFile ?: targetPath.virtualFile
            val skipReason = findChangeSkipReason(change, relativeTarget, virtualFile)

            summariesByPath.putIfAbsent(
                relativeTarget,
                FileChangeSummary(path = summaryPath, status = status, skippedReason = skipReason),
            )
            if (skipReason == null) {
                diffableChanges.add(applyPartialHunksIfNeeded(project, change, virtualFile))
            }
        }
    }

    private fun appendTrackedPatches(
        project: Project,
        diffableChanges: List<Change>,
        basePath: Path,
        summariesByPath: LinkedHashMap<String, FileChangeSummary>,
        diffSections: MutableList<String>,
    ) {
        if (diffableChanges.isEmpty()) return

        // honorExcludedFromCommit=true respects partial checked hunks on ChangeListChange entries.
        val patches = try {
            IdeaTextPatchBuilder.buildPatch(project, diffableChanges, basePath, false, true)
        } catch (e: VcsException) {
            LOG.warn("Failed to build unified patch for checked changes", e)
            return
        }

        for (patch in patches) {
            val patchPath = normalizePatchPath(patch.afterName ?: patch.beforeName)
            if (patch is BinaryFilePatch) {
                markSkippedAsBinary(summariesByPath, patchPath)
                continue
            }
            if (patch !is TextFilePatch) continue

            val rendered = renderTextPatch(project, patch) ?: continue
            if (DiffFilter.containsNulChar(rendered)) {
                markSkippedAsBinary(summariesByPath, patchPath)
                continue
            }
            if (rendered.isNotBlank()) {
                diffSections.add(rendered.trimEnd())
            }
        }
    }

    private fun renderTextPatch(project: Project, patch: TextFilePatch): String? {
        val writer = StringWriter()
        return try {
            UnifiedDiffWriter.write(project, listOf(patch), writer, "\n", null)
            writer.toString()
        } catch (e: IOException) {
            LOG.warn("Failed to render unified diff for ${patch.afterName ?: patch.beforeName}", e)
            null
        }
    }

    /**
     * Handles partial checked hunks for plain [Change] objects (non-[ChangeListChange]) via
     * [PartialLocalLineStatusTracker]. [ChangeListChange] entries are handled natively by
     * [IdeaTextPatchBuilder.buildPatch] with `honorExcludedFromCommit = true`.
     */
    private fun applyPartialHunksIfNeeded(
        project: Project,
        change: Change,
        virtualFile: VirtualFile?,
    ): Change {
        if (change is ChangeListChange) return change
        if (change.type != Change.Type.MODIFICATION || virtualFile == null) return change

        val tracker = LineStatusTrackerManager.getInstance(project).getLineStatusTracker(virtualFile)
        if (tracker !is PartialLocalLineStatusTracker) return change
        if (!tracker.isOperational() || !tracker.hasPartialChangesToCommit()) return change

        val partialContent = ReadAction.compute<String?, RuntimeException> {
            val changelistIds = tracker.getAffectedChangeListsIds()
            if (changelistIds.isEmpty()) {
                null
            } else {
                tracker.handlePartialCommit(Side.LEFT, changelistIds, true).content
            }
        } ?: return change

        val afterRevision = change.afterRevision ?: return change
        val partialAfterRevision = SimpleContentRevision(
            partialContent,
            afterRevision.file,
            afterRevision.revisionNumber.asString(),
        )
        return Change(change.beforeRevision, partialAfterRevision, change.fileStatus)
    }

    private fun collectUnversionedFiles(
        unversionedFiles: List<FilePath>,
        basePath: Path,
        summariesByPath: LinkedHashMap<String, FileChangeSummary>,
        diffSections: MutableList<String>,
    ) {
        val localFs = LocalFileSystem.getInstance()
        for (filePath in unversionedFiles) {
            if (filePath.isDirectory) continue

            val relativePath = toRelativePath(basePath, filePath)
            val virtualFile = filePath.virtualFile ?: localFs.findFileByPath(filePath.path)
            if (virtualFile != null && virtualFile.isDirectory) continue

            val preSkipReason = DiffFilter.findSkipReason(relativePath, virtualFile)
            if (preSkipReason != null) {
                summariesByPath.putIfAbsent(
                    relativePath,
                    FileChangeSummary(relativePath, FileChangeStatus.ADDED, preSkipReason),
                )
                continue
            }

            val bytes = readUnversionedBytes(filePath, virtualFile)
            if (bytes == null) {
                summariesByPath.putIfAbsent(
                    relativePath,
                    FileChangeSummary(relativePath, FileChangeStatus.ADDED, null),
                )
                continue
            }

            if (DiffFilter.isBinaryBytes(bytes)) {
                summariesByPath.putIfAbsent(
                    relativePath,
                    FileChangeSummary(relativePath, FileChangeStatus.ADDED, DiffFilter.REASON_BINARY),
                )
                continue
            }

            val charset = virtualFile?.charset ?: StandardCharsets.UTF_8
            val content = String(bytes, charset)
            summariesByPath.putIfAbsent(
                relativePath,
                FileChangeSummary(relativePath, FileChangeStatus.ADDED, null),
            )
            diffSections.add(formatUnversionedFileDiff(relativePath, content))
        }
    }

    private fun readUnversionedBytes(filePath: FilePath, virtualFile: VirtualFile?): ByteArray? {
        return try {
            if (virtualFile != null && virtualFile.isValid) {
                ReadAction.compute<ByteArray, IOException> { virtualFile.contentsToByteArray() }
            } else {
                val nioPath = filePath.ioFile.toPath()
                if (Files.isRegularFile(nioPath)) Files.readAllBytes(nioPath) else null
            }
        } catch (e: IOException) {
            LOG.warn("Failed to read unversioned file ${filePath.path}", e)
            null
        }
    }

    internal fun formatUnversionedFileDiff(relativePath: String, content: String): String {
        val builder = StringBuilder()
        builder.append("diff --git a/").append(relativePath).append(" b/").append(relativePath).append('\n')
        builder.append("new file mode 100644\n")
        builder.append("--- /dev/null\n")
        builder.append("+++ b/").append(relativePath)

        val normalized = content.replace("\r\n", "\n")
        if (normalized.isEmpty()) {
            return builder.toString()
        }

        val withoutTrailingNewline = if (normalized.endsWith('\n')) {
            normalized.dropLast(1)
        } else {
            normalized
        }
        val lines = withoutTrailingNewline.split('\n')
        builder.append("\n@@ -0,0 +1,").append(lines.size).append(" @@")
        for (line in lines) {
            builder.append("\n+").append(line)
        }
        return builder.toString()
    }

    private fun findChangeSkipReason(
        change: Change,
        relativePath: String,
        virtualFile: VirtualFile?,
    ): String? {
        val filterReason = DiffFilter.findSkipReason(relativePath, virtualFile)
        if (filterReason != null) return filterReason

        if (IdeaTextPatchBuilder.isBinaryRevision(change.afterRevision) ||
            IdeaTextPatchBuilder.isBinaryRevision(change.beforeRevision)
        ) {
            return DiffFilter.REASON_BINARY
        }
        return null
    }

    private fun markSkippedAsBinary(
        summariesByPath: LinkedHashMap<String, FileChangeSummary>,
        patchPath: String?,
    ) {
        if (patchPath == null) return
        val existing = summariesByPath[patchPath] ?: return
        summariesByPath[patchPath] = existing.copy(skippedReason = DiffFilter.REASON_BINARY)
    }

    private fun mapChangeStatus(change: Change): FileChangeStatus {
        return when (change.type) {
            Change.Type.NEW -> FileChangeStatus.ADDED
            Change.Type.DELETED -> FileChangeStatus.DELETED
            Change.Type.MOVED -> FileChangeStatus.RENAMED
            Change.Type.MODIFICATION -> FileChangeStatus.MODIFIED
        }
    }

    private fun formatSummaryPath(change: Change, basePath: Path, relativeTarget: String): String {
        if (change.type != Change.Type.MOVED) return relativeTarget
        val beforeFile = change.beforeRevision?.file ?: return relativeTarget
        val relativeBefore = toRelativePath(basePath, beforeFile)
        return if (relativeBefore != relativeTarget) "$relativeBefore -> $relativeTarget" else relativeTarget
    }

    private fun findBasePath(project: Project, selection: CheckedSelection): Path {
        val projectBasePath = project.basePath
        if (projectBasePath != null) {
            return Paths.get(projectBasePath)
        }
        val matchingRepo = findMatchingRepository(project, selection)
        if (matchingRepo != null) {
            return matchingRepo.root.toNioPath()
        }
        return Paths.get("").toAbsolutePath()
    }

    private fun findCurrentBranchName(project: Project, selection: CheckedSelection): String? {
        val repoManager = GitRepositoryManager.getInstance(project)
        val matchingRepo = findMatchingRepository(project, selection)
        if (matchingRepo != null) {
            return matchingRepo.currentBranchName
        }
        val repositories = repoManager.repositories
        if (repositories.size == 1) {
            return repositories[0].currentBranchName
        }
        return null
    }

    private fun findMatchingRepository(
        project: Project,
        selection: CheckedSelection,
    ): git4idea.repo.GitRepository? {
        val repoManager = GitRepositoryManager.getInstance(project)
        val firstFilePath = selection.changes.firstOrNull()?.let { it.afterRevision?.file ?: it.beforeRevision?.file }
            ?: selection.unversionedFiles.firstOrNull()
            ?: return null
        return repoManager.getRepositoryForFileQuick(firstFilePath)
    }

    private fun toRelativePath(basePath: Path, filePath: FilePath): String {
        val absolute = filePath.ioFile.toPath().normalize()
        val normalizedBase = basePath.normalize()
        return if (absolute.startsWith(normalizedBase)) {
            normalizedBase.relativize(absolute).toString().replace('\\', '/')
        } else {
            filePath.path.replace('\\', '/')
        }
    }

    private fun normalizePatchPath(path: String?): String? {
        return path?.replace('\\', '/')?.removePrefix("./")
    }
}
