package com.sickworm.intellij.jugg.ide.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStore
import com.sickworm.intellij.jugg.project.runtime.ManualSaveAssessment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Dimension
import java.util.Locale
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Prompts for an optional snapshot name while previewing slot replacement, LRU eviction,
 * and quota blocking before exporting the active compilation cache.
 */
class SaveCacheSnapshotDialog(
    dialogProject: Project,
    private val controller: JuggControlPanelController,
    dialogTitle: String = "Save cache snapshot",
    private val onManageSnapshots: (() -> Unit)? = null,
) : DialogWrapper(dialogProject, true) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var assessGeneration = 0L
    private var currentAssessJob: Job? = null

    private val nameField = JBTextField().apply {
        name = "saveCacheSnapshot.name"
        emptyText.text = "Optional name (leave blank for current branch slot)"
    }
    private val noticeView = JTextPane().apply {
        name = "saveCacheSnapshot.notice"
        contentType = "text/html"
        isEditable = false
        isOpaque = false
        isFocusable = false
        border = null
        font = JBLabel().font
        foreground = JBLabel().foreground
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
    }
    private val manageLink = ActionLink("Manage snapshots…") {
        onManageSnapshots?.invoke()
        refreshAssessment()
    }.apply {
        name = "saveCacheSnapshot.manage"
        isVisible = false
    }
    private val content = JPanel(BorderLayout(0, JBUI.scale(8)))

    val snapshotName: String?
        get() = nameField.text.trim().takeIf { it.isNotEmpty() }

    init {
        title = dialogTitle
        setOKButtonText("Save")

        val promptLabel = JBLabel("Optional snapshot name (protected from automatic eviction).").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        }
        val body = JPanel(VerticalLayout(JBUI.scale(8))).apply {
            isOpaque = false
            add(promptLabel)
            add(nameField)
            add(noticeView)
            add(manageLink)
        }
        content.preferredSize = Dimension(JBUI.scale(480), JBUI.scale(170))
        content.add(body, BorderLayout.CENTER)

        nameField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = refreshAssessment()
            override fun removeUpdate(e: DocumentEvent) = refreshAssessment()
            override fun changedUpdate(e: DocumentEvent) = refreshAssessment()
        })

        Disposer.register(disposable) {
            currentAssessJob?.cancel()
            scope.cancel()
        }

        init()
        isOKActionEnabled = false
        renderLoading()
        refreshAssessment()
    }

    override fun createCenterPanel(): JComponent = content

    override fun getPreferredFocusedComponent(): JComponent = nameField

    private fun refreshAssessment() {
        val generation = ++assessGeneration
        currentAssessJob?.cancel()
        val rawName = nameField.text.takeIf { it.isNotEmpty() }?.let {
            if (it.isBlank()) null else it
        }
        isOKActionEnabled = false
        renderLoading()

        currentAssessJob = scope.launch {
            val outcome: Pair<ManualSaveAssessment?, String?> = try {
                controller.assessCacheSnapshotSave(rawName) to null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to (e.message ?: e.javaClass.simpleName)
            }
            SwingUtilities.invokeLater {
                if (isDisposed || assessGeneration != generation) return@invokeLater
                val (assessment, errorMessage) = outcome
                if (assessment == null) {
                    renderError(errorMessage ?: "Unable to evaluate cache snapshot quota.")
                } else {
                    renderAssessment(assessment)
                }
            }
        }
    }

    private fun renderLoading() {
        val mutedColor = ColorUtil.toHtmlColor(UIUtil.getContextHelpForeground())
        noticeView.text = "<html><font color='$mutedColor'>Checking cache snapshot quota…</font></html>"
        manageLink.isVisible = false
    }

    private fun renderError(message: String) {
        val errorColor = ColorUtil.toHtmlColor(JBColor.RED)
        noticeView.text = "<html><font color='$errorColor'>${escapeHtml(message)}</font></html>"
        setOKButtonText("Save")
        isOKActionEnabled = false
        manageLink.isVisible = false
    }

    private fun renderAssessment(assessment: ManualSaveAssessment) {
        val warningColor = ColorUtil.toHtmlColor(WARNING_COLOR)
        val mutedColor = ColorUtil.toHtmlColor(UIUtil.getContextHelpForeground())

        if (!assessment.isExportable) {
            val reason = assessment.notExportableReason ?: "Current baseline cannot be saved right now."
            noticeView.text = "<html><font color='$warningColor'>${escapeHtml(reason)}</font></html>"
            setOKButtonText("Save")
            isOKActionEnabled = false
            manageLink.isVisible = false
            return
        }

        if (assessment.quotaBlocked) {
            val detail = escapeHtml(assessment.quotaBlockedReason ?: "quota exceeded")
            noticeView.text = "<html><font color='$warningColor'><b>Cache snapshot quota is full ($detail).</b> " +
                "Remove an older snapshot or increase the limit before saving.</font></html>"
            setOKButtonText("Save")
            isOKActionEnabled = false
            manageLink.isVisible = onManageSnapshots != null
            return
        }

        if (assessment.willEvictByCount || assessment.willEvictBySize) {
            val maxSizeText = formatGiB(assessment.maxTotalSizeBytes)
            val evictedCount = assessment.evictedSnapshotLabels.size
            val evictedPreview = assessment.evictedSnapshotLabels.take(3).joinToString(", ") { escapeHtml(it) }
            val overflow = if (evictedCount > 3) ", +${evictedCount - 3} more" else ""
            val replaceClause = when {
                evictedCount == 1 -> "Saving will remove the oldest snapshot (<code>$evictedPreview</code>)."
                evictedCount > 1 -> "Saving will remove $evictedCount oldest snapshots (<code>$evictedPreview</code>$overflow)."
                else -> "Saving will remove the oldest unprotected snapshot."
            }
            val header = when {
                assessment.willEvictByCount && assessment.willEvictBySize ->
                    "Cache snapshot limit reached (${assessment.currentProjectSnapshotCount}/${assessment.maxSnapshotsPerProject}) " +
                        "and total cache size exceeds $maxSizeText."
                assessment.willEvictByCount ->
                    "Cache snapshot limit reached (${assessment.currentProjectSnapshotCount}/${assessment.maxSnapshotsPerProject})."
                else ->
                    "Total cache snapshot size exceeds $maxSizeText."
            }
            noticeView.text = "<html><font color='$warningColor'><b>$header</b> $replaceClause</font></html>"
            setOKButtonText("Save and replace")
            isOKActionEnabled = true
            manageLink.isVisible = onManageSnapshots != null
            return
        }

        val usedText = CompileCacheSnapshotStore.formatBytes(assessment.currentGlobalSizeBytes)
        val maxSizeText = formatGiB(assessment.maxTotalSizeBytes)
        val body = if (assessment.willOverwriteExistingSlot) {
            val existing = assessment.existingSlotLabel?.let { " (<code>${escapeHtml(it)}</code>)" }.orEmpty()
            "Updates existing snapshot$existing. Project slots: ${assessment.currentProjectSnapshotCount}/${assessment.maxSnapshotsPerProject}."
        } else {
            "Project slots: ${assessment.currentProjectSnapshotCount}/${assessment.maxSnapshotsPerProject} · " +
                "Global size: $usedText / $maxSizeText."
        }
        noticeView.text = "<html><font color='$mutedColor'>$body</font></html>"
        setOKButtonText("Save")
        isOKActionEnabled = true
        manageLink.isVisible = false
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun formatGiB(bytes: Long): String {
        val gib = bytes.toDouble() / (1024L * 1024L * 1024L)
        return if (bytes % (1024L * 1024L * 1024L) == 0L) {
            "${bytes / (1024L * 1024L * 1024L)} GiB"
        } else {
            String.format(Locale.ROOT, "%.1f GiB", gib)
        }
    }

    companion object {
        private val WARNING_COLOR = JBColor(0xB35900, 0xE5C07B)
    }
}
