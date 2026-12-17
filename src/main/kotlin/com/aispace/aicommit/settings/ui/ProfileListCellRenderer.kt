package com.aispace.aicommit.settings.ui

import com.aispace.aicommit.model.ModelProfile
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import javax.swing.JList

/**
 * Renders each [ModelProfile] row in the settings profile list with an active badge,
 * display name, and configured model identifier.
 */
internal class ProfileListCellRenderer(
    private val activeProfileIdProvider: () -> String?,
) : ColoredListCellRenderer<ModelProfile>() {

    override fun customizeCellRenderer(
        list: JList<out ModelProfile>,
        value: ModelProfile?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        if (value == null) return

        val isActive = value.id == activeProfileIdProvider()
        if (isActive) {
            append("[当前激活] ", SimpleTextAttributes.LINK_BOLD_ATTRIBUTES)
        }

        val displayName = value.name.trim()
        if (displayName.isNotEmpty()) {
            val nameAttributes = if (isActive) {
                SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
            } else {
                SimpleTextAttributes.REGULAR_ATTRIBUTES
            }
            append(displayName, nameAttributes)
        } else {
            append("未命名配置", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
        }

        val modelName = value.model.trim()
        if (modelName.isNotEmpty()) {
            append("  ($modelName)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}
