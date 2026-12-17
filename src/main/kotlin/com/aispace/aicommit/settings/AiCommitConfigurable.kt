package com.aispace.aicommit.settings

import com.intellij.openapi.options.SearchableConfigurable
import javax.swing.JComponent

/**
 * Application-level settings entry registered at `Settings -> Tools -> AI Commit`.
 */
class AiCommitConfigurable : SearchableConfigurable {

    private var panel: AiCommitSettingsPanel? = null

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = "AI Commit"

    override fun createComponent(): JComponent {
        val settingsPanel = AiCommitSettingsPanel()
        panel = settingsPanel
        return settingsPanel.getComponent()
    }

    override fun isModified(): Boolean {
        return panel?.isModified() ?: false
    }

    override fun apply() {
        panel?.apply()
    }

    override fun reset() {
        panel?.reset()
    }

    override fun disposeUIResources() {
        panel?.dispose()
        panel = null
    }

    companion object {
        const val CONFIGURABLE_ID = "com.aispace.aicommit.settings"
    }
}
