package com.sickworm.intellij.jugg.compiler

import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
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
        var rememberChoice = false
        val confirm = CommonConfirmDialog.showAndGetOrCancel(
            title = "Back up compilation cache before switching",
            content = buildSwitchBackupPromptHtml(info),
            okButtonText = "Back up and continue",
            negativeButtonText = "Continue without backup",
            leftButtonText = "Cancel",
            doNotAskAction = { rememberChoice = true },
            checkBoxText = "Remember my choice (can be changed in Settings)",
        )
        val actionTitle = if (info.isBranchChanged && !info.isCompileCommandChanged) {
            "Back up cache on branch switch"
        } else {
            "Back up cache on compile command change"
        }
        recordConfirm(actionTitle, confirm)
        val result = when (confirm) {
            ConfirmResult.POSITIVE -> CacheSwitchBackupConfirmResult.BACKUP
            ConfirmResult.NEGATIVE -> CacheSwitchBackupConfirmResult.SKIP
            else -> CacheSwitchBackupConfirmResult.CANCEL
        }
        if (rememberChoice && result != CacheSwitchBackupConfirmResult.CANCEL) {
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

    private fun buildSwitchBackupPromptHtml(info: CacheSwitchBackupPromptInfo): String {
        val currentCmd = escapeHtml(info.currentCompileCommand)
        val nextCmd = escapeHtml(info.nextCompileCommand)
        val currentBranch = info.currentBranch?.let { escapeHtml(it) }
        val nextBranch = info.nextBranch?.let { escapeHtml(it) } ?: "detached HEAD"
        val quotaWarning = buildQuotaWarningHtml(info)
        val headline = when {
            info.isBranchChanged && info.isCompileCommandChanged ->
                "Git branch and compile command changed. Back up the current baseline so switching back can reuse incremental compilation?"
            info.isBranchChanged ->
                "Git branch changed. Back up the current baseline so switching back can reuse incremental compilation?"
            else ->
                "Compile command changed. Back up the current baseline so switching back can reuse incremental compilation?"
        }
        return buildString {
            append("<html>")
            append("<p>").append(headline).append("</p>")
            append("<p>")
            if (info.isBranchChanged && currentBranch != null) {
                append("<b>Current branch:</b> <code>").append(currentBranch).append("</code><br>")
                append("<b>Next branch:</b> <code>").append(nextBranch).append("</code>")
                if (info.isCompileCommandChanged) {
                    append("<br>")
                }
            }
            if (info.isCompileCommandChanged || !info.isBranchChanged) {
                append("<b>Current:</b> <code>").append(currentCmd).append("</code><br>")
                append("<b>Next:</b> <code>").append(nextCmd).append("</code>")
            }
            append("</p>")
            if (quotaWarning != null) {
                append("<p>").append(quotaWarning).append("</p>")
            }
            append("</html>")
        }
    }

    private fun buildQuotaWarningHtml(info: CacheSwitchBackupPromptInfo): String? {
        val maxSizeText = formatGiB(info.maxTotalSizeBytes)
        if (info.quotaBlocked) {
            val detail = escapeHtml(info.quotaBlockedReason ?: "quota exceeded")
            return "<b>Note:</b> Cache snapshot quota is full ($detail). Backing up will be skipped unless you remove an older snapshot or increase the limit in Settings."
        }
        if (!info.willEvictByCount && !info.willEvictBySize) {
            return null
        }
        val evictedList = info.evictedSnapshotLabels.take(3).joinToString(", ") { escapeHtml(it) }
        val replaceClause = if (evictedList.isNotEmpty()) {
            "Confirming will replace the oldest snapshot ($evictedList). You can increase the limit in Settings."
        } else {
            "Confirming will replace the oldest snapshot. You can increase the limit in Settings."
        }
        return when {
            info.willEvictByCount && info.willEvictBySize ->
                "Cache snapshot limit reached (${info.currentProjectSnapshotCount}/${info.maxSnapshotsPerProject}) " +
                    "and total cache size exceeds $maxSizeText. $replaceClause"
            info.willEvictByCount ->
                "Cache snapshot limit reached (${info.currentProjectSnapshotCount}/${info.maxSnapshotsPerProject}). $replaceClause"
            else ->
                "Total cache snapshot size exceeds $maxSizeText. $replaceClause"
        }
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
