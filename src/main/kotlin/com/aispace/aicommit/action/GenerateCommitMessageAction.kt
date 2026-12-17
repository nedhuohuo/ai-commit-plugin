package com.aispace.aicommit.action

import com.aispace.aicommit.AiCommitIcons
import com.aispace.aicommit.llm.LlmCancelledException
import com.aispace.aicommit.llm.LlmException
import com.aispace.aicommit.llm.OpenAiClient
import com.aispace.aicommit.model.ModelProfile
import com.aispace.aicommit.settings.AiCommitConfigurable
import com.aispace.aicommit.settings.AiCommitSettings
import com.aispace.aicommit.settings.ApiKeyStore
import com.aispace.aicommit.vcs.CheckedDiffCollector
import com.aispace.aicommit.vcs.CheckedSelection
import com.aispace.aicommit.vcs.PromptBuilder
import com.intellij.ide.ActivityTracker
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.CommitMessageI
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.ui.CommitMessage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Commit toolbar action that generates a commit message from the currently checked changes,
 * or cancels an in-flight generation when clicked again.
 */
class GenerateCommitMessageAction : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val commitMessageControl = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL)
        val hasCommitPanel = CheckedDiffCollector.hasCommitPanel(e)

        e.presentation.isVisible = project != null && commitMessageControl != null
        e.presentation.isEnabled = project != null && commitMessageControl != null && hasCommitPanel

        val isRunning = project != null && activeGenerations.containsKey(project)
        if (isRunning) {
            e.presentation.icon = AiCommitIcons.STOP
            e.presentation.text = "Stop AI Commit Generation"
            e.presentation.description = "Cancel ongoing AI commit message generation"
        } else {
            e.presentation.icon = AiCommitIcons.GENERATE
            e.presentation.text = "Generate AI Commit Message"
            e.presentation.description = "Generate commit message using configured AI model"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val commitMessageControl = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL) ?: return

        // Second click while running cancels immediately and restores the original message.
        val existing = activeGenerations.remove(project)
        if (existing != null) {
            existing.cancelAndRestore(project)
            ActivityTracker.getInstance().inc()
            return
        }

        val settings = AiCommitSettings.getInstance()
        val activeProfile = settings.getActiveProfile()
        if (activeProfile == null || activeProfile.baseUrl.isBlank() || activeProfile.model.isBlank()) {
            showConfigureProfileNotification(project)
            return
        }

        val selection = CheckedDiffCollector.captureCheckedSelection(e)
        if (selection == null || selection.isEmpty()) {
            showNoCheckedChangesNotification(project)
            return
        }

        val originalMessage = readCurrentCommitMessage(e, commitMessageControl)
        val generation = ActiveGeneration(originalMessage, commitMessageControl)
        if (activeGenerations.putIfAbsent(project, generation) != null) {
            return
        }

        val config = GenerationConfig(
            profile = activeProfile.copy(),
            systemPrompt = settings.state.systemPrompt,
            streamEnabled = settings.state.streamEnabled,
            timeoutSeconds = settings.state.timeoutSeconds,
            maxDiffChars = settings.state.maxDiffChars,
        )

        // Overwrite the commit box on EDT before generation begins; restored on cancel or error.
        commitMessageControl.setCommitMessage("")
        ActivityTracker.getInstance().inc()

        startGenerationTask(project, selection, config, generation)
    }

    private fun startGenerationTask(
        project: Project,
        selection: CheckedSelection,
        config: GenerationConfig,
        generation: ActiveGeneration,
    ) {
        val task = object : Task.Backgroundable(project, "Generating AI commit message", true) {
            override fun run(indicator: ProgressIndicator) {
                executeGeneration(project, selection, config, generation, indicator)
            }
        }
        try {
            ProgressManager.getInstance().run(task)
        } catch (ex: Exception) {
            activeGenerations.remove(project, generation)
            generation.cancelAndRestore(project)
            ActivityTracker.getInstance().inc()
            LOG.error("Failed to schedule AI commit generation task", ex)
            showErrorNotification(project, ex.message ?: "Failed to start AI commit generation.")
        }
    }

    private fun executeGeneration(
        project: Project,
        selection: CheckedSelection,
        config: GenerationConfig,
        generation: ActiveGeneration,
        indicator: ProgressIndicator,
    ) {
        generation.attachIndicator(indicator)
        indicator.isIndeterminate = true

        try {
            indicator.text = "Collecting checked changes..."
            val commitContext = CheckedDiffCollector.collectCommitContext(
                project = project,
                selection = selection,
                maxDiffChars = config.maxDiffChars,
            )
            if (generation.isCancelled()) {
                generation.cancelAndRestore(project)
                return
            }
            if (commitContext == null || commitContext.files.isEmpty()) {
                generation.cancelAndRestore(project)
                showNoCheckedChangesNotification(project)
                return
            }

            // PasswordSafe must always be accessed off the EDT.
            val apiKey = ApiKeyStore.getApiKey(config.profile.id)
            val userPrompt = PromptBuilder.buildUserPrompt(commitContext)

            indicator.text = "Generating commit message with ${config.profile.model}..."
            val finalMessage = OpenAiClient.generateCommitMessage(
                profile = config.profile,
                apiKey = apiKey,
                systemPrompt = config.systemPrompt,
                userPrompt = userPrompt,
                streamEnabled = config.streamEnabled,
                timeoutSeconds = config.timeoutSeconds,
                isCancelled = { generation.isCancelled() },
                onPartialContent = { partial -> generation.applyGeneratedTextOnEdt(project, partial) },
            )

            if (generation.isCancelled()) {
                generation.cancelAndRestore(project)
                return
            }
            generation.applyGeneratedTextOnEdt(project, finalMessage)
        } catch (_: LlmCancelledException) {
            generation.cancelAndRestore(project)
        } catch (_: ProcessCanceledException) {
            generation.cancelAndRestore(project)
        } catch (e: LlmException) {
            LOG.warn("AI commit generation failed: ${e.message}", e)
            generation.cancelAndRestore(project)
            showErrorNotification(project, e.message ?: "LLM request failed.")
        } catch (e: Exception) {
            LOG.error("Unexpected error while generating AI commit message", e)
            generation.cancelAndRestore(project)
            showErrorNotification(project, e.message ?: "Unexpected error while generating commit message.")
        } finally {
            activeGenerations.remove(project, generation)
            ActivityTracker.getInstance().inc()
        }
    }

    private fun readCurrentCommitMessage(e: AnActionEvent, control: CommitMessageI): String {
        return when (control) {
            is CommitMessage -> control.text
            is CheckinProjectPanel -> control.commitMessage
            else -> {
                val workflowUi = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)
                if (workflowUi != null) {
                    workflowUi.commitMessageUi.text
                } else {
                    val document = e.getData(VcsDataKeys.COMMIT_MESSAGE_DOCUMENT)
                    document?.text ?: ""
                }
            }
        }
    }

    private fun showConfigureProfileNotification(project: Project) {
        val notification = NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(
                "AI Commit Not Configured",
                "Please configure and activate a model profile (Base URL and Model) before generating commit messages.",
                NotificationType.WARNING,
            )
        notification.addAction(
            NotificationAction.createSimpleExpiring("Open AI Commit Settings") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, AiCommitConfigurable::class.java)
            },
        )
        notification.notify(project)
    }

    private fun showNoCheckedChangesNotification(project: Project) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(
                "No Checked Changes",
                "Please check the files or changes you want to commit before generating an AI commit message.",
                NotificationType.INFORMATION,
            )
            .notify(project)
    }

    private fun showErrorNotification(project: Project, message: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(
                "AI Commit Generation Failed",
                message,
                NotificationType.ERROR,
            )
            .notify(project)
    }

    private data class GenerationConfig(
        val profile: ModelProfile,
        val systemPrompt: String,
        val streamEnabled: Boolean,
        val timeoutSeconds: Int,
        val maxDiffChars: Int,
    )

    /**
     * Tracks a single in-flight generation so cancellation and original-message restoration are
     * atomic and cannot be overwritten by queued streaming EDT callbacks.
     */
    private class ActiveGeneration(
        private val originalMessage: String,
        private val commitMessageControl: CommitMessageI,
    ) {
        private val cancelled = AtomicBoolean(false)
        private val restored = AtomicBoolean(false)
        private val indicatorRef = AtomicReference<ProgressIndicator?>()

        fun attachIndicator(indicator: ProgressIndicator) {
            indicatorRef.set(indicator)
            if (cancelled.get()) {
                indicator.cancel()
            }
        }

        fun isCancelled(): Boolean {
            val indicator = indicatorRef.get()
            return cancelled.get() || (indicator != null && indicator.isCanceled)
        }

        fun cancelAndRestore(project: Project) {
            cancelled.set(true)
            indicatorRef.get()?.cancel()
            restoreOriginalMessageOnce(project)
        }

        fun applyGeneratedTextOnEdt(project: Project, text: String) {
            if (isCancelled() || project.isDisposed) return
            ApplicationManager.getApplication().invokeLater({
                // Re-check on EDT so a queued partial update never overwrites a restored message.
                if (!isCancelled() && !restored.get() && !project.isDisposed) {
                    commitMessageControl.setCommitMessage(text)
                }
            }, ModalityState.any())
        }

        private fun restoreOriginalMessageOnce(project: Project) {
            if (!restored.compareAndSet(false, true)) return
            if (project.isDisposed) return
            val application = ApplicationManager.getApplication()
            if (application.isDispatchThread) {
                commitMessageControl.setCommitMessage(originalMessage)
            } else {
                application.invokeLater({
                    if (!project.isDisposed) {
                        commitMessageControl.setCommitMessage(originalMessage)
                    }
                }, ModalityState.any())
            }
        }
    }

    companion object {
        private const val NOTIFICATION_GROUP_ID = "AI Commit"
        private val LOG = Logger.getInstance(GenerateCommitMessageAction::class.java)
        private val activeGenerations = ConcurrentHashMap<Project, ActiveGeneration>()
    }
}
