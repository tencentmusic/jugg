package com.sickworm.intellij.jugg.compiler

import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.ui.RunContentManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.android.tools.idea.run.IdeService
import com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import com.sickworm.intellij.jugg.deploy.instrument.InstrumentationEvent
import com.sickworm.intellij.jugg.deploy.run.JuggInstallSession
import com.sickworm.intellij.jugg.gradle.compile.IGradleCompileClient
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.bean.IProcessHandler
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.ide.logic.JuggRunningTask
import com.sickworm.intellij.jugg.ide.ui.BuildChangesConfirmDialog
import com.sickworm.intellij.jugg.ide.ui.CommonConfirmDialog
import com.sickworm.intellij.jugg.ide.ui.JuggCommonNotification
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanel
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.ide.ui.TooManyChangesConfirmDialog
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.project.dependency.DependencyChangeDialogHelper
import com.sickworm.intellij.jugg.project.dependency.DependencyDiffResultSet
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

open class JuggCompileUiHandler(
    private val project: Project,
    override var isForceGradleCompile: Boolean,
    override val isRpcMode: Boolean,
    private val juggGradleCompileOptions: JuggGradleCompileOptions,
    logger: Logger,
    override var processHandler: IProcessHandler = IProcessHandler.DEFAULT,
    override var progressIndicator: ProgressIndicator = DumbProgressIndicator.INSTANCE,
    override var testEventSinkFactory: ((String, Boolean) -> ((InstrumentationEvent) -> Unit)?)? = null,
    override val isSkipDeploy: Boolean = false,
    override val isAlwaysRestartApp: Boolean = false,
    override val isDebugRun: Boolean = false,
    override val targetDeviceSerial: String? = null,
    isGradleCacheRefreshRequested: Boolean = false,
    private val onEndListener: ((RunResult) -> Unit)? = null,
    private val userActions: JuggControlPanelController? = null,
) : CompileUiHandler {

    private val logger = logger.getInstance("JuggCompileUiHandler")
    final override var isGradleCacheRefreshRequested: Boolean = isGradleCacheRefreshRequested
        private set

    override val isCanceled: Boolean get() = progressIndicator.isCanceled || processHandler.isCanceled

    override fun createCompileStatusHolder(): CompileStatusHolder {
        return JuggCompileStatusHolder(processHandler, progressIndicator, logger)
    }

    override fun createOutputParser(): IGradleCompileClient.TerminalOutputListener {
        return GradleOutputParser(juggGradleCompileOptions, processHandler, progressIndicator, logger)
    }

    override fun confirmFallbackWhenNoFileChanges(): ConfirmResult {
        isGradleCacheRefreshRequested = false
        if (isRpcMode) {
            return ConfirmResult.NEGATIVE
        }
        // androidTest scenario: skip dialog, proceed without gradle fallback
        if (testEventSinkFactory != null) {
            return ConfirmResult.NEGATIVE
        }
        return recordConfirm(
            "Confirm fallback to Gradle",
            CommonConfirmDialog.showAndGetOrCancel(
                title = "Confirm fallback to Gradle",
                content = "No file changes, do you want to fallback to gradle?",
                okButtonText = "Fallback to Gradle",
                negativeButtonText = "Don't fallback",
                leftButtonText = "Cancel",
                checkBoxText = "Clean Gradle cache on fallback",
                checkBoxSelectionAction = { isGradleCacheRefreshRequested = it },
            ),
        )
    }

    override fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>): BuildChangesConfirmResult {
        if (isRpcMode) {
            return BuildChangesConfirmResult.FALLBACK
        }
        return recordConfirm("Build file changes", BuildChangesConfirmDialog.showAndGetResult(project, changedBuildFiles))
    }

    override fun confirmDependencyChanges(runResult: DependencyDiffResultSet?): ConfirmResult {
        if (isRpcMode) {
            return ConfirmResult.POSITIVE
        }
        return recordConfirm(
            "Dependency changes",
            DependencyChangeDialogHelper(logger).showChangeConfirmDialog(runResult?.diffResult, false),
        )
    }

    override fun confirmEmbeddedToApk(): ConfirmResult {
        if (isRpcMode) {
            return ConfirmResult.POSITIVE
        }
        return recordConfirm(
            "Embedded to APK is enabled",
            CommonConfirmDialog.showAndGetOrCancel(
                "Embedded to APK is enabled",
                "<html>Embedded to APK is enabled, which will cost more time to deploy.<br>Do you still need it?</html>",
                okButtonText = "Yes, embed to APK",
                negativeButtonText = "No, disable embedded mode",
            ),
        )
    }

    override fun confirmTooManyChanges(info: TooManyChangesInfo): TooManyChangesConfirmResult {
        if (isRpcMode || !JuggSettings.isConfirmFallbackWhenTooManyChanges) {
            return TooManyChangesConfirmResult.FALLBACK
        }
        return recordConfirm("Too many changes", TooManyChangesConfirmDialog.showAndGetResult(info))
    }

    override fun confirmBackupOnCompileCommandChange(
        info: CacheSwitchBackupPromptInfo,
    ): CacheSwitchBackupConfirmResult {
        if (isRpcMode) {
            return CacheSwitchBackupConfirmResult.SKIP
        }
        val actionTitle = if (info.isBranchChanged && !info.isCompileCommandChanged) {
            "Back up cache on branch switch"
        } else {
            "Back up cache on compile command change"
        }
        if (info.quotaBlocked) {
            if (userActions != null) {
                val confirm = CommonConfirmDialog.showAndGetOrCancel(
                    title = "Back up Jugg cache before switching",
                    content = buildSwitchBackupPromptHtml(info),
                    okButtonText = "Manage snapshots…",
                    negativeButtonText = "Skip backup",
                    leftButtonText = "Cancel",
                )
                recordConfirm(actionTitle, confirm)
                return when (confirm) {
                    ConfirmResult.POSITIVE -> {
                        openCacheSnapshotManagerModal()
                        CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE
                    }
                    ConfirmResult.NEGATIVE -> CacheSwitchBackupConfirmResult.SKIP
                    else -> CacheSwitchBackupConfirmResult.CANCEL
                }
            }
            val confirm = CommonConfirmDialog.showAndGetOrCancel(
                title = "Back up Jugg cache before switching",
                content = buildSwitchBackupPromptHtml(info),
                okButtonText = "Skip backup",
                negativeButtonText = "Cancel",
            )
            recordConfirm(actionTitle, confirm)
            return if (confirm == ConfirmResult.POSITIVE) {
                CacheSwitchBackupConfirmResult.SKIP
            } else {
                CacheSwitchBackupConfirmResult.CANCEL
            }
        }

        var rememberChoice = false
        val linkActions = if ((info.willEvictByCount || info.willEvictBySize) && userActions != null) {
            listOf(
                CommonConfirmDialog.CustomLinkAction("Manage snapshots…") { dialog ->
                    dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                },
            )
        } else {
            emptyList()
        }
        val confirm = CommonConfirmDialog.showAndGetOrCancel(
            title = "Back up Jugg cache before switching",
            content = buildSwitchBackupPromptHtml(info),
            okButtonText = "Back up",
            negativeButtonText = "Don't back up",
            leftButtonText = "Cancel",
            doNotAskAction = { rememberChoice = true },
            linkActions = linkActions,
            checkBoxText = "Remember my choice (can be changed in Settings)",
        )
        recordConfirm(actionTitle, confirm)
        val result = when (confirm) {
            ConfirmResult.POSITIVE -> CacheSwitchBackupConfirmResult.BACKUP
            ConfirmResult.NEGATIVE -> CacheSwitchBackupConfirmResult.SKIP
            ConfirmResult.LINK_ACTION -> {
                openCacheSnapshotManagerModal()
                CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE
            }
            else -> CacheSwitchBackupConfirmResult.CANCEL
        }
        if (rememberChoice && (result == CacheSwitchBackupConfirmResult.BACKUP || result == CacheSwitchBackupConfirmResult.SKIP)) {
            val nextPolicy = if (result == CacheSwitchBackupConfirmResult.BACKUP) {
                JuggSettings.CACHE_BACKUP_AUTO
            } else {
                JuggSettings.CACHE_BACKUP_NEVER
            }
            runCatching {
                JuggSettingsEditor().set("cacheBackupOnCompileCommandChange", nextPolicy)
                userActions?.refreshSettings()
            }.onFailure { e ->
                logger.warn("Failed to persist cacheBackupOnCompileCommandChange=$nextPolicy", e)
            }
        }
        return result
    }

    override fun notifyCacheBackupEvicted(
        savedLabel: String,
        evictedLabels: List<String>,
        currentCount: Int,
        maxCount: Int,
    ) {
        if (isRpcMode || evictedLabels.isEmpty()) return
        val evictedSummary = formatEvictedLabelsInline(evictedLabels)
        val content = "Backed up $savedLabel. Removed oldest cache: $evictedSummary (limit $currentCount/$maxCount)."
        userActions?.recordUserAction(content, "Cache snapshot replaced", JuggEvent.Status.SUCCEEDED)
        showCacheNotification(
            title = "Jugg cache backed up",
            content = content,
            type = NotificationType.INFORMATION,
        )
    }

    override fun notifyCacheBackupQuotaBlocked(
        reason: String,
        currentCount: Int,
        maxCount: Int,
    ) {
        if (isRpcMode) return
        val content = "Cache snapshot quota is full ($currentCount/$maxCount: $reason). " +
            "Remove an older snapshot or increase the limit in Settings to resume automatic backups."
        userActions?.recordUserAction(content, "Cache backup skipped", JuggEvent.Status.FAILED)
        showCacheNotification(
            title = "Jugg cache backup skipped",
            content = content,
            type = NotificationType.WARNING,
        )
    }

    private fun openCacheSnapshotManagerModal() {
        val controller = userActions ?: return
        ApplicationManager.getApplication().invokeAndWait {
            controller.openCacheSnapshotManager(allowSaveCurrent = false)
        }
    }

    private fun showCacheNotification(
        title: String,
        content: String,
        type: NotificationType,
    ) {
        val actions = buildList {
            if (userActions != null) {
                add("Manage snapshots" to { userActions.manageCacheSnapshots() })
            }
            add("Settings" to {
                if (userActions != null) {
                    userActions.openCacheSettings()
                } else {
                    JuggControlPanel.openSettings(project)
                }
            })
        }
        SwingUtilities.invokeLater {
            JuggCommonNotification(project).showWithActions(
                title = title,
                content = content,
                type = type,
                actions = actions,
            )
        }
    }

    private fun formatEvictedLabelsInline(labels: List<String>): String {
        val shown = labels.take(3).joinToString(", ")
        return if (labels.size > 3) "$shown (+${labels.size - 3} more)" else shown
    }

    override fun <T> runWithCacheProgress(title: String, action: (CacheProgressReporter) -> T): T {
        val app = ApplicationManager.getApplication()
        if (isRpcMode || app == null || app.isHeadlessEnvironment) {
            val directReporter = object : CacheProgressReporter {
                override val isCanceled: Boolean get() = this@JuggCompileUiHandler.isCanceled
                override fun update(text: String, fraction: Double?) {
                    updateIndicatorText(text)
                }
            }
            return action(directReporter)
        }

        val resultRef = AtomicReference<kotlin.Result<T>>()
        app.invokeAndWait {
            ProgressManager.getInstance().run(object : Task.Modal(project, title, true) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = false
                    val reporter = object : CacheProgressReporter {
                        override val isCanceled: Boolean
                            get() = indicator.isCanceled || this@JuggCompileUiHandler.isCanceled

                        override fun update(text: String, fraction: Double?) {
                            indicator.text = text
                            this@JuggCompileUiHandler.progressIndicator.text = text
                            if (fraction != null) {
                                indicator.isIndeterminate = false
                                indicator.fraction = fraction.coerceIn(0.0, 1.0)
                            }
                        }
                    }
                    try {
                        val value = action(reporter)
                        if (indicator.isCanceled) {
                            resultRef.set(kotlin.Result.failure(CancellationException("$title canceled.")))
                        } else {
                            resultRef.set(kotlin.Result.success(value))
                        }
                    } catch (_: ProcessCanceledException) {
                        resultRef.set(kotlin.Result.failure(CancellationException("$title canceled.")))
                    } catch (e: Throwable) {
                        resultRef.set(kotlin.Result.failure(e))
                    }
                }
            })
        }
        val outcome = resultRef.get() ?: throw CancellationException("$title canceled.")
        return outcome.getOrThrow()
    }

    override fun updateIndicatorText(text: String) {
        progressIndicator.text = text
    }

    override fun listenCancelAction(listener: (() -> Unit)?) {
        processHandler.cancelAction = listener
    }

    override fun notifyByBalloon(text: String) {
        JuggRunningTask.notifyByBalloon(project, text)
    }

    override fun notifyFallbackByBalloon(reason: String) {
        JuggRunningTask.notifyFallback(project, reason, logger)
    }

    override fun ensureRunWindowCreated() {
        SwingUtilities.invokeLater {
            val manager = RunContentManager.getInstance(project)
            val executor = DefaultRunExecutor.getRunExecutorInstance()
            runCatching {
                val method = manager.javaClass
                    .methods
                    .firstOrNull { method ->
                        method.name == "registerToolWindow" &&
                            method.parameterTypes.contentEquals(arrayOf(Executor::class.java))
                    }
                if (method == null) {
                    logger.warn("RunContentManager does not expose registerToolWindow.")
                } else {
                    method.invoke(manager, executor)
                }
            }.onFailure {
                logger.warn("Failed to create Run tool window without activation.", it)
            }
        }
    }

    override fun showRunWindow() {
        SwingUtilities.invokeLater {
            val toolWindowManager: ToolWindowManager = ToolWindowManager.getInstance(project)
            toolWindowManager.getToolWindow("Run")?.activate(null)
        }
    }

    override fun confirmDeployPrompt(message: String): JuggInstallSession.PromptAction {
        if (isRpcMode) {
            logger.warn("Deploy prompt: $message")
            logger.warn("Uninstall and reinstall automatically in MCP mode; application data will be removed.")
            return JuggInstallSession.PromptAction.UNINSTALL
        }
        if (JuggInstallSession.isVersionDowngrade(message)) {
            val result = CommonConfirmDialog.showAndGetOrCancel(
                title = "Install older APK",
                content = "<html>The device already has a newer version of this application.<br><br>" +
                    "Allow downgrade installs the older APK while keeping application data.<br>" +
                    "Android permits this for debuggable applications.<br><br>" +
                    "WARNING: Uninstall and reinstall will remove all application data!</html>",
                okButtonText = "Allow downgrade",
                negativeButtonText = "Cancel",
                leftButtonText = "Uninstall and reinstall",
            )
            return when (result) {
                ConfirmResult.POSITIVE -> JuggInstallSession.PromptAction.ALLOW_DOWNGRADE
                ConfirmResult.LEFT -> JuggInstallSession.PromptAction.UNINSTALL
                else -> JuggInstallSession.PromptAction.CANCEL
            }
        }
        return if (IdeService(project).prompt(message)) {
            JuggInstallSession.PromptAction.UNINSTALL
        } else {
            JuggInstallSession.PromptAction.CANCEL
        }
    }

    override fun onDeployUiMessage(message: String) {
        if (isRpcMode) {
            logger.info(message)
            return
        }
        processHandler.notifyTextAvailable("$message\n", ProcessOutputType.STDOUT)
    }

    override fun onEnd(runResult: RunResult) {
        onEndListener?.invoke(runResult)
    }

    override fun cancel() {
        return processHandler.detachProcess()
    }

    private data class CommandDiffResult(
        val previousHtml: String,
        val nextHtml: String,
        val singleSwitchedPreviousTask: String?,
    )

    private fun buildSwitchBackupPromptHtml(info: CacheSwitchBackupPromptInfo): String {
        val currentBranch = info.currentBranch?.let { escapeHtml(it) }
        val nextBranch = info.nextBranch?.let { escapeHtml(it) } ?: "detached HEAD"

        val accentColor = ColorUtil.toHtmlColor(JBColor(0x0066CC, 0x589DF6))
        val fallbackColor = ColorUtil.toHtmlColor(JBColor(0xB35900, 0xE5C07B))
        val restoreColor = ColorUtil.toHtmlColor(JBColor(0x1E7E34, 0x6AAB73))
        val mutedColor = ColorUtil.toHtmlColor(JBColor(0x6C707E, 0x868A91))
        val cardBgColor = ColorUtil.toHtmlColor(JBColor(0xEBECF0, 0x2B2D30))
        val cardBorderColor = ColorUtil.toHtmlColor(JBColor(0xD3D5DB, 0x393B40))

        fun accentCodeHtml(text: String): String = "<b><font color='$accentColor'><code>$text</code></font></b>"

        val isBranchMode = info.isBranchChanged && currentBranch != null
        val commandDiff = if (info.isCompileCommandChanged || !isBranchMode) {
            diffCompileCommand(
                previousCommand = info.currentCompileCommand,
                nextCommand = info.nextCompileCommand,
                mutedColor = mutedColor,
                accentColor = accentColor,
            )
        } else {
            null
        }
        val switchedPrevTask = commandDiff?.singleSwitchedPreviousTask?.let { escapeHtml(it) }

        val nextActionHtml = if (info.hasIncomingRecoveryCandidate) {
            val restorePhrase = if (isBranchMode) "restore its saved cache" else "restore saved cache"
            "Jugg will <b><font color='$restoreColor'>$restorePhrase</font></b>."
        } else {
            "Jugg will <b><font color='$fallbackColor'>fall back to Gradle</font></b>."
        }
        val headline = when {
            isBranchMode && info.isCompileCommandChanged ->
                "Branch (${accentCodeHtml(currentBranch!!)} → ${accentCodeHtml(nextBranch)}) and compile command changed. $nextActionHtml"
            isBranchMode ->
                "You switched branch (${accentCodeHtml(currentBranch!!)} → ${accentCodeHtml(nextBranch)}). $nextActionHtml"
            else ->
                "Compile command changed. $nextActionHtml"
        }
        val firstSuffix = if (info.hasIncomingRecoveryCandidate) " first" else ""
        val question = when {
            isBranchMode ->
                "Back up cache for ${accentCodeHtml(currentBranch!!)}$firstSuffix?"
            switchedPrevTask != null ->
                "Back up cache for ${accentCodeHtml(switchedPrevTask)}$firstSuffix?"
            else ->
                "Back up the previous cache$firstSuffix?"
        }
        val quotaWarning = buildQuotaWarningHtml(info, fallbackColor)

        return buildString {
            append("<html>")
            append("<p>").append(headline).append("</p>")
            if (commandDiff != null) {
                append("<table width='100%' cellspacing='0' cellpadding='0' ")
                append("style='background-color:").append(cardBgColor)
                append("; border:1px solid ").append(cardBorderColor).append(";'>")
                append("<tr>")
                append("<td valign='top' nowrap style='padding-top:6px; padding-right:12px; padding-bottom:3px; padding-left:10px;'>")
                append("<b><font color='").append(mutedColor).append("'>Previous</font></b>")
                append("</td>")
                append("<td valign='top' style='padding-top:6px; padding-right:10px; padding-bottom:3px; padding-left:0px;'>")
                append("<code>").append(commandDiff.previousHtml).append("</code>")
                append("</td>")
                append("</tr>")
                append("<tr>")
                append("<td valign='top' nowrap style='padding-top:2px; padding-right:12px; padding-bottom:6px; padding-left:10px;'>")
                append("<b><font color='").append(mutedColor).append("'>New</font></b>")
                append("</td>")
                append("<td valign='top' style='padding-top:2px; padding-right:10px; padding-bottom:6px; padding-left:0px;'>")
                append("<code>").append(commandDiff.nextHtml).append("</code>")
                append("</td>")
                append("</tr>")
                append("</table>")
            }
            append("<p>")
            append(question).append("<br>")
            append("<font color='").append(mutedColor).append("'>Next time you switch back, Jugg can restore it and skip Gradle.</font>")
            append("</p>")
            if (quotaWarning != null) {
                append("<p>").append(quotaWarning).append("</p>")
            }
            append("</html>")
        }
    }

    private fun diffCompileCommand(
        previousCommand: String,
        nextCommand: String,
        mutedColor: String,
        accentColor: String,
    ): CommandDiffResult {
        val prevTokens = previousCommand.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val nextTokens = nextCommand.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (prevTokens.isEmpty() || nextTokens.isEmpty()) {
            return CommandDiffResult(
                previousHtml = escapeHtml(previousCommand),
                nextHtml = escapeHtml(nextCommand),
                singleSwitchedPreviousTask = null,
            )
        }

        val m = prevTokens.size
        val n = nextTokens.size
        val lcs = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                lcs[i][j] = if (prevTokens[i] == nextTokens[j]) {
                    lcs[i + 1][j + 1] + 1
                } else {
                    maxOf(lcs[i + 1][j], lcs[i][j + 1])
                }
            }
        }

        val commonPrev = BooleanArray(m)
        val commonNext = BooleanArray(n)
        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                prevTokens[i] == nextTokens[j] -> {
                    commonPrev[i] = true
                    commonNext[j] = true
                    i++
                    j++
                }
                lcs[i + 1][j] >= lcs[i][j + 1] -> i++
                else -> j++
            }
        }

        fun renderTokens(tokens: List<String>, common: BooleanArray): String {
            return tokens.mapIndexed { idx, token ->
                val escaped = escapeHtml(token)
                if (common[idx]) {
                    "<font color='$mutedColor'>$escaped</font>"
                } else {
                    "<b><font color='$accentColor'>$escaped</font></b>"
                }
            }.joinToString(" ")
        }

        val diffPrev = prevTokens.filterIndexed { idx, _ -> !commonPrev[idx] }
        val diffNext = nextTokens.filterIndexed { idx, _ -> !commonNext[idx] }
        val singleSwitchedPreviousTask = if (
            diffPrev.size == 1 &&
            diffNext.size == 1 &&
            prevTokens.size == nextTokens.size &&
            !diffPrev[0].startsWith("-") &&
            !diffNext[0].startsWith("-") &&
            !isGradleWrapperToken(diffPrev[0]) &&
            !isGradleWrapperToken(diffNext[0]) &&
            diffPrev[0] != diffNext[0]
        ) {
            diffPrev[0]
        } else {
            null
        }

        return CommandDiffResult(
            previousHtml = renderTokens(prevTokens, commonPrev),
            nextHtml = renderTokens(nextTokens, commonNext),
            singleSwitchedPreviousTask = singleSwitchedPreviousTask,
        )
    }

    private fun isGradleWrapperToken(token: String): Boolean {
        val base = token.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
        return base == "gradlew" || base == "gradlew.bat" || base == "gradle" || base == "gradle.bat"
    }

    private fun buildQuotaWarningHtml(info: CacheSwitchBackupPromptInfo, warningColor: String): String? {
        val maxSizeText = formatGiB(info.maxTotalSizeBytes)
        if (info.quotaBlocked) {
            val detail = escapeHtml(info.quotaBlockedReason ?: "quota exceeded")
            return "<font color='$warningColor'><b>Cache snapshot quota is full ($detail).</b> " +
                "Remove an older snapshot or increase the limit in Settings to back up, or skip backup to continue.</font>"
        }
        if (!info.willEvictByCount && !info.willEvictBySize) {
            return null
        }
        val evictedCount = info.evictedSnapshotLabels.size
        val evictedList = info.evictedSnapshotLabels.take(3).joinToString(", ") { escapeHtml(it) }
        val overflow = if (evictedCount > 3) ", +${evictedCount - 3} more" else ""
        val replaceClause = when {
            evictedCount == 1 ->
                "Confirming will replace the oldest snapshot (<code>$evictedList</code>). Manage snapshots below or change the limit in Settings."
            evictedCount > 1 ->
                "Confirming will replace $evictedCount oldest snapshots (<code>$evictedList</code>$overflow). Manage snapshots below or change the limit in Settings."
            else ->
                "Confirming will replace the oldest snapshot. Manage snapshots below or change the limit in Settings."
        }
        val body = when {
            info.willEvictByCount && info.willEvictBySize ->
                "<b>Cache snapshot limit reached (${info.currentProjectSnapshotCount}/${info.maxSnapshotsPerProject}) " +
                    "and total cache size exceeds $maxSizeText.</b> $replaceClause"
            info.willEvictByCount ->
                "<b>Cache snapshot limit reached (${info.currentProjectSnapshotCount}/${info.maxSnapshotsPerProject}).</b> $replaceClause"
            else ->
                "<b>Total cache snapshot size exceeds $maxSizeText.</b> $replaceClause"
        }
        return "<font color='$warningColor'>$body</font>"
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

    private fun recordConfirm(title: String, result: ConfirmResult): ConfirmResult {
        val detail = when (result) {
            ConfirmResult.POSITIVE -> "confirmed"
            ConfirmResult.NEGATIVE -> "declined"
            ConfirmResult.CANCEL, ConfirmResult.LEFT -> "canceled"
            ConfirmResult.LINK_ACTION -> "link action"
            else -> result.name.lowercase()
        }
        val status = if (result.isCanceled || result == ConfirmResult.NEGATIVE) {
            JuggEvent.Status.CANCELED
        } else {
            JuggEvent.Status.SUCCEEDED
        }
        userActions?.recordUserAction(detail, title, status)
        return result
    }

    private fun recordConfirm(title: String, result: BuildChangesConfirmResult): BuildChangesConfirmResult {
        val detail = when (result) {
            BuildChangesConfirmResult.FIND_CHANGE -> "find change"
            BuildChangesConfirmResult.IGNORE_CHANGE -> "ignore"
            BuildChangesConfirmResult.FALLBACK -> "fallback"
            BuildChangesConfirmResult.CANCEL -> "canceled"
        }
        val status = if (result == BuildChangesConfirmResult.CANCEL) {
            JuggEvent.Status.CANCELED
        } else {
            JuggEvent.Status.SUCCEEDED
        }
        userActions?.recordUserAction(detail, title, status)
        return result
    }

    private fun recordConfirm(title: String, result: TooManyChangesConfirmResult): TooManyChangesConfirmResult {
        val detail = when (result) {
            TooManyChangesConfirmResult.FALLBACK -> "fallback"
            TooManyChangesConfirmResult.CONTINUE -> "continue"
            TooManyChangesConfirmResult.CANCEL -> "canceled"
        }
        val status = if (result == TooManyChangesConfirmResult.CANCEL) {
            JuggEvent.Status.CANCELED
        } else {
            JuggEvent.Status.SUCCEEDED
        }
        userActions?.recordUserAction(detail, title, status)
        return result
    }
}
