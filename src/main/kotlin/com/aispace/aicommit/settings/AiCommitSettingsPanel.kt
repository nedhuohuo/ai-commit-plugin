package com.aispace.aicommit.settings

import com.aispace.aicommit.llm.LlmException
import com.aispace.aicommit.llm.OpenAiClient
import com.aispace.aicommit.model.ModelProfile
import com.aispace.aicommit.settings.ui.ProfileListCellRenderer
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.JBSplitter
import com.intellij.ui.TitledSeparator
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Box
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

/**
 * Main settings UI panel for `Settings -> Tools -> AI Commit`.
 *
 * All edits operate on a deep-copied draft state and are only written to
 * [AiCommitSettings] and [ApiKeyStore] when [apply] is called.
 * [ApiKeyStore] calls always run on pooled background threads to keep the EDT non-blocking.
 */
class AiCommitSettingsPanel {

    private val profileListModel = CollectionListModel<ModelProfile>()
    private val profileList = JBList(profileListModel)

    private val nameField = JBTextField()
    private val baseUrlField = JBTextField()
    private val apiKeyField = JBPasswordField()
    private val modelComboBox = ComboBox<String>()
    private val fetchModelsButton = JButton("拉取模型列表")
    private val fetchStatusLabel = JBLabel(" ", UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER)

    private val streamEnabledCheckBox = JBCheckBox("启用流式输出（SSE）", true)
    private val timeoutSpinner = JBIntSpinner(60, 5, 300)
    private val maxDiffCharsSpinner = JBIntSpinner(24000, 2000, 200000, 1000)

    private val systemPromptArea = JBTextArea(9, 60)
    private val resetPromptButton = JButton("恢复默认")

    private val rootPanel = JPanel(GridBagLayout())

    private var draftActiveProfileId: String? = null
    private var persistedProfileIds: Set<String> = emptySet()

    // API key tracking per profileId so unmodified keys are never overwritten on apply().
    private val loadedApiKeys = LinkedHashMap<String, String>()
    private val editedApiKeys = LinkedHashMap<String, String>()
    private val loadingApiKeyProfileIds = HashSet<String>()
    private val fetchedModelsByProfile = LinkedHashMap<String, List<String>>()

    private val loadGeneration = AtomicInteger(0)
    private val fetchSequence = AtomicInteger(0)

    private var isUpdatingDetailForm = false
    private var disposed = false

    init {
        configureControls()
        buildLayout()
        wireListeners()
        updateDetailFormEnabled(false)
    }

    fun getComponent(): JComponent = rootPanel

    fun isModified(): Boolean {
        val state = AiCommitSettings.getInstance().state
        if (draftActiveProfileId != state.activeProfileId) return true
        if (streamEnabledCheckBox.isSelected != state.streamEnabled) return true
        if (timeoutSpinner.number != state.timeoutSeconds) return true
        if (maxDiffCharsSpinner.number != state.maxDiffChars) return true
        if (systemPromptArea.text != state.systemPrompt) return true
        if (areProfilesModified(state.profiles)) return true
        return areApiKeysModified()
    }

    fun apply() {
        flushSelectedProfileFromForm()

        for (profile in profileListModel.items) {
            profile.name = profile.name.trim()
            profile.baseUrl = profile.baseUrl.trim()
            profile.model = profile.model.trim()
        }
        val currentIds = profileListModel.items.mapTo(LinkedHashSet()) { it.id }

        val state = AiCommitSettings.getInstance().state
        state.profiles = profileListModel.items.mapTo(mutableListOf()) { it.copy() }
        state.activeProfileId = draftActiveProfileId
        state.streamEnabled = streamEnabledCheckBox.isSelected
        state.timeoutSeconds = timeoutSpinner.number
        state.maxDiffChars = maxDiffCharsSpinner.number
        state.systemPrompt = systemPromptArea.text

        val idsToRemove = persistedProfileIds - currentIds
        val keysToWrite = collectModifiedApiKeysToWrite(currentIds)

        // Update local caches & displayed trimmed fields immediately so isModified() becomes false.
        for (removedId in idsToRemove) {
            loadedApiKeys.remove(removedId)
            fetchedModelsByProfile.remove(removedId)
        }
        for ((profileId, keyValue) in keysToWrite) {
            loadedApiKeys[profileId] = keyValue
        }
        editedApiKeys.clear()
        persistedProfileIds = currentIds

        syncSelectedProfileFieldsWithoutReload()
        profileList.repaint()

        if (idsToRemove.isNotEmpty() || keysToWrite.isNotEmpty()) {
            persistApiKeyChangesAsync(idsToRemove, keysToWrite)
        }
    }

    fun reset() {
        loadGeneration.incrementAndGet()
        fetchSequence.incrementAndGet()

        val state = AiCommitSettings.getInstance().state
        val copiedProfiles = state.profiles.map { it.copy() }

        persistedProfileIds = copiedProfiles.mapTo(LinkedHashSet()) { it.id }
        draftActiveProfileId = state.activeProfileId
        loadedApiKeys.clear()
        editedApiKeys.clear()
        loadingApiKeyProfileIds.clear()
        fetchedModelsByProfile.clear()

        isUpdatingDetailForm = true
        try {
            profileListModel.replaceAll(copiedProfiles)
            streamEnabledCheckBox.isSelected = state.streamEnabled
            timeoutSpinner.number = state.timeoutSeconds.coerceIn(5, 300)
            maxDiffCharsSpinner.number = state.maxDiffChars.coerceIn(2000, 200000)
            systemPromptArea.text = state.systemPrompt
            systemPromptArea.caretPosition = 0

            if (copiedProfiles.isNotEmpty()) {
                val activeIndex = copiedProfiles.indexOfFirst { it.id == draftActiveProfileId }
                profileList.selectedIndex = if (activeIndex >= 0) activeIndex else 0
            } else {
                profileList.clearSelection()
            }
        } finally {
            isUpdatingDetailForm = false
        }

        populateDetailForm(selectedProfile())
    }

    fun dispose() {
        disposed = true
        loadGeneration.incrementAndGet()
        fetchSequence.incrementAndGet()
    }

    private fun configureControls() {
        profileList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        profileList.cellRenderer = ProfileListCellRenderer { draftActiveProfileId }
        profileList.emptyText.text = "点击 + 添加模型配置"

        nameField.emptyText.text = "例如：DeepSeek / 公司中转 / Ollama"
        baseUrlField.emptyText.text = "https://api.openai.com/v1"
        apiKeyField.emptyText.text = API_KEY_PLACEHOLDER

        modelComboBox.isEditable = true

        systemPromptArea.lineWrap = true
        systemPromptArea.wrapStyleWord = true
        systemPromptArea.margin = JBUI.insets(6)
    }

    private fun buildLayout() {
        rootPanel.border = JBUI.Borders.empty(4)

        var row = 0
        rootPanel.add(
            TitledSeparator("模型配置（多 Profile 管理）"),
            sectionConstraints(row++, weightY = 0.0, fill = GridBagConstraints.HORIZONTAL, topInset = 0),
        )
        rootPanel.add(
            buildProfilesSection(),
            sectionConstraints(row++, weightY = 0.0, fill = GridBagConstraints.HORIZONTAL, topInset = 6),
        )
        rootPanel.add(
            TitledSeparator("生成选项"),
            sectionConstraints(row++, weightY = 0.0, fill = GridBagConstraints.HORIZONTAL, topInset = 12),
        )
        rootPanel.add(
            buildOptionsSection(),
            sectionConstraints(row++, weightY = 0.0, fill = GridBagConstraints.HORIZONTAL, topInset = 6),
        )
        rootPanel.add(
            buildPromptHeader(),
            sectionConstraints(row++, weightY = 0.0, fill = GridBagConstraints.HORIZONTAL, topInset = 12),
        )

        val promptScrollPane = JBScrollPane(systemPromptArea)
        promptScrollPane.preferredSize = Dimension(600, 180)
        promptScrollPane.minimumSize = Dimension(300, 120)
        rootPanel.add(
            promptScrollPane,
            sectionConstraints(row++, weightY = 1.0, fill = GridBagConstraints.BOTH, topInset = 6),
        )

        val promptHint = JBLabel(
            "分支名、文件变更清单与 Diff 由插件自动组装为 User 消息发送。",
            UIUtil.ComponentStyle.SMALL,
            UIUtil.FontColor.BRIGHTER,
        )
        rootPanel.add(
            promptHint,
            sectionConstraints(row, weightY = 0.0, fill = GridBagConstraints.HORIZONTAL, topInset = 4),
        )
    }

    private fun buildProfilesSection(): JComponent {
        val listPanel = ToolbarDecorator.createDecorator(profileList)
            .setAddAction { addProfile() }
            .setRemoveAction { removeSelectedProfile() }
            .disableUpDownActions()
            .addExtraAction(SetActiveProfileAction())
            .createPanel()
        listPanel.minimumSize = Dimension(200, 190)

        val baseUrlHint = JBLabel(
            "需包含版本路径，插件将直接拼接 /models 与 /chat/completions",
            UIUtil.ComponentStyle.SMALL,
            UIUtil.FontColor.BRIGHTER,
        )
        val baseUrlPanel = JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            add(baseUrlField, BorderLayout.NORTH)
            add(baseUrlHint, BorderLayout.SOUTH)
        }

        val modelInputRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(modelComboBox, BorderLayout.CENTER)
            add(fetchModelsButton, BorderLayout.EAST)
        }
        val modelPanel = JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            add(modelInputRow, BorderLayout.NORTH)
            add(fetchStatusLabel, BorderLayout.SOUTH)
        }

        val detailForm = FormBuilder.createFormBuilder()
            .addLabeledComponent("名称:", nameField, 1, false)
            .addLabeledComponent("Base URL:", baseUrlPanel, 6, false)
            .addLabeledComponent("API Key:", apiKeyField, 6, false)
            .addLabeledComponent("Model:", modelPanel, 6, false)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        detailForm.border = JBUI.Borders.emptyLeft(12)
        detailForm.minimumSize = Dimension(360, 190)

        return JBSplitter(false, 0.35f).apply {
            firstComponent = listPanel
            secondComponent = detailForm
            setHonorComponentsMinimumSize(true)
            preferredSize = Dimension(720, 215)
        }
    }

    private fun buildOptionsSection(): JComponent {
        val spinnersRow = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(JBLabel("请求超时（秒）:"))
            add(Box.createHorizontalStrut(JBUI.scale(6)))
            add(timeoutSpinner)
            add(Box.createHorizontalStrut(JBUI.scale(24)))
            add(JBLabel("Diff 最大字符数:"))
            add(Box.createHorizontalStrut(JBUI.scale(6)))
            add(maxDiffCharsSpinner)
        }

        return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(streamEnabledCheckBox, BorderLayout.NORTH)
            add(spinnersRow, BorderLayout.SOUTH)
        }
    }

    private fun buildPromptHeader(): JComponent {
        return JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(TitledSeparator("Commit 提示词（System Prompt）"), BorderLayout.CENTER)
            add(resetPromptButton, BorderLayout.EAST)
        }
    }

    private fun sectionConstraints(
        row: Int,
        weightY: Double,
        fill: Int,
        topInset: Int,
    ): GridBagConstraints {
        return GridBagConstraints().apply {
            gridx = 0
            gridy = row
            weightx = 1.0
            weighty = weightY
            this.fill = fill
            anchor = GridBagConstraints.NORTHWEST
            insets = JBUI.insetsTop(topInset)
        }
    }

    private fun wireListeners() {
        profileList.addListSelectionListener { event ->
            if (!event.valueIsAdjusting && !isUpdatingDetailForm) {
                populateDetailForm(selectedProfile())
            }
        }

        nameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                onNameFieldChanged()
            }
        })

        baseUrlField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                onBaseUrlFieldChanged()
            }
        })

        apiKeyField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                onApiKeyFieldChanged()
            }
        })

        val modelEditor = modelComboBox.editor.editorComponent as? JTextComponent
        modelEditor?.document?.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                onModelFieldChanged()
            }
        })
        modelComboBox.addActionListener {
            onModelFieldChanged()
        }

        fetchModelsButton.addActionListener {
            fetchModelsForSelectedProfile()
        }

        resetPromptButton.addActionListener {
            systemPromptArea.text = AiCommitSettings.DEFAULT_SYSTEM_PROMPT
            systemPromptArea.caretPosition = 0
        }
    }

    private fun addProfile() {
        val wasEmpty = profileListModel.isEmpty
        val newProfile = ModelProfile(
            id = UUID.randomUUID().toString(),
            name = "",
            baseUrl = DEFAULT_BASE_URL,
            model = "",
        )
        isUpdatingDetailForm = true
        try {
            profileListModel.add(newProfile)
            if (wasEmpty) {
                draftActiveProfileId = newProfile.id
            }
            profileList.setSelectedValue(newProfile, true)
        } finally {
            isUpdatingDetailForm = false
        }
        populateDetailForm(newProfile)
        nameField.requestFocusInWindow()
    }

    private fun removeSelectedProfile() {
        val selectedIndex = profileList.selectedIndex
        if (selectedIndex < 0 || selectedIndex >= profileListModel.size) return

        val removed = profileListModel.getElementAt(selectedIndex)
        editedApiKeys.remove(removed.id)
        fetchedModelsByProfile.remove(removed.id)

        if (draftActiveProfileId == removed.id) {
            draftActiveProfileId = null
        }

        isUpdatingDetailForm = true
        try {
            profileListModel.remove(selectedIndex)
            if (profileListModel.isEmpty) {
                profileList.clearSelection()
            } else {
                val nextIndex = minOf(selectedIndex, profileListModel.size - 1)
                profileList.selectedIndex = nextIndex
            }
        } finally {
            isUpdatingDetailForm = false
        }
        populateDetailForm(selectedProfile())
        profileList.repaint()
    }

    private fun setSelectedProfileActive() {
        val profile = selectedProfile() ?: return
        draftActiveProfileId = profile.id
        profileList.repaint()
    }

    private fun populateDetailForm(profile: ModelProfile?) {
        // Cancel display of any previous profile's in-flight fetch status.
        fetchSequence.incrementAndGet()

        isUpdatingDetailForm = true
        try {
            if (profile == null) {
                nameField.text = ""
                baseUrlField.text = ""
                apiKeyField.text = ""
                apiKeyField.emptyText.text = API_KEY_PLACEHOLDER
                setModelComboItems(emptyList(), "")
                setFetchStatus(" ", isError = false)
                updateDetailFormEnabled(false)
                return
            }

            updateDetailFormEnabled(true)
            nameField.text = profile.name
            baseUrlField.text = profile.baseUrl

            val cachedModels = fetchedModelsByProfile[profile.id]
            setModelComboItems(cachedModels ?: emptyList(), profile.model)
            setFetchStatus(" ", isError = false)

            populateApiKeyField(profile.id)
        } finally {
            isUpdatingDetailForm = false
        }
    }

    private fun populateApiKeyField(profileId: String) {
        val editedKey = editedApiKeys[profileId]
        if (editedKey != null) {
            apiKeyField.emptyText.text = API_KEY_PLACEHOLDER
            apiKeyField.text = editedKey
            return
        }

        val loadedKey = loadedApiKeys[profileId]
        if (loadedKey != null) {
            apiKeyField.emptyText.text = API_KEY_PLACEHOLDER
            apiKeyField.text = loadedKey
            return
        }

        if (profileId !in persistedProfileIds) {
            apiKeyField.emptyText.text = API_KEY_PLACEHOLDER
            apiKeyField.text = ""
            return
        }

        // Load persisted key asynchronously off-EDT to avoid PasswordSafe EDT assertions.
        apiKeyField.text = ""
        apiKeyField.emptyText.text = "正在加载 API Key..."
        loadApiKeyAsync(profileId)
    }

    private fun loadApiKeyAsync(profileId: String) {
        if (!loadingApiKeyProfileIds.add(profileId)) return
        val generation = loadGeneration.get()
        val modalityState = ModalityState.stateForComponent(rootPanel)

        ApplicationManager.getApplication().executeOnPooledThread {
            val loadedValue = readApiKeySafely(profileId)
            ApplicationManager.getApplication().invokeLater({
                onApiKeyLoadedOnEdt(profileId, loadedValue, generation)
            }, modalityState)
        }
    }

    private fun readApiKeySafely(profileId: String): String {
        return try {
            val raw = ApiKeyStore.getApiKey(profileId)
            if (raw != null) raw else ""
        } catch (e: Exception) {
            LOG.warn("Failed to load API key for profile $profileId", e)
            ""
        }
    }

    private fun onApiKeyLoadedOnEdt(profileId: String, loadedValue: String, generation: Int) {
        if (disposed || generation != loadGeneration.get()) return
        loadingApiKeyProfileIds.remove(profileId)
        loadedApiKeys[profileId] = loadedValue

        val currentProfile = selectedProfile() ?: return
        if (currentProfile.id != profileId) return

        apiKeyField.emptyText.text = API_KEY_PLACEHOLDER
        if (profileId in editedApiKeys) return

        isUpdatingDetailForm = true
        try {
            apiKeyField.text = loadedValue
        } finally {
            isUpdatingDetailForm = false
        }
    }

    private fun fetchModelsForSelectedProfile() {
        val profile = selectedProfile() ?: return
        val baseUrl = baseUrlField.text.trim()
        if (baseUrl.isEmpty()) {
            setFetchStatus("请先填写 Base URL", isError = true)
            return
        }

        val profileId = profile.id
        val timeoutSeconds = timeoutSpinner.number
        val hasKnownApiKey = profileId in editedApiKeys ||
            profileId in loadedApiKeys ||
            profileId !in persistedProfileIds
        val knownApiKey = when {
            profileId in editedApiKeys -> editedApiKeys[profileId]
            profileId in loadedApiKeys -> loadedApiKeys[profileId]
            else -> null
        }

        val generation = loadGeneration.get()
        val requestSeq = fetchSequence.incrementAndGet()
        val modalityState = ModalityState.stateForComponent(rootPanel)

        fetchModelsButton.isEnabled = false
        setFetchStatus("正在拉取模型列表...", isError = false)

        ApplicationManager.getApplication().executeOnPooledThread {
            val result = fetchModelsInBackground(profileId, baseUrl, hasKnownApiKey, knownApiKey, timeoutSeconds)
            ApplicationManager.getApplication().invokeLater({
                onModelsFetchedOnEdt(profileId, result, generation, requestSeq)
            }, modalityState)
        }
    }

    private fun fetchModelsInBackground(
        profileId: String,
        baseUrl: String,
        hasKnownApiKey: Boolean,
        knownApiKey: String?,
        timeoutSeconds: Int,
    ): FetchModelsResult {
        return try {
            val effectiveApiKey = if (hasKnownApiKey) {
                knownApiKey
            } else {
                ApiKeyStore.getApiKey(profileId)
            }
            val models = OpenAiClient.fetchModels(baseUrl, effectiveApiKey, timeoutSeconds)
            FetchModelsResult.Success(models)
        } catch (e: LlmException) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: "拉取模型失败"
            FetchModelsResult.Failure(message)
        } catch (e: Exception) {
            LOG.warn("Unexpected error while fetching models from $baseUrl", e)
            val message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            FetchModelsResult.Failure(message)
        }
    }

    private fun onModelsFetchedOnEdt(
        profileId: String,
        result: FetchModelsResult,
        generation: Int,
        requestSeq: Int,
    ) {
        if (disposed || generation != loadGeneration.get()) return

        if (result is FetchModelsResult.Success) {
            fetchedModelsByProfile[profileId] = result.models
        }

        if (requestSeq != fetchSequence.get()) return

        val currentProfile = selectedProfile()
        fetchModelsButton.isEnabled = currentProfile != null

        if (currentProfile == null || currentProfile.id != profileId) return

        when (result) {
            is FetchModelsResult.Failure -> {
                setFetchStatus(result.errorMessage, isError = true)
            }
            is FetchModelsResult.Success -> {
                val models = result.models
                val existingModel = currentProfile.model.trim()
                val targetModel = if (existingModel.isNotEmpty()) {
                    existingModel
                } else if (models.isNotEmpty()) {
                    models.first()
                } else {
                    ""
                }

                isUpdatingDetailForm = true
                try {
                    setModelComboItems(models, targetModel)
                } finally {
                    isUpdatingDetailForm = false
                }

                if (existingModel.isEmpty() && targetModel.isNotEmpty()) {
                    currentProfile.model = targetModel
                    profileListModel.contentsChanged(currentProfile)
                }

                if (models.isEmpty()) {
                    setFetchStatus("已连接，但未返回可用模型", isError = false)
                } else {
                    setFetchStatus("已拉取 ${models.size} 个模型", isError = false)
                }
            }
        }
    }

    private fun onNameFieldChanged() {
        if (isUpdatingDetailForm) return
        val profile = selectedProfile() ?: return
        profile.name = nameField.text
        profileListModel.contentsChanged(profile)
    }

    private fun onBaseUrlFieldChanged() {
        if (isUpdatingDetailForm) return
        val profile = selectedProfile() ?: return
        profile.baseUrl = baseUrlField.text
    }

    private fun onApiKeyFieldChanged() {
        if (isUpdatingDetailForm) return
        val profile = selectedProfile() ?: return
        editedApiKeys[profile.id] = String(apiKeyField.password)
    }

    private fun onModelFieldChanged() {
        if (isUpdatingDetailForm) return
        val profile = selectedProfile() ?: return
        val currentText = readModelFieldText()
        if (profile.model != currentText) {
            profile.model = currentText
            profileListModel.contentsChanged(profile)
        }
    }

    private fun flushSelectedProfileFromForm() {
        val profile = selectedProfile() ?: return
        profile.name = nameField.text
        profile.baseUrl = baseUrlField.text
        profile.model = readModelFieldText()
    }

    private fun readModelFieldText(): String {
        val editorComponent = modelComboBox.editor.editorComponent as? JTextComponent
        if (editorComponent != null) {
            return editorComponent.text
        }
        val selected = modelComboBox.selectedItem
        return if (selected != null) selected.toString() else ""
    }

    private fun setModelComboItems(models: List<String>, selectedText: String) {
        val comboModel = DefaultComboBoxModel<String>()
        for (model in models) {
            comboModel.addElement(model)
        }
        modelComboBox.model = comboModel
        modelComboBox.selectedItem = selectedText
        val editorComponent = modelComboBox.editor.editorComponent as? JTextComponent
        if (editorComponent != null) {
            editorComponent.text = selectedText
        }
    }

    private fun setFetchStatus(message: String, isError: Boolean) {
        fetchStatusLabel.text = message
        fetchStatusLabel.foreground = if (isError) JBColor.RED else JBUI.CurrentTheme.ContextHelp.FOREGROUND
    }

    private fun updateDetailFormEnabled(enabled: Boolean) {
        nameField.isEnabled = enabled
        baseUrlField.isEnabled = enabled
        apiKeyField.isEnabled = enabled
        modelComboBox.isEnabled = enabled
        fetchModelsButton.isEnabled = enabled
    }

    private fun selectedProfile(): ModelProfile? = profileList.selectedValue

    private fun syncSelectedProfileFieldsWithoutReload() {
        val profile = selectedProfile() ?: return
        isUpdatingDetailForm = true
        try {
            nameField.text = profile.name
            baseUrlField.text = profile.baseUrl
            modelComboBox.selectedItem = profile.model
            val editorComponent = modelComboBox.editor.editorComponent as? JTextComponent
            if (editorComponent != null) {
                editorComponent.text = profile.model
            }
        } finally {
            isUpdatingDetailForm = false
        }
    }

    private fun areProfilesModified(persistedProfiles: List<ModelProfile>): Boolean {
        val draftProfiles = profileListModel.items
        if (draftProfiles.size != persistedProfiles.size) return true
        for (i in draftProfiles.indices) {
            val draft = draftProfiles[i]
            val persisted = persistedProfiles[i]
            if (draft.id != persisted.id ||
                draft.name.trim() != persisted.name ||
                draft.baseUrl.trim() != persisted.baseUrl ||
                draft.model.trim() != persisted.model
            ) {
                return true
            }
        }
        return false
    }

    private fun areApiKeysModified(): Boolean {
        val currentIds = profileListModel.items.mapTo(HashSet()) { it.id }
        for ((profileId, editedKey) in editedApiKeys) {
            if (profileId !in currentIds) continue
            if (isProfileApiKeyModified(profileId, editedKey)) {
                return true
            }
        }
        return false
    }

    private fun collectModifiedApiKeysToWrite(currentIds: Set<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((profileId, editedKey) in editedApiKeys) {
            if (profileId !in currentIds) continue
            if (isProfileApiKeyModified(profileId, editedKey)) {
                result[profileId] = editedKey
            }
        }
        return result
    }

    private fun isProfileApiKeyModified(profileId: String, editedKey: String): Boolean {
        val loadedKey = loadedApiKeys[profileId]
        if (loadedKey != null) {
            return editedKey != loadedKey
        }
        if (profileId in persistedProfileIds) {
            return true
        }
        return editedKey.isNotEmpty()
    }

    private fun persistApiKeyChangesAsync(
        idsToRemove: Set<String>,
        keysToWrite: Map<String, String>,
    ) {
        // Snapshot immutable copies before dispatching off-EDT.
        val removeSnapshot = idsToRemove.toList()
        val writeSnapshot = keysToWrite.entries.map { it.key to it.value }

        ApplicationManager.getApplication().executeOnPooledThread {
            for (profileId in removeSnapshot) {
                try {
                    ApiKeyStore.removeApiKey(profileId)
                } catch (e: Exception) {
                    LOG.warn("Failed to remove API key for profile $profileId", e)
                }
            }
            for ((profileId, apiKey) in writeSnapshot) {
                try {
                    ApiKeyStore.setApiKey(profileId, apiKey.ifBlank { null })
                } catch (e: Exception) {
                    LOG.warn("Failed to save API key for profile $profileId", e)
                }
            }
        }
    }

    private inner class SetActiveProfileAction : DumbAwareAction(
        "设为当前激活",
        "将选中的模型配置设为当前激活",
        AllIcons.Actions.Checked,
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val selected = selectedProfile()
            e.presentation.isEnabled = selected != null && selected.id != draftActiveProfileId
        }

        override fun actionPerformed(e: AnActionEvent) {
            setSelectedProfileActive()
        }
    }

    private sealed interface FetchModelsResult {
        class Success(val models: List<String>) : FetchModelsResult
        class Failure(val errorMessage: String) : FetchModelsResult
    }

    companion object {
        private val LOG = Logger.getInstance(AiCommitSettingsPanel::class.java)
        private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        private const val API_KEY_PLACEHOLDER = "可留空以兼容本地 Ollama"
    }
}
