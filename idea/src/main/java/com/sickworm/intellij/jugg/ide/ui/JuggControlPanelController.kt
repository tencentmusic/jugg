package com.sickworm.intellij.jugg.ide.ui

import com.intellij.execution.RunManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.deploy.CompatDeployHelper
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IdeaDeviceAdb
import com.sickworm.intellij.jugg.deploy.run.AsDeployerCompat
import com.sickworm.intellij.jugg.ide.JuggControlPanelHost
import com.sickworm.intellij.jugg.ide.SyncEvent
import com.sickworm.intellij.jugg.ide.bean.JuggSettingDefinition
import com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor
import kotlin.reflect.KProperty0
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.controlpanel.JuggControlPanelModel
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.runtime.CacheOperationResult
import com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory
import com.sickworm.intellij.jugg.project.runtime.ManualSaveAssessment
import com.sickworm.intellij.jugg.server.protocols.NotificationData
import com.sickworm.intellij.jugg.logger.getInstance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.SwingUtilities

/**
 * Coordinates real project facts, persisted settings, and control panel actions for one JuggManager.
 */
open class JuggControlPanelController(
    private val project: Project,
    private val manager: JuggManager,
    private val deployTargetManager: IDeployTargetManager,
    private val deployHistoryManager: IDeployHistoryManager,
    private val deployFileManager: DeployFileManager,
    private val logger: Logger,
) {
    val model = JuggControlPanelModel()
    private val userActionLogger = logger.getInstance(USER_ACTION_LOG_TAG)
    private var panel: JuggControlPanel? = null
    private var syncEventTaskId: String? = null
    private val deviceRefreshPending = AtomicBoolean()
    private val cacheBackupInProgress = AtomicBoolean()
    @Volatile private var isCleared = false

    open fun getPanel(page: String): JComponent {
        val currentPanel = panel ?: JuggControlPanel(project, model, this).also {
            panel = it
            Disposer.register(manager, it)
        }
        refresh()
        currentPanel.selectPage(page)
        return currentPanel
    }

    open fun refresh() {
        val configuration = RunManager.getInstance(project).selectedConfiguration?.name.orEmpty()
        val devices = model.snapshot().context.devices
        val changedFiles = deployFileManager.getUndeployedFiles().map { changedFile ->
            JuggEvent.ChangedFileSnapshot(
                category = when (changedFile.type) {
                    CompileFile.Type.BuildFile -> JuggEvent.ChangedFileCategory.BUILD
                    CompileFile.Type.Kotlin -> JuggEvent.ChangedFileCategory.KOTLIN
                    CompileFile.Type.Java -> JuggEvent.ChangedFileCategory.JAVA
                    CompileFile.Type.AndroidManifest -> JuggEvent.ChangedFileCategory.MANIFEST
                    CompileFile.Type.NativeLib,
                    CompileFile.Type.ExternalBuildSource -> JuggEvent.ChangedFileCategory.SO
                    CompileFile.Type.Resource -> JuggEvent.ChangedFileCategory.XML
                    else -> JuggEvent.ChangedFileCategory.OTHER
                },
                path = changedFile.file.name,
                absolutePath = changedFile.file.absolutePath,
                moduleName = changedFile.module.gradleModuleName ?: changedFile.module.name,
            )
        }.sortedWith(compareBy({ it.category.ordinal }, { it.moduleName }, { it.path }))
        val context = JuggControlPanelModel.Context(
            configuration = configuration,
            buildTarget = deployHistoryManager.getFullBuildInfo()?.buildTarget?.name.orEmpty(),
            packageName = deployTargetManager.getPackageNameOrNull().orEmpty(),
            devices = devices,
            changedFileCount = changedFiles.size,
            changedFiles = changedFiles,
            hasBaseline = deployHistoryManager.hasBeenFullCompiled,
            isHistoryAvailable = deployHistoryManager.isRecoverFeatureAvailable,
        )
        model.updateContext(context)
        model.updateSettings(currentSettings())
        model.updateHealth(buildHealth(context))
        refreshDevices()
    }

    fun manageFileChanges() {
        FileChangeManagerDialog(project, this).show()
    }

    open fun manageCacheSnapshots() {
        openCacheSnapshotManager(allowSaveCurrent = true)
    }

    open fun openCacheSnapshotManager(allowSaveCurrent: Boolean = true) {
        if (allowSaveCurrent) {
            recordUserAction("Manage cache snapshots")
        }
        CacheSnapshotManagerDialog(project, this, allowSaveCurrent = allowSaveCurrent).show()
    }

    open fun openCacheSettings() {
        JuggControlPanel.openSettings(project)
    }

    open fun assessCacheSnapshotSave(name: String?): ManualSaveAssessment = manager.assessCacheSnapshotSave(name)

    open fun backupCurrentCacheSnapshot() {
        if (isCleared || project.isDisposed || !manager.isActive) return
        if (!cacheBackupInProgress.compareAndSet(false, true)) {
            JuggCommonNotification(project).show(
                NotificationData("Cache snapshot backup in progress", "Please wait for the current snapshot backup to finish.", null, null, false),
            )
            return
        }
        val normalizedName = try {
            val saveDialog = SaveCacheSnapshotDialog(
                dialogProject = project,
                controller = this,
                dialogTitle = "Back up cache snapshot",
                onManageSnapshots = { openCacheSnapshotManager(allowSaveCurrent = false) },
            )
            if (!saveDialog.showAndGet()) {
                cacheBackupInProgress.set(false)
                return
            }
            saveDialog.snapshotName
        } catch (e: Exception) {
            cacheBackupInProgress.set(false)
            throw e
        }
        manager.launch(Dispatchers.IO) {
            val outcome: Pair<CacheOperationResult?, String?> = try {
                saveCacheSnapshot(normalizedName) to null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Back up cache snapshot failed", e)
                null to (e.message ?: e.javaClass.simpleName)
            } finally {
                cacheBackupInProgress.set(false)
            }
            SwingUtilities.invokeLater {
                if (isCleared || project.isDisposed) return@invokeLater
                val (result, errorMessage) = outcome
                if (result == null) {
                    CommonErrorDialog.show(project, "Back up cache snapshot failed", errorMessage.orEmpty())
                } else if (result.isSuccess) {
                    @Suppress("UNCHECKED_CAST")
                    val evictedLabels = (result.data["evictedSnapshotLabels"] as? List<*>)
                        ?.mapNotNull { it as? String }
                        .orEmpty()
                    if (evictedLabels.isNotEmpty()) {
                        JuggCommonNotification(project).showWithActions(
                            title = "Cache snapshot saved",
                            content = result.message,
                            type = NotificationType.INFORMATION,
                            actions = listOf(
                                "Manage snapshots" to { manageCacheSnapshots() },
                                "Settings" to { openCacheSettings() },
                            ),
                        )
                    } else {
                        JuggCommonNotification(project).show(
                            NotificationData("Cache snapshot saved", result.message, null, null, false),
                        )
                    }
                } else if (result.reason == "quotaExceeded") {
                    JuggCommonNotification(project).showWithActions(
                        title = "Cache snapshot backup failed",
                        content = "Cache snapshot quota is full. Remove an older snapshot or increase the limit in Settings.",
                        type = NotificationType.WARNING,
                        actions = listOf(
                            "Manage snapshots" to { manageCacheSnapshots() },
                            "Settings" to { openCacheSettings() },
                        ),
                    )
                } else {
                    CommonErrorDialog.show(project, "Back up cache snapshot failed", result.message)
                }
            }
        }
    }

    open fun loadCacheSnapshotInventory(): ManagedCacheSnapshotInventory = manager.loadCacheSnapshotInventory()

    open fun measureCacheSnapshotDirBytes(dir: File): Long? = manager.measureCacheSnapshotDirBytes(dir)

    open fun saveCacheSnapshot(name: String?): CacheOperationResult {
        val result = manager.saveCacheSnapshot(name)
        val detail = name?.takeIf { it.isNotBlank() }?.let { "$it (${result.outcome})" } ?: result.outcome
        emitUserAction(
            title = "Save cache snapshot",
            detail = detail,
            status = if (result.isSuccess) JuggEvent.Status.SUCCEEDED else JuggEvent.Status.FAILED,
        )
        return result
    }

    open fun dropCacheSnapshot(id: String): CacheOperationResult {
        val result = manager.dropCacheSnapshot(id)
        emitUserAction(
            title = "Delete cache snapshot",
            detail = "$id (${result.outcome})",
            status = if (result.isSuccess) JuggEvent.Status.SUCCEEDED else JuggEvent.Status.FAILED,
        )
        return result
    }

    fun fileChangeCandidates(): List<ChangedFile> = deployFileManager.getFileChangeCandidates()

    fun selectedFilePaths(): Set<String> = deployFileManager.getUndeployedFiles()
        .map { it.file.absolutePath }.toSet()

    fun applyFileSelection(candidates: List<ChangedFile>, selectedPaths: Set<String>): Boolean {
        if (!manager.applyFileSelection(candidates, selectedPaths)) return false
        refresh()
        return true
    }

    fun refreshFileChanges(onComplete: (Boolean) -> Unit) {
        manager.launch(Dispatchers.IO) {
            val success = try {
                manager.refreshFileChanges()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logger.warn("Refresh file changes failed", e)
                false
            }
            SwingUtilities.invokeLater {
                if (!isCleared && !project.isDisposed) {
                    refresh()
                    onComplete(success)
                }
            }
        }
    }

    open fun refreshSettings() {
        model.updateSettings(currentSettings())
        refreshDevices()
    }

    /** Queries devices outside the EDT because the IDE may wait for ADB initialization. */
    private fun refreshDevices() {
        if (isCleared || project.isDisposed || !manager.isActive ||
            !deviceRefreshPending.compareAndSet(false, true)
        ) return
        manager.launch(Dispatchers.IO) {
            val devices = readDeviceNames()
            val compatDevices = forceCompatDevices()
            SwingUtilities.invokeLater {
                if (isCleared || project.isDisposed || !manager.isActive) return@invokeLater
                val currentContext = model.snapshot().context
                val context = currentContext.copy(devices = devices ?: currentContext.devices)
                model.updateContext(context)
                model.updateSettings(currentSettings().copy(forceCompatDevices = compatDevices))
                model.updateHealth(buildHealth(context))
            }
        }.invokeOnCompletion { deviceRefreshPending.set(false) }
    }

    private fun readDeviceNames(): List<String>? {
        return try {
            deployTargetManager.getDeviceNameList()
                ?.split(",")
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                .orEmpty()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logger.warn("Refresh selected devices failed", e)
            null
        }
    }

    open fun updateSetting(setting: Setting, enabled: Boolean) {
        try {
            if (JuggSettingsEditor().setFromUi(setting.definition.key, enabled.toString())) {
                recordSettingChanged(setting.displayName, enabled)
            } else {
                recordUserAction("canceled", setting.displayName, JuggEvent.Status.CANCELED)
            }
        } catch (e: Exception) {
            logger.warn("Failed to update setting ${setting.definition.key}", e)
        } finally {
            model.updateSettings(currentSettings())
        }
    }

    open fun updateSettingValue(key: String, displayName: String, rawValue: String) {
        try {
            if (JuggSettingsEditor().setFromUi(key, rawValue)) {
                emitUserAction("Setting changed", "$displayName: $rawValue")
            } else {
                recordUserAction("canceled", displayName, JuggEvent.Status.CANCELED)
            }
        } catch (e: Exception) {
            logger.warn("Failed to update setting $key", e)
        } finally {
            model.updateSettings(currentSettings())
        }
    }

    open fun updateForceCompatDevice(displayName: String, enabled: Boolean) {
        val adb = try {
            deployTargetManager.getConnectedDevices()
                .map { IdeaDeviceAdb(it, logger) }
                .firstOrNull { it.displayName == displayName }
        } catch (e: Exception) {
            logger.warn("Update force compat device $displayName failed", e)
            refreshSettings()
            return
        }
        if (adb == null) {
            logger.debug("Skip force compat update because $displayName disconnected")
            refreshSettings()
            return
        }
        val helper = CompatDeployHelper(logger)
        if (helper.isForceCompatDevice(adb) == enabled) return
        helper.setForceCompatDevice(adb, enabled)
        refreshSettings()
        recordSettingChanged("Force use compat deploy for $displayName", enabled)
    }

    private fun recordSettingChanged(name: String, enabled: Boolean) {
        emitUserAction("Setting changed", "$name: ${if (enabled) "enabled" else "disabled"}")
    }

    open fun recordUserAction(
        action: String,
        title: String = "Action triggered",
        status: JuggEvent.Status = JuggEvent.Status.SUCCEEDED,
    ) {
        emitUserAction(title, action, status)
    }

    open fun fullGradleBuild() = manager.gradleCompile()

    open fun runRemoteCommand() = manager.runRemoteCommand()

    open fun restartApp() {
        recordUserAction("Restart app")
        val taskId = UUID.randomUUID().toString()
        recordEvent(taskId, JuggEvent.Category.APP, JuggEvent.Phase.LAUNCHING, JuggEvent.Status.STARTED, "Restart app started")
        try {
            AsDeployerCompat.getSelectedDevices(project)?.forEach(deployTargetManager::restartApp)
            recordEvent(taskId, JuggEvent.Category.APP, JuggEvent.Phase.COMPLETED, JuggEvent.Status.SUCCEEDED, "Restart app completed", isTerminal = true)
        } catch (e: Throwable) {
            recordEvent(taskId, JuggEvent.Category.APP, JuggEvent.Phase.COMPLETED, JuggEvent.Status.FAILED, "Restart app failed", e.message, true)
            throw e
        }
    }

    open fun cleanAndReinstall() {
        val confirmed = CommonConfirmDialog.showAndGetResult(
            title = "Clear app data",
            content = "<html>This will clear app data, compile any pending changes, and reinstall the app.<br>Are you sure you want to continue?</html>",
            okButtonText = "Clear app data",
        )
        recordUserAction(
            action = if (confirmed) "confirmed" else "canceled",
            title = "Clear app data confirmation",
            status = if (confirmed) JuggEvent.Status.SUCCEEDED else JuggEvent.Status.CANCELED,
        )
        if (confirmed) manager.cleanAndReinstall()
    }

    open fun resetJuggCache() = manager.resetJuggCache()

    open fun reportIssue() = manager.reportIssue()

    open fun askAi() = manager.askAi()

    open fun moveGlobalDirectory() = manager.moveGlobalDirectory()

    open fun installSkills() = manager.installSkills()

    open fun checkUpdates() = manager.checkUpdates()

    open fun setCustomServerUrl() = manager.setCustomServerUrl()

    open fun markAsProjectSyncedAndReInitCompiler() {
        val confirmed = CommonConfirmDialog.showAndGetResult(
            "Confirm mark as project synced and re-init compiler",
            "<html>This will reload project info and re-init, but dependencies won't update without sync.<br>Are you sure to continue?</html>"
        )
        recordUserAction(
            action = if (confirmed) "confirmed" else "canceled",
            title = "Mark as project synced",
            status = if (confirmed) JuggEvent.Status.SUCCEEDED else JuggEvent.Status.CANCELED,
        )
        if (confirmed) manager.markAsProjectSyncedAndReInitCompiler()
    }

    open fun markAsGradleCompiledAndReInitCompiler() {
        val confirmed = CommonConfirmDialog.showAndGetResult(
            "Confirm mark as Gradle compiled and re-init compiler",
            "<html>This will skip gradle compilation and re-init, but the behavior of Jugg may incorrect.<br>Are you sure to continue?</html>"
        )
        recordUserAction(
            action = if (confirmed) "confirmed" else "canceled",
            title = "Mark as Gradle compiled",
            status = if (confirmed) JuggEvent.Status.SUCCEEDED else JuggEvent.Status.CANCELED,
        )
        if (confirmed) manager.markAsGradleCompiledAndReInitCompiler()
    }

    fun recordSyncEvent(syncEvent: SyncEvent) {
        val taskId = when (syncEvent) {
            SyncEvent.STARTED -> UUID.randomUUID().toString().also { syncEventTaskId = it }
            else -> syncEventTaskId ?: UUID.randomUUID().toString()
        }
        val status = when (syncEvent) {
            SyncEvent.STARTED -> JuggEvent.Status.STARTED
            SyncEvent.SUCCEEDED -> JuggEvent.Status.SUCCEEDED
            SyncEvent.FAILED -> JuggEvent.Status.FAILED
            SyncEvent.SKIPPED -> JuggEvent.Status.SKIPPED
        }
        recordEvent(
            taskId = taskId,
            category = JuggEvent.Category.SYNC,
            phase = if (syncEvent == SyncEvent.STARTED) JuggEvent.Phase.PREPARING else JuggEvent.Phase.COMPLETED,
            status = status,
            title = "Gradle sync ${syncEvent.name.lowercase()}",
            isTerminal = syncEvent != SyncEvent.STARTED,
        )
        if (syncEvent != SyncEvent.STARTED) syncEventTaskId = null
    }

    fun onManagerReady() {
        try {
            JuggControlPanelHost.refresh(project)
        } catch (e: NoSuchMethodError) {
            // Older installed hosts cannot be replaced by a hot update.
            logger.warn("Control panel auto-refresh unavailable; restart IDE after installing the updated plugin.", e)
        }
    }

    fun clear() {
        isCleared = true
        panel = null
        JuggControlPanelHost.clear(project)
    }

    private fun currentSettings(): JuggControlPanelModel.Settings {
        return JuggControlPanelModel.Settings(
            confirmFallbackWhenNoFileChanges = JuggSettings.isConfirmFallbackWhenNoFileChanges,
            confirmFallbackWhenTooManyChanges = JuggSettings.isConfirmFallbackWhenTooManyChanges,
            alwaysRestartAppAfterDeployment = JuggSettings.isAlwaysRestartAppAfterDeployment,
            quickDeploy = JuggSettings.isEnableDirectOverlayDeploy,
            nativeSandboxDeploy = JuggSettings.isEnableNativeSandboxDeploy,
            autoFallbackAfterDeployFailure = JuggSettings.isAutoFallbackToGradleWhenDeployError,
            embedChangesIntoApk = JuggSettings.isEmbeddedToApk,
            useProjectKotlinCompiler = JuggSettings.isUseProjectKotlinCompiler,
            backupClasspath = JuggSettings.isEnableBackupClasspath,
            gradleCompileNoDaemon = JuggSettings.isGradleCompileNoDaemon,
            cacheBackupOnCompileCommandChange = JuggSettings.cacheBackupOnCompileCommandChange,
            maxCacheSnapshotsPerProject = JuggSettings.maxCacheSnapshotsPerProject,
            maxCacheSnapshotSizeGiB = JuggSettings.maxCacheSnapshotSizeGiB,
            isInjectGradleCompileEnabled = JuggSettings.isEnableInjectGradleCompile,
            canUseBackupClasspath = JuggSettings.isCanUseBackupClasspath,
            forceCompatDevices = model.snapshot().settings.forceCompatDevices,
        )
    }

    private fun forceCompatDevices(): List<JuggControlPanelModel.Settings.ForceCompatDevice> {
        if (!JuggSettings.isEnableInjectGradleCompile) return emptyList()
        return try {
            val helper = CompatDeployHelper(logger)
            deployTargetManager.getConnectedDevices().map {
                val adb = IdeaDeviceAdb(it, logger)
                JuggControlPanelModel.Settings.ForceCompatDevice(adb.displayName, helper.isForceCompatDevice(adb))
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logger.warn("Load force compat devices failed", e)
            emptyList()
        }
    }

    private fun buildHealth(context: JuggControlPanelModel.Context): List<JuggControlPanelModel.HealthItem> {
        return buildList {
            if (context.configuration.isEmpty()) add(JuggControlPanelModel.HealthItem(JuggEvent.Level.WARN, "No Jugg run configuration"))
            if (context.devices.isEmpty()) add(JuggControlPanelModel.HealthItem(JuggEvent.Level.WARN, "No selected device"))
            if (!context.hasBaseline) add(JuggControlPanelModel.HealthItem(JuggEvent.Level.WARN, "Run a full Gradle build to create a deploy baseline"))
            if (!context.isHistoryAvailable) add(JuggControlPanelModel.HealthItem(JuggEvent.Level.WARN, "Deploy history is unavailable"))
        }
    }

    private fun emitUserAction(
        title: String,
        detail: String,
        status: JuggEvent.Status = JuggEvent.Status.SUCCEEDED,
    ) {
        userActionLogger.info("$title: $detail")
        recordEvent(
            taskId = UUID.randomUUID().toString(),
            category = JuggEvent.Category.USER_ACTION,
            phase = JuggEvent.Phase.COMPLETED,
            status = status,
            title = title,
            detail = detail,
            isTerminal = true,
        )
    }

    private fun recordEvent(
        taskId: String,
        category: JuggEvent.Category,
        phase: JuggEvent.Phase,
        status: JuggEvent.Status,
        title: String,
        detail: String? = null,
        isTerminal: Boolean = false,
    ) {
        model.record(JuggEvent(
            taskId = taskId,
            source = JuggEvent.Source.IDE,
            category = category,
            phase = phase,
            status = status,
            level = if (status == JuggEvent.Status.FAILED) JuggEvent.Level.WARN else JuggEvent.Level.INFO,
            title = title,
            detail = detail,
            isTaskTerminal = isTerminal,
        ))
    }

    companion object {
        const val USER_ACTION_LOG_TAG = "UserAction"
    }

    /** Identifies the persisted Jugg switch edited by a control panel toggle. */
    enum class Setting(private val property: KProperty0<*>) {
        CONFIRM_FALLBACK(JuggSettings::isConfirmFallbackWhenNoFileChanges),
        CONFIRM_FALLBACK_WHEN_TOO_MANY_CHANGES(JuggSettings::isConfirmFallbackWhenTooManyChanges),
        ALWAYS_RESTART(JuggSettings::isAlwaysRestartAppAfterDeployment),
        QUICK_DEPLOY(JuggSettings::isEnableDirectOverlayDeploy),
        AUTO_FALLBACK(JuggSettings::isAutoFallbackToGradleWhenDeployError),
        EMBED_APK(JuggSettings::isEmbeddedToApk),
        PROJECT_KOTLIN(JuggSettings::isUseProjectKotlinCompiler),
        BACKUP_CLASSPATH(JuggSettings::isEnableBackupClasspath),
        SO_HOT_UPDATE(JuggSettings::isEnableNativeSandboxDeploy),
        GRADLE_COMPILE_NO_DAEMON(JuggSettings::isGradleCompileNoDaemon);

        val definition get() = JuggSettingDefinition.find(property.name)
        val displayName get() = definition.label
    }
}
