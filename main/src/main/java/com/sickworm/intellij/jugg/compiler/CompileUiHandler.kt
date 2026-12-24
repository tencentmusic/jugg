package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.progress.ProgressIndicator
import com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import com.sickworm.intellij.jugg.deploy.instrument.InstrumentationEvent
import com.sickworm.intellij.jugg.deploy.run.JuggInstallSession
import com.sickworm.intellij.jugg.gradle.compile.IGradleCompileClient
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.bean.IProcessHandler
import com.sickworm.intellij.jugg.project.dependency.DependencyDiffResultSet
import java.io.File

/**
 * Handle user interaction events
 */
interface CompileUiHandler {
    var isForceGradleCompile: Boolean
    val isSkipDeploy: Boolean
    /** When true, always restart app after deployment regardless of deploy type (HOT_FIX behavior). */
    val isAlwaysRestartApp: Boolean
    /** When true, app launch should wait for debugger before executing app code. */
    val isDebugRun: Boolean get() = false
    /** When true, the compile flow was triggered by MCP/RPC instead of an IDE Run action. */
    val isRpcMode: Boolean get() = false
    /** Optional request-scoped adb serial. Null preserves the Host's default device selection. */
    val targetDeviceSerial: String? get() = null
    val isGradleCacheRefreshRequested: Boolean get() = false
    val isCanceled: Boolean
    var processHandler: IProcessHandler // injected
    var progressIndicator: ProgressIndicator // injected
    var testEventSinkFactory: ((String, Boolean) -> ((InstrumentationEvent) -> Unit)?)?

    fun createCompileStatusHolder(): CompileStatusHolder
    fun createOutputParser(): IGradleCompileClient.TerminalOutputListener

    fun confirmFallbackWhenNoFileChanges(): ConfirmResult
    fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>): BuildChangesConfirmResult
    fun confirmDependencyChanges(runResult: DependencyDiffResultSet?): ConfirmResult
    fun confirmEmbeddedToApk(): ConfirmResult
    fun confirmTooManyChanges(info: TooManyChangesInfo): TooManyChangesConfirmResult =
        TooManyChangesConfirmResult.FALLBACK
    fun confirmBackupOnCompileCommandChange(info: CacheSwitchBackupPromptInfo): CacheSwitchBackupConfirmResult =
        CacheSwitchBackupConfirmResult.SKIP
    fun notifyCacheBackupEvicted(savedLabel: String, evictedLabels: List<String>, currentCount: Int, maxCount: Int) = Unit
    fun notifyCacheBackupQuotaBlocked(reason: String, currentCount: Int, maxCount: Int) = Unit
    fun <T> runWithCacheProgress(title: String, action: (CacheProgressReporter) -> T): T =
        action(CacheProgressReporter.NOOP)

    fun updateIndicatorText(text: String)
    fun listenCancelAction(listener: (() -> Unit)?)
    fun notifyByBalloon(text: String)
    fun notifyFallbackByBalloon(reason: String) {
        notifyByBalloon("Fallback to gradle compile. Reason: $reason")
    }
    /** Ensures the Run tool window infrastructure exists without requesting focus. */
    fun ensureRunWindowCreated()
    fun showRunWindow()

    fun confirmDeployPrompt(message: String): JuggInstallSession.PromptAction = JuggInstallSession.PromptAction.CANCEL
    /** Notifies consumers immediately before an incremental or Gradle compile path starts. */
    fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) = Unit
    fun onDeployUiMessage(message: String) = Unit

    fun onEnd(runResult: RunResult) = Unit

    fun cancel()

    companion object {
        val DEFAULT = object : CompileUiHandler {
            override var isForceGradleCompile: Boolean = false
            override val isSkipDeploy: Boolean = false
            override val isCanceled: Boolean = false
            override val isAlwaysRestartApp: Boolean = false
            override var processHandler: IProcessHandler = IProcessHandler.DEFAULT
            override var progressIndicator: ProgressIndicator = DumbProgressIndicator()
            override var testEventSinkFactory: ((String, Boolean) -> ((InstrumentationEvent) -> Unit)?)? = null

            override fun createCompileStatusHolder(): CompileStatusHolder = CompileStatusHolder.DEFAULT
            override fun createOutputParser(): IGradleCompileClient.TerminalOutputListener = IGradleCompileClient.TerminalOutputListener.DEFAULT

            override fun confirmFallbackWhenNoFileChanges() = ConfirmResult.NEGATIVE
            override fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>) = BuildChangesConfirmResult.FALLBACK
            override fun confirmDependencyChanges(runResult: DependencyDiffResultSet?) = ConfirmResult.POSITIVE
            override fun confirmEmbeddedToApk(): ConfirmResult = ConfirmResult.POSITIVE
            override fun confirmTooManyChanges(info: TooManyChangesInfo) = TooManyChangesConfirmResult.FALLBACK

            override fun updateIndicatorText(text: String) = Unit
            override fun listenCancelAction(listener: (() -> Unit)?) = Unit
            override fun notifyByBalloon(text: String) = Unit
            override fun ensureRunWindowCreated() = Unit
            override fun showRunWindow() = Unit

            override fun cancel() = Unit
        }
    }
}


/**
 * Get and notify the compile status
 */
interface CompileStatusHolder {

    val isShouldCancel: Boolean

    fun setCompileFiles(files: List<CompileFile>)

    fun onFilesCompiled(files: List<CompileFile>)

    fun cancel()

    companion object {
        val DEFAULT = object : CompileStatusHolder {
            override var isShouldCancel: Boolean = false
            override fun setCompileFiles(files: List<CompileFile>) = Unit
            override fun onFilesCompiled(files: List<CompileFile>) = Unit
            override fun cancel() {
                isShouldCancel = true
            }
        }
    }
}

/** Progress and cancellation bridge for long-running cache backup and restore operations. */
interface CacheProgressReporter {
    val isCanceled: Boolean get() = false

    fun update(text: String, fraction: Double? = null) = Unit

    companion object {
        val NOOP: CacheProgressReporter = object : CacheProgressReporter {}
    }
}

/** User choice for backing up the active baseline before switching branch or compile command in the IDE. */
enum class CacheSwitchBackupConfirmResult {
    BACKUP,
    SKIP,
    CANCEL,
    RETRY_AFTER_MANAGE,
}

/** Metadata rendered by the IDE confirmation dialog before switching branch or compile command. */
data class CacheSwitchBackupPromptInfo(
    val currentCompileCommand: String,
    val nextCompileCommand: String,
    val currentProjectSnapshotCount: Int,
    val maxSnapshotsPerProject: Int,
    val currentGlobalSizeBytes: Long,
    val maxTotalSizeBytes: Long,
    val estimatedBytes: Long,
    val willEvictByCount: Boolean,
    val willEvictBySize: Boolean,
    val evictedSnapshotLabels: List<String>,
    val quotaBlocked: Boolean,
    val quotaBlockedReason: String? = null,
    val currentBranch: String? = null,
    val nextBranch: String? = null,
    val isBranchChanged: Boolean = false,
    val isCompileCommandChanged: Boolean = true,
    val hasIncomingRecoveryCandidate: Boolean = false,
)
