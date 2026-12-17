package com.aispace.aicommit

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object AiCommitIcons {
    @JvmField
    val GENERATE: Icon = IconLoader.getIcon("/icons/aiCommit.svg", AiCommitIcons::class.java)

    @JvmField
    val STOP: Icon = AllIcons.Actions.Suspend
}
