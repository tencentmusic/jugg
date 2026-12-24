package com.sickworm.intellij.jugg.ide.ui

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.sickworm.intellij.jugg.ide.bean.JuggSettingDefinition
import com.sickworm.intellij.jugg.project.runtime.CacheOperationResult
import com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStore
import com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshot
import com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.Rectangle
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SpinnerNumberModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Displays all saved compilation cache snapshots across repositories, calculates their actual
 * folder sizes asynchronously, and supports saving the current baseline, adjusting quota limits,
 * opening directories, and deleting unused snapshots safely.
 */
class CacheSnapshotManagerDialog(
    private val dialogProject: Project,
    private val controller: JuggControlPanelController,
    private val allowSaveCurrent: Boolean = true,
) : DialogWrapper(dialogProject, true) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loadGeneration = 0L
    private var currentLoadJob: Job? = null

    private var snapshotsRootDir: File? = null
    private var snapshots: List<ManagedCacheSnapshot> = emptyList()
    private var maxSnapshotsPerProject: Int = 3
    private var maxTotalSizeGiB: Int = 10
    private var indexError: String? = null
    private val measuredSizes = linkedMapOf<String, Long?>()
    private var pendingCleanupMeasuredBytes = 0L
    private var isLoadingInventory = true
    private var isCalculatingSizes = false
    private var isSaving = false
    private var isSyncingLimitControls = false
    private val deletingIds = mutableSetOf<String>()

    private val summaryLabel = JBLabel("Loading cache snapshots…").apply {
        name = "cacheSnapshots.summary"
        font = font.deriveFont(Font.BOLD)
    }
    private val openRootLink = ActionLink("Open snapshots folder") { openRootDirectory() }.apply {
        name = "cacheSnapshots.openRoot"
    }
    private val maxSnapshotsSpinner = JSpinner(SpinnerNumberModel(3, 1, 100, 1)).apply {
        name = "cacheSnapshots.maxPerProject"
    }
    private val maxSizeGiBSpinner = JSpinner(SpinnerNumberModel(10, 1, 1024, 1)).apply {
        name = "cacheSnapshots.maxSizeGiB"
    }
    private val indexErrorLabel = JBLabel().apply {
        name = "cacheSnapshots.indexError"
        foreground = WARNING_COLOR
        isVisible = false
    }
    private val searchField = JBTextField().apply {
        name = "cacheSnapshots.search"
        emptyText.text = "Filter by repository, branch, variant, or name"
    }
    private val saveButton = JButton("Save current…").apply {
        name = "cacheSnapshots.saveCurrent"
        isEnabled = allowSaveCurrent
        if (!allowSaveCurrent) {
            toolTipText = "Finish or cancel the active switch backup prompt before saving manually."
        }
    }
    private val refreshButton = JButton("Refresh").apply {
        name = "cacheSnapshots.refresh"
    }
    private val rowsContainer = ViewportWidthPanel(VerticalLayout(0)).apply {
        name = "cacheSnapshots.rows"
    }
    private val statusLabel = JBLabel(" ").apply {
        name = "cacheSnapshots.status"
    }
    private val rowSizeLabels = linkedMapOf<String, JBLabel>()
    private val rowDeleteButtons = linkedMapOf<String, JButton>()
    private val content = JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(8)))

    init {
        title = "Cache snapshots"
        setCancelButtonText("Close")
        content.preferredSize = JBUI.size(760, 480)

        val limitsPanel = JPanel(HorizontalLayout(JBUI.scale(8))).apply {
            isOpaque = false
            add(JBLabel("Max per project:").apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBUI.Fonts.smallFont()
            })
            add(maxSnapshotsSpinner)
            add(JBLabel("Max total (GiB):").apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBUI.Fonts.smallFont()
            })
            add(maxSizeGiBSpinner)
        }

        val topPanel = JPanel(VerticalLayout(JBUI.scale(8))).apply {
            add(JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
                isOpaque = false
                add(summaryLabel, BorderLayout.CENTER)
                add(openRootLink, BorderLayout.EAST)
            })
            add(limitsPanel)
            add(indexErrorLabel)
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(searchField, BorderLayout.CENTER)
                add(JPanel(HorizontalLayout(JBUI.scale(6))).apply {
                    isOpaque = false
                    add(saveButton)
                    add(refreshButton)
                }, BorderLayout.EAST)
            })
        }

        maxSnapshotsSpinner.addChangeListener {
            if (!isSyncingLimitControls) {
                val value = (maxSnapshotsSpinner.value as? Number)?.toInt() ?: return@addChangeListener
                val definition = JuggSettingDefinition.find("maxCacheSnapshotsPerProject")
                maxSnapshotsPerProject = value.coerceAtLeast(1)
                controller.updateSettingValue(definition.key, definition.label, maxSnapshotsPerProject.toString())
                updateSummary()
                renderRows()
            }
        }
        maxSizeGiBSpinner.addChangeListener {
            if (!isSyncingLimitControls) {
                val value = (maxSizeGiBSpinner.value as? Number)?.toInt() ?: return@addChangeListener
                val definition = JuggSettingDefinition.find("maxCacheSnapshotSizeGiB")
                maxTotalSizeGiB = value.coerceAtLeast(1)
                controller.updateSettingValue(definition.key, definition.label, maxTotalSizeGiB.toString())
                updateSummary()
            }
        }

        val scrollPane = JBScrollPane(rowsContainer).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            border = BorderFactory.createLineBorder(JBColor.border())
        }

        content.add(topPanel, BorderLayout.NORTH)
        content.add(scrollPane, BorderLayout.CENTER)
        content.add(statusLabel, BorderLayout.SOUTH)

        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = renderRows()
            override fun removeUpdate(e: DocumentEvent) = renderRows()
            override fun changedUpdate(e: DocumentEvent) = renderRows()
        })
        saveButton.addActionListener { promptAndSaveCurrent() }
        refreshButton.addActionListener { reload() }

        Disposer.register(disposable) {
            currentLoadJob?.cancel()
            scope.cancel()
        }

        init()
        reload()
    }

    override fun createCenterPanel(): JComponent = content

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun getPreferredFocusedComponent(): JComponent = searchField

    private fun reload() {
        val generation = ++loadGeneration
        currentLoadJob?.cancel()
        isLoadingInventory = true
        isCalculatingSizes = false
        measuredSizes.clear()
        pendingCleanupMeasuredBytes = 0L
        refreshButton.isEnabled = false
        updateSummary()
        renderRows()

        currentLoadJob = scope.launch {
            val loaded = try {
                controller.loadCacheSnapshotInventory()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                postOnEdt(generation) {
                    isLoadingInventory = false
                    refreshButton.isEnabled = true
                    setStatus("Failed to load cache snapshots: ${e.message ?: e.javaClass.simpleName}", isError = true)
                    updateSummary()
                    renderRows()
                }
                return@launch
            }

            val hasWorkToMeasure = loaded.snapshots.isNotEmpty() || loaded.pendingCleanupDirs.isNotEmpty()
            postOnEdt(generation) {
                applyLoadedInventory(loaded, hasWorkToMeasure)
            }

            if (!hasWorkToMeasure) return@launch

            for (snapshot in loaded.snapshots) {
                val measured = snapshot.snapshotDir?.let { dir ->
                    try {
                        runInterruptible(Dispatchers.IO) {
                            controller.measureCacheSnapshotDirBytes(dir)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                postOnEdt(generation) {
                    if (snapshots.any { it.id == snapshot.id }) {
                        measuredSizes[snapshot.id] = measured
                        updateRowSizeLabel(snapshot.id)
                        updateSummary()
                    }
                }
            }

            var pendingTotal = 0L
            for (pendingDir in loaded.pendingCleanupDirs) {
                pendingTotal += try {
                    runInterruptible(Dispatchers.IO) {
                        controller.measureCacheSnapshotDirBytes(pendingDir) ?: 0L
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0L
                }
            }
            val finalPendingTotal = pendingTotal
            postOnEdt(generation) {
                pendingCleanupMeasuredBytes = finalPendingTotal
                isCalculatingSizes = false
                updateSummary()
            }
        }
    }

    private fun applyLoadedInventory(loaded: ManagedCacheSnapshotInventory, calculating: Boolean) {
        snapshotsRootDir = loaded.snapshotsRootDir
        snapshots = loaded.snapshots
        maxSnapshotsPerProject = loaded.maxSnapshotsPerProject.coerceAtLeast(1)
        maxTotalSizeGiB = loaded.maxTotalSizeGiB.coerceAtLeast(1)
        indexError = loaded.indexError
        measuredSizes.clear()
        pendingCleanupMeasuredBytes = 0L
        isLoadingInventory = false
        isCalculatingSizes = calculating
        refreshButton.isEnabled = true
        isSyncingLimitControls = true
        maxSnapshotsSpinner.value = maxSnapshotsPerProject.coerceIn(1, 100)
        maxSizeGiBSpinner.value = maxTotalSizeGiB.coerceIn(1, 1024)
        isSyncingLimitControls = false
        indexErrorLabel.isVisible = loaded.indexError != null
        indexErrorLabel.text = loaded.indexError?.let { "Snapshot index error: $it" }.orEmpty()
        updateSummary()
        renderRows()
    }

    private fun promptAndSaveCurrent() {
        if (!allowSaveCurrent || isSaving) return
        val saveDialog = SaveCacheSnapshotDialog(
            dialogProject = dialogProject,
            controller = controller,
            dialogTitle = "Save cache snapshot",
            onManageSnapshots = null,
        )
        if (!saveDialog.showAndGet()) return
        val normalizedName = saveDialog.snapshotName

        isSaving = true
        saveButton.isEnabled = false
        saveButton.text = "Saving…"
        setStatus("Saving current compilation cache snapshot…", isError = false)

        scope.launch {
            val outcome: Pair<CacheOperationResult?, String?> = try {
                controller.saveCacheSnapshot(normalizedName) to null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to (e.message ?: e.javaClass.simpleName)
            }
            SwingUtilities.invokeLater {
                if (isDisposed) return@invokeLater
                isSaving = false
                saveButton.isEnabled = allowSaveCurrent
                saveButton.text = "Save current…"
                val (result, errorMessage) = outcome
                if (result == null) {
                    setStatus("Failed to save cache snapshot: $errorMessage", isError = true)
                } else {
                    val statusMessage = if (!result.isSuccess && result.reason == "quotaExceeded") {
                        "Cache snapshot quota is full. Delete an older snapshot or increase the limit above, then try again."
                    } else {
                        result.message
                    }
                    setStatus(statusMessage, isError = !result.isSuccess)
                    if (result.isSuccess) {
                        reload()
                    }
                }
            }
        }
    }

    private fun confirmAndDelete(snapshot: ManagedCacheSnapshot) {
        if (snapshot.id in deletingIds) return
        val label = snapshotDisplayTitle(snapshot)
        val protectedWarning = if (snapshot.isProtected) {
            "<br><b>This is a protected named snapshot.</b>"
        } else {
            ""
        }
        val confirmed = CommonConfirmDialog.showAndGetResult(
            title = "Delete cache snapshot",
            content = "<html>Delete cache snapshot <b>${escapeHtml(label)}</b> for <code>${escapeHtml(snapshot.projectDir)}</code>?$protectedWarning</html>",
            okButtonText = "Delete",
        )
        if (!confirmed) return

        deletingIds.add(snapshot.id)
        updateRowDeleteButton(snapshot.id)
        setStatus("Deleting snapshot ${snapshot.id}…", isError = false)

        scope.launch {
            val outcome: Pair<CacheOperationResult?, String?> = try {
                controller.dropCacheSnapshot(snapshot.id) to null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null to (e.message ?: e.javaClass.simpleName)
            }
            SwingUtilities.invokeLater {
                if (isDisposed) return@invokeLater
                deletingIds.remove(snapshot.id)
                val (result, errorMessage) = outcome
                if (result == null) {
                    updateRowDeleteButton(snapshot.id)
                    setStatus("Failed to delete snapshot ${snapshot.id}: $errorMessage", isError = true)
                } else if (result.isSuccess) {
                    snapshots = snapshots.filterNot { it.id == snapshot.id }
                    measuredSizes.remove(snapshot.id)
                    setStatus(result.message, isError = false)
                    updateSummary()
                    renderRows()
                } else {
                    updateRowDeleteButton(snapshot.id)
                    setStatus(result.message, isError = true)
                }
            }
        }
    }

    private fun openRootDirectory() {
        val dir = snapshotsRootDir
        if (dir == null || !dir.isDirectory) {
            setStatus("Snapshots folder has not been created yet.", isError = true)
            return
        }
        revealDirectory(dir)
    }

    private fun openSnapshotDirectory(snapshot: ManagedCacheSnapshot) {
        val dir = snapshot.snapshotDir
        if (dir == null || !dir.isDirectory) {
            setStatus("Snapshot folder does not exist on disk.", isError = true)
            return
        }
        revealDirectory(dir)
    }

    private fun revealDirectory(dir: File) {
        if (!RevealFileAction.isSupported()) {
            setStatus("Opening directories in the system file manager is not supported on this platform.", isError = true)
            return
        }
        try {
            RevealFileAction.openDirectory(dir)
            setStatus("Opened ${dir.absolutePath}", isError = false)
        } catch (e: Exception) {
            setStatus("Failed to open folder: ${e.message ?: e.javaClass.simpleName}", isError = true)
        }
    }

    private fun updateSummary() {
        if (isLoadingInventory) {
            summaryLabel.text = "Loading cache snapshots…"
            return
        }
        val currentProjectSnapshots = snapshots.filter { it.isCurrentProject }
        val currentProjectCount = currentProjectSnapshots.size
        val nextEvictId = nextEvictableSnapshotId()
        val projectQuotaSuffix = if (currentProjectCount >= maxSnapshotsPerProject && nextEvictId == null) {
            " (all protected)"
        } else {
            ""
        }
        val projectPart = "This project: $currentProjectCount/$maxSnapshotsPerProject$projectQuotaSuffix"

        val count = snapshots.size
        val repoCount = snapshots.map { it.projectDir }.toSet().size
        val countPart = if (count == 0) {
            "0 snapshots"
        } else {
            val snapWord = if (count == 1) "snapshot" else "snapshots"
            val repoWord = if (repoCount == 1) "repository" else "repositories"
            "$count $snapWord across $repoCount $repoWord"
        }

        val measuredTotalBytes = snapshots.sumOf { measuredSizes[it.id] ?: 0L } + pendingCleanupMeasuredBytes
        val sizePart = if (isCalculatingSizes) {
            if (measuredSizes.isEmpty()) {
                "Calculating size…"
            } else {
                "Calculating size… (${CompileCacheSnapshotStore.formatBytes(measuredTotalBytes)} so far)"
            }
        } else {
            val base = "Total size: ${CompileCacheSnapshotStore.formatBytes(measuredTotalBytes)} / $maxTotalSizeGiB GiB"
            if (pendingCleanupMeasuredBytes > 0L) {
                "$base (includes ${CompileCacheSnapshotStore.formatBytes(pendingCleanupMeasuredBytes)} pending cleanup)"
            } else {
                base
            }
        }
        summaryLabel.text = "$projectPart · $countPart · $sizePart"
    }

    private fun nextEvictableSnapshotId(): String? {
        val currentProjectSnapshots = snapshots.filter { it.isCurrentProject }
        if (currentProjectSnapshots.size < maxSnapshotsPerProject) return null
        return currentProjectSnapshots
            .filter { !it.isProtected }
            .minWithOrNull(compareBy<ManagedCacheSnapshot>({ it.lastUsedAt }, { it.savedAt }, { it.id }))
            ?.id
    }

    private fun renderRows() {
        rowsContainer.removeAll()
        rowSizeLabels.clear()
        rowDeleteButtons.clear()

        if (isLoadingInventory) {
            rowsContainer.add(emptyStateLabel("Loading cache snapshots…"))
            refreshRowsPanel()
            return
        }

        val query = searchField.text.trim().lowercase(Locale.ROOT)
        val visible = snapshots.filter { matchesQuery(it, query) }
        if (visible.isEmpty()) {
            val text = if (snapshots.isEmpty()) "No cache snapshots saved yet." else "No matching cache snapshots."
            rowsContainer.add(emptyStateLabel(text))
            refreshRowsPanel()
            return
        }

        val nextEvictId = nextEvictableSnapshotId()
        visible.forEachIndexed { index, snapshot ->
            rowsContainer.add(
                createSnapshotRow(
                    snapshot = snapshot,
                    isNextToEvict = snapshot.id == nextEvictId,
                    showBottomDivider = index < visible.lastIndex,
                ),
            )
        }
        refreshRowsPanel()
    }

    private fun createSnapshotRow(
        snapshot: ManagedCacheSnapshot,
        isNextToEvict: Boolean,
        showBottomDivider: Boolean,
    ): JComponent {
        val repoName = File(snapshot.projectDir).name.ifBlank { snapshot.projectDir }
        val titlePanel = JPanel(HorizontalLayout(JBUI.scale(6))).apply {
            isOpaque = false
            add(JBLabel(repoName).apply { font = font.deriveFont(Font.BOLD) })
            add(JBLabel("·").apply { foreground = UIUtil.getContextHelpForeground() })
            add(JBLabel(snapshotDisplayTitle(snapshot)))
            if (snapshot.isCurrentProject) {
                add(badgeLabel("Current"))
            }
            if (snapshot.isProtected) {
                add(badgeLabel("Protected"))
            }
            if (isNextToEvict) {
                add(badgeLabel("Next to evict", WARNING_COLOR).apply {
                    name = "cacheSnapshots.nextEvict.${snapshot.id}"
                    toolTipText = "Will be removed first when saving a new snapshot exceeds the project limit."
                })
            }
            if (!snapshot.projectExists) {
                add(badgeLabel("Repo missing", WARNING_COLOR))
            }
        }

        val metaText = buildString {
            append("${snapshot.appModuleName} · ${snapshot.buildVariant} (${snapshot.buildTarget})")
            append(" · Used ${formatTimestamp(snapshot.lastUsedAt)}")
            append(" · ${snapshot.projectDir}")
        }
        val subtitleLabel = JBLabel(metaText).apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        }

        val infoPanel = JPanel(VerticalLayout(JBUI.scale(2))).apply {
            isOpaque = false
            add(titlePanel)
            add(subtitleLabel)
            val branchText = snapshot.branchName ?: "detached@${snapshot.headCommit.take(8)}"
            toolTipText = "<html>" +
                "Repository: ${escapeHtml(snapshot.projectDir)}<br>" +
                "Branch: ${escapeHtml(branchText)}<br>" +
                "Command: ${escapeHtml(snapshot.compileCommand)}<br>" +
                "ID: ${escapeHtml(snapshot.id)}" +
                "</html>"
        }

        val sizeLabel = JBLabel(formatRowSize(snapshot.id), SwingConstants.RIGHT).apply {
            name = "cacheSnapshots.size.${snapshot.id}"
            foreground = UIUtil.getContextHelpForeground()
            font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.smallFont().size)
            preferredSize = Dimension(JBUI.scale(105), preferredSize.height)
        }
        rowSizeLabels[snapshot.id] = sizeLabel

        val openFolderLink = ActionLink("Open folder") { openSnapshotDirectory(snapshot) }.apply {
            name = "cacheSnapshots.open.${snapshot.id}"
            isEnabled = snapshot.snapshotDir != null
        }

        val isDeleting = snapshot.id in deletingIds
        val deleteButton = JButton(if (isDeleting) "Deleting…" else "Delete").apply {
            name = "cacheSnapshots.delete.${snapshot.id}"
            isEnabled = !isDeleting
            addActionListener { confirmAndDelete(snapshot) }
        }
        rowDeleteButtons[snapshot.id] = deleteButton

        val actionsPanel = JPanel(HorizontalLayout(JBUI.scale(10))).apply {
            isOpaque = false
            add(sizeLabel)
            add(openFolderLink)
            add(deleteButton)
        }

        return JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            isOpaque = false
            border = if (showBottomDivider) {
                BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()),
                    JBUI.Borders.empty(8, 10),
                )
            } else {
                JBUI.Borders.empty(8, 10)
            }
            add(infoPanel, BorderLayout.CENTER)
            add(actionsPanel, BorderLayout.EAST)
        }
    }

    private fun updateRowSizeLabel(snapshotId: String) {
        rowSizeLabels[snapshotId]?.text = formatRowSize(snapshotId)
    }

    private fun updateRowDeleteButton(snapshotId: String) {
        val button = rowDeleteButtons[snapshotId] ?: return
        val deleting = snapshotId in deletingIds
        button.isEnabled = !deleting
        button.text = if (deleting) "Deleting…" else "Delete"
    }

    private fun formatRowSize(snapshotId: String): String {
        if (!measuredSizes.containsKey(snapshotId)) {
            return if (isCalculatingSizes) "Calculating…" else "-"
        }
        val bytes = measuredSizes[snapshotId] ?: return "Unavailable"
        return CompileCacheSnapshotStore.formatBytes(bytes)
    }

    private fun snapshotDisplayTitle(snapshot: ManagedCacheSnapshot): String {
        val branch = snapshot.branchName ?: "detached@${snapshot.headCommit.take(8)}"
        return if (!snapshot.name.isNullOrBlank()) {
            "${snapshot.name} ($branch)"
        } else {
            branch
        }
    }

    private fun matchesQuery(snapshot: ManagedCacheSnapshot, query: String): Boolean {
        if (query.isEmpty()) return true
        return listOfNotNull(
            snapshot.projectDir,
            File(snapshot.projectDir).name,
            snapshot.branchName,
            snapshot.name,
            snapshot.appModuleName,
            snapshot.buildVariant,
            snapshot.buildTarget,
            snapshot.id,
        ).any { it.lowercase(Locale.ROOT).contains(query) }
    }

    private fun setStatus(message: String, isError: Boolean) {
        statusLabel.text = message.ifBlank { " " }
        statusLabel.foreground = if (isError) JBColor.RED else UIUtil.getContextHelpForeground()
    }

    private fun postOnEdt(expectedGeneration: Long, action: () -> Unit) {
        SwingUtilities.invokeLater {
            if (!isDisposed && loadGeneration == expectedGeneration) {
                action()
            }
        }
    }

    private fun refreshRowsPanel() {
        rowsContainer.revalidate()
        rowsContainer.repaint()
    }

    private fun emptyStateLabel(text: String): JComponent {
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(24, 12)
            add(JBLabel(text, SwingConstants.CENTER).apply {
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.CENTER)
        }
    }

    private fun badgeLabel(text: String, color: JBColor = JBColor.GRAY): JBLabel {
        return JBLabel("[$text]").apply {
            foreground = color
            font = JBUI.Fonts.smallFont()
        }
    }

    private fun formatTimestamp(epochMs: Long): String {
        if (epochMs <= 0L) return "-"
        return synchronized(TIMESTAMP_FORMAT) {
            TIMESTAMP_FORMAT.format(Date(epochMs))
        }
    }

    private fun escapeHtml(raw: String): String {
        return raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }

    private class ViewportWidthPanel(layout: java.awt.LayoutManager) : JPanel(layout), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)
        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int {
            return if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width
        }
        override fun getScrollableTracksViewportWidth(): Boolean = true
        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    companion object {
        private val WARNING_COLOR = JBColor(0xA67C00, 0xE5C07B)
        private val TIMESTAMP_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    }
}
