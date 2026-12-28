package com.github.blarc.ai.commits.intellij.plugin.settings.prompts

import com.github.blarc.ai.commits.intellij.plugin.*
import com.github.blarc.ai.commits.intellij.plugin.AICommitsBundle.message
import com.github.blarc.ai.commits.intellij.plugin.AICommitsVcsUtils.computeDiff
import com.github.blarc.ai.commits.intellij.plugin.AICommitsVcsUtils.getCommonBranch
import com.github.blarc.ai.commits.intellij.plugin.AICommitsVcsUtils.getPreviousCommitMessages
import com.github.blarc.ai.commits.intellij.plugin.AICommitsVcsUtils.getSelectedChangesInCommitToolWindow
import com.github.blarc.ai.commits.intellij.plugin.settings.AppSettings2
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import com.intellij.ui.table.TableView
import com.intellij.util.applyIf
import com.intellij.util.ui.ListTableModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ListSelectionModel.SINGLE_SELECTION
import kotlin.math.max

class PromptTable(private val cs: CoroutineScope) {
    private var prompts = AppSettings2.instance.prompts
    private val tableModel = createTableModel()

    val table = TableView(tableModel).apply {
        setShowColumns(true)
        setSelectionMode(SINGLE_SELECTION)

        columnModel.getColumn(0).preferredWidth = 150
        columnModel.getColumn(0).maxWidth = 250

        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent?) {
                if (e?.clickCount == 2) {
                    editPrompt()
                }
            }
        })
    }

    private fun createTableModel(): ListTableModel<Prompt> = ListTableModel(
        arrayOf(
            createColumn<Prompt, String>(message("settings.prompt.name")) { prompt -> prompt.name },
            createColumn(message("settings.prompt.description")) { prompt -> prompt.description },
        ),
        prompts.values.toList()
    )

    fun addPrompt(): Prompt? {
        val dialog = PromptDialog(prompts.keys.toSet(), cs)

        if (dialog.showAndGet()) {
            prompts = prompts.plus(dialog.prompt.name.lowercase() to dialog.prompt).toMutableMap()
            refreshTableModel()
            return dialog.prompt
        }
        return null
    }

    fun removePrompt(): Prompt? {
        val selectedPrompt = table.selectedObject ?: return null
        prompts = prompts.minus(selectedPrompt.name.lowercase()).toMutableMap()
        refreshTableModel()
        return selectedPrompt
    }

    fun editPrompt(): Pair<Prompt, Prompt>? {
        val selectedPrompt = table.selectedObject ?: return null
        val dialog = PromptDialog(prompts.keys.toSet(), cs, selectedPrompt.copy())

        if (dialog.showAndGet()) {
            prompts = prompts.minus(selectedPrompt.name.lowercase()).toMutableMap()
            prompts[dialog.prompt.name.lowercase()] = dialog.prompt
            refreshTableModel()
            return selectedPrompt to dialog.prompt
        }
        return null
    }

    private fun refreshTableModel() {
        tableModel.items = prompts.values.toList()
    }

    fun reset() {
        prompts = AppSettings2.instance.prompts
        refreshTableModel()
    }

    fun isModified() = prompts != AppSettings2.instance.prompts

    fun apply() {
        AppSettings2.instance.prompts = prompts
    }

    private class PromptDialog(val prompts: Set<String>, private val cs: CoroutineScope, val newPrompt: Prompt? = null) : DialogWrapper(true) {
        val prompt = newPrompt ?: Prompt("")
        val promptNameTextField = JBTextField()
        val promptDescriptionTextField = JBTextField()
        val promptNumberOfPreviousCommitsTextField = JBTextField()
        val promptHintTextField = JBTextField()
        val promptContentTextArea = JBTextArea()
        val promptPreviewTextArea = JBTextArea()
        var branch: String? = null
        lateinit var changes: List<Change>
        lateinit var diff: String
        lateinit var project: Project

        init {
            setSize(AppSettings2.instance.promptDialogWidth, AppSettings2.instance.promptDialogHeight)

            title = newPrompt?.let { message("settings.prompt.edit.title") } ?: message("settings.prompt.add.title")
            setOKButtonText(newPrompt?.let { message("actions.update") } ?: message("actions.add"))

            promptContentTextArea.wrapStyleWord = true
            promptContentTextArea.lineWrap = true
            promptContentTextArea.rows = 5
            promptContentTextArea.autoscrolls = false

            if (!prompt.canBeChanged) {
                isOKActionEnabled = false
                promptNameTextField.isEditable = false
                promptDescriptionTextField.isEditable = false
                promptContentTextArea.isEditable = false
            }

            promptPreviewTextArea.wrapStyleWord = true
            promptPreviewTextArea.lineWrap = true
            promptPreviewTextArea.isEditable = false
            promptPreviewTextArea.rows = 5
            promptPreviewTextArea.columns = 100
            promptPreviewTextArea.autoscrolls = false

            DataManager.getInstance().getDataContext(rootPane).getData(CommonDataKeys.PROJECT)?.let { project ->
                this.project = project
                getChangesAndSetPreview(project)
            }

            init()
        }

        override fun createCenterPanel() = panel {
            row(message("settings.prompt.name")) {
                cell(promptNameTextField)
                    .align(Align.FILL)
                    .bindText(prompt::name)
                    .applyIf(prompt.canBeChanged) { focused() }
                    .validationOnApply { notBlank(it.text) }
                    .applyIf(newPrompt == null) { validationOnApply { unique(it.text.lowercase(), prompts) } }
            }
            row(message("settings.prompt.description")) {
                cell(promptDescriptionTextField)
                    .align(Align.FILL)
                    .bindText(prompt::description)
                    .validationOnApply { notBlank(it.text) }
            }
            row(message("settings.prompt.numberOfPreviousCommits")) {
                cell(promptNumberOfPreviousCommitsTextField)
                    .bindIntText(prompt::numberOfPreviousCommits)
                    .validationOnApply { notBlank(it.text) }
                    .validationOnApply { isPositiveInt(it.text) }
                    .onChanged { setPreview(promptContentTextArea.text, promptHintTextField.text, it.text.toIntOrNull() ?: 0) }
                    .align(Align.FILL)
            }
            row(message("settings.prompt.hint")) {
                cell(promptHintTextField)
                    .align(Align.FILL)
                    .text("This is a hint.")
                    .onChanged { setPreview(promptContentTextArea.text, it.text, promptNumberOfPreviousCommitsTextField.text.toInt()) }
                    .comment(message("settings.prompt.hint.comment"))
            }
            row {
                label(message("settings.prompt.content"))
            }
            row {
                scrollCell(promptContentTextArea)
                    .bindText(prompt::content)
                    .validationOnApply { notBlank(it.text) }
                    .onChanged { setPreview(it.text, promptHintTextField.text, promptNumberOfPreviousCommitsTextField.text.toInt()) }
                    .align(Align.FILL)
            }.resizableRow()
            row {
                label("Preview")
            }
            row {
                scrollCell(promptPreviewTextArea)
                    .align(Align.FILL)
            }.resizableRow()
            row {
                comment(message("settings.prompt.comment"))
            }
        }.apply {
            // This listener saves the size of the dialog so the dialog size does not change when it's re-opened
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent?) {
                    AppSettings2.instance.promptDialogWidth = size.width
                    AppSettings2.instance.promptDialogHeight = size.height
                }
            })
        }

        private fun getChangesAndSetPreview(project: Project) = cs.launch(Dispatchers.IO + ModalityState.stateForComponent(rootPane).asContextElement()) {
            changes = withContext(Dispatchers.EDT) { getSelectedChangesInCommitToolWindow(project) }
                ?: ChangeListManager.getInstance(project).allChanges.toList()
            branch = getCommonBranch(changes, project)
            diff = computeDiff(changes, true, project)
            setPreview(prompt.content, promptHintTextField.text, prompt.numberOfPreviousCommits)
        }

        private fun setPreview(promptContent: String, hint: String, numberOfPreviousCommitMessages: Int) = cs.launch(Dispatchers.IO + ModalityState.stateForComponent(rootPane).asContextElement()) {
            val previousCommitMessages = getPreviousCommitMessages(numberOfPreviousCommitMessages, changes, project)
            val constructPrompt = AICommitsUtils.constructPrompt(promptContent, diff, branch, hint, previousCommitMessages, project)

            withContext(Dispatchers.EDT) {
                promptPreviewTextArea.text = constructPrompt.substring(0, constructPrompt.length.coerceAtMost(10000))
                promptPreviewTextArea.caretPosition = max(0, promptPreviewTextArea.caretPosition - 10)
            }
        }

    }
}
