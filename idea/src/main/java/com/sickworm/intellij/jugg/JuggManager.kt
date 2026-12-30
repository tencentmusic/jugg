package com.sickworm.intellij.jugg

import com.sickworm.intellij.jugg.ide.ui.DirectorySelector
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalDirectoryMigration
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.intellij.ide.actions.RevealFileAction
import com.intellij.execution.Executor
import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.impl.EditConfigurationsDialog
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationGroup
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.sickworm.intellij.jugg.compiler.*
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.IdeaCompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.context.IdeaProjectModelSource
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.deploy.*
import com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStore
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.run.*
import com.sickworm.intellij.jugg.deploy.run.instrument.LibraryTestApkBackfillHelper
import com.sickworm.intellij.jugg.ide.*
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.project.runtime.JuggSettingsProjectEffects
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ai.skills.JuggCliAutoUpdater
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.ide.e2e.IdeE2eServer
import com.sickworm.intellij.jugg.ide.logic.*
import com.sickworm.intellij.jugg.ide.ui.CheckUpdateHandler
import com.sickworm.intellij.jugg.ide.ui.CheckUpdatesProgressDialog
import com.sickworm.intellij.jugg.ide.ui.CommonConfirmDialog
import com.sickworm.intellij.jugg.ide.ui.InstallJuggSkillsDialog
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.ide.ui.ReportIssueDialog
import com.sickworm.intellij.jugg.ide.ui.ReportIssueProgressDialog
import com.sickworm.intellij.jugg.ide.ui.ReportIssueResultDialog
import com.sickworm.intellij.jugg.gradle.compile.CopyGeneratedSourceHelper
import com.sickworm.intellij.jugg.gradle.compile.LocalGradleCompileClient
import com.sickworm.intellij.jugg.ide.ui.RemoteCommandDialog
import com.sickworm.intellij.jugg.loader.JuggInitializer
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.logger.TimeLogger
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.ai.mcp.*
import com.sickworm.intellij.jugg.diagnostics.AskAiInvestigation
import com.sickworm.intellij.jugg.diagnostics.IssueReportBundleBuilder
import com.sickworm.intellij.jugg.diagnostics.IssueReportBundle
import com.sickworm.intellij.jugg.diagnostics.IssueReportUploader
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.gradle.compile.isChild
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.*
import com.sickworm.intellij.jugg.project.change.FileChangeManager
import com.sickworm.intellij.jugg.project.change.FileChangeResult
import com.sickworm.intellij.jugg.project.change.FileChangeSource
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.change.IFileChangeMonitor
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import com.sickworm.intellij.jugg.project.change.IdeaFileChangeMonitor
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.dependency.create
import com.sickworm.intellij.jugg.project.info.ProjectInfoReader
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.CacheOperationResult
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.CompileCacheCopier
import com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStore
import com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory
import com.sickworm.intellij.jugg.project.runtime.ICompileCacheHostBridge
import com.sickworm.intellij.jugg.project.runtime.ILiveCacheSourceHost
import com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationManager
import com.sickworm.intellij.jugg.project.runtime.IdeaRunConfigManager
import com.sickworm.intellij.jugg.project.runtime.LiveCacheSourceState
import com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigManager
import com.sickworm.intellij.jugg.project.runtime.ProjectDirNormalizer
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.project.runtime.WorktreeRunConfigurationMigrationResult
import com.sickworm.intellij.jugg.project.runtime.migrateLegacyJuggSettings
import com.sickworm.intellij.jugg.server.IdeaHotUpdateCoordinator
import com.sickworm.intellij.jugg.server.JuggServer
import com.sickworm.intellij.jugg.runtime.HostTaskExecutor
import com.sickworm.intellij.jugg.server.PublicUpdateChecker
import com.sickworm.intellij.jugg.server.PublicUpdateInstaller
import kotlinx.coroutines.*
import org.jetbrains.annotations.TestOnly
import java.io.File
import java.lang.Runnable
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.system.measureTimeMillis


class JuggManager @TestOnly constructor(
    val project: Project,
    private val pathManager: JuggPathManager,
    private val coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    private val logger: Logger = JuggLogger.getInstance(project, "JuggManager"),
    private val runtimeInfo: RuntimeInfo = PlatformApi.getRuntimeInfo(),
    private val juggServer: JuggServer = JuggServer(project.name, pathManager, coroutineScope, runtimeInfo, logger),
    private val fileChangesHandler: IFileChangesHandler = FileChangesHandler(pathManager.projectDir, pathManager.juggRootDir, JuggLogger.getInstance(project, "FileChangesHandler")),
    private val fileChangesDetector: IFileChangeMonitor = IdeaFileChangeMonitor(project, pathManager.projectDir),
    private val deployHistoryManager: IDeployHistoryManager = DeployHistoryManager(pathManager, fileChangesHandler, JuggLogger.getInstance(project, "DeployHistoryManager")),
    private val deployTargetManager: IDeployTargetManager = DeployTargetManager(project),
    private val deployStateManager: IDeployStateManager = DeployStateManager(deployTargetManager, deployHistoryManager, IdeaHostDeployStateResolver(project), JuggLogger.getInstance(project, "DeployStateManager")),
    private val hostTaskExecutor: HostTaskExecutor = HostTaskExecutor(project),
    private val taskRunnerManager: TaskRunnerManager = TaskRunnerManager(logger, deployStateManager, juggServer, hostTaskExecutor, pathManager, runtimeInfo.runtimeType, runtimeInfo.runtimeVersion, coroutineScope),
    private val ideaHotUpdateCoordinator: IdeaHotUpdateCoordinator = IdeaHotUpdateCoordinator(juggServer, logger),
    private val deploymentService: JuggDeploymentService = JuggDeploymentService(
        pathManager, JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, taskRunnerManager), AsDeployerCompat),
    private val customCompilerManager: CustomCompilerManager = CustomCompilerManager(pathManager.projectDir, pathManager.customCompilerDir, juggServer, logger),
    private val deployFileManager: DeployFileManager = DeployFileManager(pathManager, taskRunnerManager, JuggLogger.getInstance(project, "DeployFileManager")),
    private val compileEnvironmentSource: IdeaCompileEnvironmentSource = IdeaCompileEnvironmentSource(project),
    private val projectModelSource: IdeaProjectModelSource = IdeaProjectModelSource(project, pathManager, logger = JuggLogger.getInstance(project, "IdeaProjectModelSource")),
    private val compileContextManager: CompileContextManager = CompileContextManager(pathManager, projectModelSource, deployFileManager, deployHistoryManager, customCompilerManager, compileEnvironmentSource, ICompileContext.Scene.IDE, JuggLogger.getInstance(project, "CompileContextManager")),
    private val juggRunningTaskStatusManager: IJuggRunningTaskStatusManager = JuggRunningTaskStatusManager(),
    private val dependencyChangeManager: IDependencyChangeManager = IDependencyChangeManager.create(JuggLogger.getInstance(project, "DependencyChangeManager")),
    private val gradleProjectInfoLocalFetchManager: GradleProjectInfoLocalFetchManager = GradleProjectInfoLocalFetchManager(pathManager, compileContextManager, taskRunnerManager, dependencyChangeManager, deployHistoryManager, compileEnvironmentSource, logger),
    private val gitFileChangesDetector: GitFileChangesDetector = GitFileChangesDetector(deployHistoryManager, deployFileManager, taskRunnerManager, logger),
    private val fileChangeManager: FileChangeManager = FileChangeManager(fileChangesHandler, deployFileManager, dependencyChangeManager, gitFileChangesDetector, deployStateManager, taskRunnerManager, JuggLogger.getInstance(project, "FileChangeManager")),
    private val juggDeployerHelper: JuggDeployerHelper = JuggDeployerHelper(
        deployTargetManager = deployTargetManager,
        deployFileManager = deployFileManager,
        deployHistoryManager = deployHistoryManager,
        deployStateManager = deployStateManager,
        dependencyChangeManager = dependencyChangeManager,
        juggRunningTaskStatusManager = juggRunningTaskStatusManager,
        compileContextManager = compileContextManager,
        juggServer = juggServer,
        taskRunnerManager = taskRunnerManager,
        logger = JuggLogger.getInstance(project, "JuggDeployerHelper"),
        libraryTestApkBackfillHelper = LibraryTestApkBackfillHelper(
            pathManager = pathManager,
            deployHistoryManager = deployHistoryManager,
            compileContextManager = compileContextManager,
            compileClientFactory = {
                LocalGradleCompileClient(
                    pathManager.projectDir,
                    pathManager.localClasspathStoragePathManager.classpathDir,
                    compileEnvironmentSource.buildCompileEnv(logger),
                    logger,
                )
            },
            logger = logger,
            onApksBackfilled = { apks ->
                deployTargetManager.setApks(apks)
                deployFileManager.updateApks(apks)
            },
        ),
        deploymentService = deploymentService,
        environment = IdeaDeployEnvironment(project, AsDeployerCompat, compileContextManager),
    ),
    private val juggCompilerHelper: JuggCompilerHelper = JuggCompilerHelper(pathManager, juggServer, deployTargetManager, deployStateManager, deployFileManager, deployHistoryManager, juggRunningTaskStatusManager, compileContextManager, fileChangesHandler, dependencyChangeManager, gradleProjectInfoLocalFetchManager, compileEnvironmentSource, gitFileChangesDetector, taskRunnerManager, JuggLogger.getInstance(project, "JuggCompilerHelper")),
    private val projectCustomConfigManager: ProjectCustomConfigManager = ProjectCustomConfigManager(pathManager.configDir, JuggLogger.getInstance(project, "ProjectCustomConfigManager"), juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager),
    private val ideSyncProblemResolver: IdeSyncProblemResolver = IdeSyncProblemResolver(project),
    private val runManager: RunManager = RunManager.getInstance(project),
) : IJuggManagerCaller, Disposable, CoroutineScope by coroutineScope {

    companion object {
        private const val MAX_RUN_CONFIG_RETRIES = 7
        private const val RUN_CONFIG_RETRY_BASE_DELAY_MS = 2000L
    }

    private val controlPanelController = JuggControlPanelController(
        project = project,
        manager = this,
        deployTargetManager = deployTargetManager,
        deployHistoryManager = deployHistoryManager,
        deployFileManager = deployFileManager,
        logger = logger.getInstance("JuggControlPanelController"),
    )
    private val askAiInvestigation = AskAiInvestigation(project, pathManager, deployTargetManager,
        compileContextManager, deployFileManager, deployHistoryManager, taskRunnerManager, juggServer,
        controlPanelController, logger.getInstance("AskAiInvestigation"))
    private val juggConfigurationRunner: JuggConfigurationRunner = JuggConfigurationRunner(project, pathManager,
        deployHistoryManager, juggRunningTaskStatusManager,
        JuggRunningTaskCreator(), gitFileChangesDetector,
        logger, controlPanelController, askAiInvestigation)
    private val apkExporter = IncrementalApkExporter(
        pathManager = pathManager,
        deployFileManager = deployFileManager,
        deployHistoryManager = deployHistoryManager,
        compileContextManager = compileContextManager,
        juggConfigurationRunner = juggConfigurationRunner,
        fileChangeManager = fileChangeManager,
        logger = logger.getInstance("IncrementalApkExporter"),
    )
    private val exportIncrementalApkHelper = ExportIncrementalApkHelper(
        project = project,
        taskRunnerManager = taskRunnerManager,
        apkExporter = apkExporter,
        recoverAfterRuntimeOwnerChange = ::recoverAfterRuntimeOwnerChange,
        logger = logger.getInstance("ExportIncrementalApkHelper"),
    )
    private val forceGradleCompileHelper: ForceGradleCompileHelper = IdeaForceGradleCompileHelper(project, juggConfigurationRunner,
        deployFileManager, taskRunnerManager,
        compileContextManager, logger, controlPanelController, pathManager, deployHistoryManager, exportIncrementalApkHelper)
    private val cliRunConfigurationStore = CliRunConfigurationStore(pathManager)
    private val ideaCliRunConfigurationManager = IdeaCliRunConfigurationManager(
        runManager,
        compileContextManager,
        cliRunConfigurationStore,
        logger.getInstance("IdeaCliRunConfigurationManager"),
    )
    private val ideaRunConfigManager = IdeaRunConfigManager(
        runManager,
        compileContextManager,
        deployHistoryManager,
        cliRunConfigurationStore,
        logger.getInstance("IdeaRunConfigManager"),
    )
    private val cacheHostBridge = object : ICompileCacheHostBridge {
        override val pathManager: JuggPathManager get() = this@JuggManager.pathManager
        override val deployHistoryManager: IDeployHistoryManager get() = this@JuggManager.deployHistoryManager
        override val deployFileManager: DeployFileManager get() = this@JuggManager.deployFileManager
        override fun isCompiling(): Boolean = juggConfigurationRunner.isCompiling

        override fun <T : Any> tryWithProjectWriteLocked(
            command: String,
            claimRuntimeOwner: Boolean,
            action: () -> T,
        ): T? = taskRunnerManager.tryRunProjectWriteLocked(command, claimRuntimeOwner) {
            if (claimRuntimeOwner) {
                recoverAfterRuntimeOwnerChange()
            }
            action()
        }

        override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
            return reloadFromDiskAfterCacheImport(forcedRecompileRelativePaths)
        }

        override fun clearRuntimeStateAfterCacheRollback() {
            clearStateAfterCacheRollback()
        }

        override fun findLiveSourceHost(canonicalSourceProjectDir: File): ILiveCacheSourceHost? {
            val normalized = ProjectDirNormalizer.normalizeProjectDir(canonicalSourceProjectDir.path)
            val manager = JuggInitializer.getManager(normalized) as? JuggManager ?: return null
            return manager.liveCacheSourceHost()
        }

        override fun currentCompileTarget(): Pair<BuildTarget, String>? {
            val config = runManager.selectedConfiguration?.configuration as? JuggRunConfiguration ?: return null
            val options = config.state ?: return null
            val cmd = options.compileCommand?.trim().orEmpty()
            if (cmd.isEmpty()) return null
            val buildTarget = if (options.enableAndroidTest) BuildTarget.ANDROID_TEST else BuildTarget.APP
            return buildTarget to cmd
        }

        override fun customBuildFileRules(): List<String> =
            (fileChangesHandler as? FileChangesHandler)?.getCustomBuildFileRules().orEmpty()

        override fun doNotIgnoreModulePaths(): List<String> =
            (fileChangesHandler as? FileChangesHandler)?.getDoNotIgnoreModulePaths().orEmpty()
    }
    private val cacheSnapshotStore = CompileCacheSnapshotStore(
        host = cacheHostBridge,
        logger = logger.getInstance("CompileCacheSnapshotStore"),
    ).also { store ->
        juggCompilerHelper.cacheSnapshotStore = store
    }
    private val mcpInvoker: McpToolInvoker = McpToolInvoker(pathManager.projectDir.absolutePath,
        IdeaMcpRuntime(logger.getInstance("McpRuntime"), pathManager.projectDir.absolutePath, deployTargetManager, deployStateManager, forceGradleCompileHelper, juggConfigurationRunner, deployFileManager, juggCompilerHelper, gitFileChangesDetector, taskRunnerManager, ::recoverAfterRuntimeOwnerChange, ideaRunConfigManager, cacheSnapshotStore, apkExporter, runManager),
        eventModel = controlPanelController.model,
    )
    private val copyGeneratedSourceHelper = CopyGeneratedSourceHelper(taskRunnerManager, logger)
    constructor(
        project2: Project,
        pathManager: JuggPathManager,
    ): this(project = project2, pathManager)

    override fun init() {
        observeRunConfigurationSelection()
        runTaskSafe("Init Jugg", {
            try {
                JuggGlobalDirectoryMigration().cleanupPreviousRoot()
            } catch (e: Exception) {
                logger.warn("Previous Jugg directory cleanup failed; will retry on next startup", e)
            }
            JuggSettings.migrateLegacyJuggSettings(PropertiesComponent.getInstance())
            juggServer.initialize()
            initializeRuntime()
            tryCreateRunConfigurations(isSyncFinished = false)
            controlPanelController.onManagerReady()

            // init project info async
            runTaskSafe("Init project info", ::recoverDeployContext)
            // init deployment service async
            deploymentService.preInit(logger)

            logger.debug("Checking updates...")
            juggServer.checkUpdate {
                val checkUpdateHandler = CheckUpdateHandler(project, juggServer.version, projectCustomConfigManager, JuggLogger.getInstance(project, "CheckUpdateHandler"), controlPanelController::refreshSettings)
                taskRunnerManager.runProjectWriteLocked("Apply server custom config") {
                    checkUpdateHandler.handle(it)
                }
                ideaHotUpdateCoordinator.init(project)
            }

            taskRunnerManager.runBackgroundSafe("Auto update Jugg standalone and CLI", delayMs = 10_000) {
                runCatching { StandaloneBundleInstallService.installIfNeeded() }
                    .onSuccess { if (it) logger.info("Jugg standalone runtime updated from embedded Bundle") }
                    .onFailure { logger.warn("Auto update Jugg standalone failed", it) }
                JuggCliAutoUpdater.checkAndUpdate(logger.getInstance("JuggCliAutoUpdater"))
            }
            taskRunnerManager.runBackgroundSafe("Cleanup Jugg artifacts", delayMs = 120_000) {
                JuggArtifactCleanupManager(pathManager, logger.getInstance("JuggArtifactCleaner")).cleanup()
            }
        })
        IdeE2eServer.register(project, this, controlPanelController)
    }

    private fun initializeRuntime() {
        projectCustomConfigManager.refresh()
        AsDeployerCompat.init(logger)
        IAsDeployerCompat.updateMinApi(JuggSettings.finalIsEnableCompatibleDeploymentMode)
        ProjectInfoReader(project, logger).printInfo()
        deployHistoryManager.checkProjectDirChanged()
        clearLegacySystemJuggDir()
        logger.info("Start jugg finished.")
    }

    private fun updateProjectInfo(
        isAfterSync: Boolean,
        preferGradleLibraryDependencies: Boolean = false,
    ) {
        logger.debug("updateProjectInfo isAfterSync: $isAfterSync, " +
                "preferGradleLibraryDependencies: $preferGradleLibraryDependencies")

        if (isAfterSync) {
            // gradle sync finished, reset hasRun flag to avoid "No file changes" fallback
            juggRunningTaskStatusManager.resetHasRun()
        }

        // update project info if needed
        var isForceUpdateGradle = false
        val isUpdated = compileContextManager.updateCompileContext(
            isAfterSync,
            preferGradleLibraryDependencies,
        ) {
            isForceUpdateGradle = true
        }
        logger.debug("updateProjectInfo isUpdated: $isUpdated, isForceUpdateGradle: $isForceUpdateGradle")
        gradleProjectInfoLocalFetchManager.runUpdateIfNeeded(isForceUpdateGradle)

        // reinit compiler after update compile context
        if (isUpdated) {
            rebindCompileContext()
            dependencyChangeManager.onEndSyncing(isFromIde = true, true, compileContextManager.compileContext)
            if (!juggConfigurationRunner.isCompiling) {
                warmUpCompile()
            }
        }

        // check dependency again to avoid missing dependency(in ide little chance)
        if (isAfterSync) {
            taskRunnerManager.runBackgroundSafe("Check project info delay", delayMs = 5000L, isProjectWrite = true) {
                updateProjectInfo(isAfterSync = false)
            }
        }
    }

    override fun onSyncEvent(syncEvent: SyncEvent) {
        logger.debug("onSyncEvent: $syncEvent")
        controlPanelController.recordSyncEvent(syncEvent)
        try {
            when (syncEvent) {
                SyncEvent.SUCCEEDED -> {
                    ideSyncProblemResolver.onIdeSyncSucceeded()
                    runTaskSafe("Update project info", { updateProjectInfoAndRunConfigurations(isAfterSync = true) })
                }
                SyncEvent.SKIPPED -> {
                    runTaskSafe("Update project info", { updateProjectInfoAndRunConfigurations(isAfterSync = false) })
                }
                SyncEvent.STARTED -> {
                    dependencyChangeManager.onStartSyncing(isFromIde = true)
                }
                SyncEvent.FAILED -> {
                    dependencyChangeManager.onEndSyncing(isFromIde = true, false, compileContextManager.compileContext)
                }
            }
        } catch (e: Throwable) {
            logger.warn("onSyncEvent failed: ", e)
        }
    }

    private fun updateProjectInfoAndRunConfigurations(isAfterSync: Boolean) {
        try {
            updateProjectInfo(isAfterSync)
        } catch (e: Throwable) {
            logger.warn("Update project info before run configuration reconciliation failed", e)
        }
        tryCreateRunConfigurations(isSyncFinished = true)
    }

    /** Reads the fresh Android model after Sync without changing the shared compile context. */
    private fun getRunConfigurationSuggestions(): List<SuggestRunConfiguration> {
        val currentNames = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java).map { it.name }
        return try {
            AsDeployerCompat.getSuggestRunConfigurations(
                currentNames,
                project,
                logger.getInstance("GetSuggestRunConfigurations"),
                isNeedDefaultRunConfig = false,
            ).also { logger.debug("Active Build Variant suggestions: $it") }
        } catch (e: Throwable) {
            logger.warn("Get Active Build Variant suggestions failed", e)
            emptyList()
        }
    }

    private fun tryCreateRunConfigurations(
        isSyncFinished: Boolean,
        maxRetryCount: Int = MAX_RUN_CONFIG_RETRIES,
    ) {
        var migrationNotification: WorktreeRunConfigurationMigrationResult? = null
        val isReady = try {
            val suggestions = getRunConfigurationSuggestions()
            taskRunnerManager.runProjectWriteLocked("Initialize CLI run configuration") {
                if (isSyncFinished) {
                    ideaCliRunConfigurationManager.reconcileActiveBuildVariants(suggestions)
                    ideaCliRunConfigurationManager.ensureFallbackConfiguration()
                } else {
                    ideaCliRunConfigurationManager.ensureConfiguration(suggestions)
                }
                migrationNotification = ideaCliRunConfigurationManager.consumeMigrationNotification()
            }
            hasUsableRunConfiguration()
        } catch (e: Throwable) {
            logger.warn("Initialize CLI run configuration failed", e)
            if (TestModeManager.isTestMode) {
                throw e
            }
            false
        }
        migrationNotification?.takeIf { it.migrated && !it.summaryMessage.isNullOrBlank() }?.let {
            notifyWorktreeRunConfigurationsMigrated(it.summaryMessage!!)
        }
        if (isReady) {
            SwingUtilities.invokeLater {
                if (!project.isDisposed) {
                    ToolWindowManager.getInstance(project)
                        .getToolWindow(JuggControlPanelHost.TOOL_WINDOW_ID)
                        ?.setAvailable(true)
                }
            }
        }
        if (!isReady && isSyncFinished && maxRetryCount > 0) {
            val attempt = MAX_RUN_CONFIG_RETRIES - maxRetryCount
            val delayMs = RUN_CONFIG_RETRY_BASE_DELAY_MS * (1L shl attempt)
            logger.debug("CLI run configuration is not ready, retry #${attempt + 1} after ${delayMs}ms")
            launch {
                delay(delayMs)
                tryCreateRunConfigurations(isSyncFinished = true, maxRetryCount = maxRetryCount - 1)
            }
        }
    }

    /** True when RunManager already exposes a Jugg configuration the user can run. */
    private fun hasUsableRunConfiguration(): Boolean {
        return runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)
            .any { !SuggestRunConfiguration.isDefaultRunConfigName(it.name) }
    }

    private fun notifyWorktreeRunConfigurationsMigrated(summary: String) {
        if (project.isDisposed) return
        try {
            val group = if (NotificationGroup.isGroupRegistered("Jugg Notification")) {
                NotificationGroupManager.getInstance().getNotificationGroup("Jugg Notification")
            } else {
                NotificationGroupManager.getInstance().getNotificationGroup("Jugg Notification Group")
            }
            group.createNotification(
                "Imported Jugg run configurations",
                summary,
                NotificationType.INFORMATION,
            ).addAction(object : AnAction("Edit configurations") {
                override fun actionPerformed(e: AnActionEvent) {
                    if (project.isDisposed) return
                    EditConfigurationsDialog(project).show()
                }
            }).notify(project)
        } catch (e: Throwable) {
            logger.debug("Notify worktree run configuration migration skipped: ${e.message}")
        }
    }

    @TestOnly
    fun recoverDeployContext() {
        // Startup disk recovery already synchronizes memory state with the current runtime owner.
        taskRunnerManager.consumeRuntimeOwnerChange()
        JuggSettingsProjectEffects(pathManager, deployHistoryManager).apply()
        recoverDeployContextFromDisk()
    }

    private fun recoverDeployContextFromDisk(reloadProjectModel: Boolean = false): Boolean {
        logger.debug("Start recover deploy context")

        val deployContextRecoverInfo = deployHistoryManager.tryGetContextRecoverInfoFromDb(isOnInit = true)
        if (deployContextRecoverInfo == null) {
            logger.debug("Can not recover from deploy history, please run gradle compile first")
            return false
        } else {
            logger.debug("Recover deploy context from history successfully:")
            logger.debug("$deployContextRecoverInfo")
        }

        // step 1: recover compile context
        initCompile(
            deployContextRecoverInfo.compileContextInfo,
            deployContextRecoverInfo.deployedFiles,
            startCompileTime = null,
            reloadProjectModel = reloadProjectModel,
        )
        // step 2: recover deploy files
        logger.debug("Start recover deploy history...")
        deployTargetManager.setApks(deployContextRecoverInfo.compileContextInfo.apkInfos)
        deployFileManager.setForcedRecompilePaths(
            deployHistoryManager.getForcedRecompilePaths().map { File(pathManager.projectDir, it) }
        )
        // step 3: recover changed files
        handleFileChangeResult(fileChangeManager.processFileChanges(deployContextRecoverInfo.changedFiles, emptyList(), FileChangeSource.RECOVER))

        logger.debug("Deploy history recover successfully, no need full compile.")
        return true
    }

    internal fun liveCacheSourceHost(): ILiveCacheSourceHost = object : ILiveCacheSourceHost {
        override val pathManager: JuggPathManager get() = this@JuggManager.pathManager
        override fun isCompiling(): Boolean = juggConfigurationRunner.isCompiling
        override fun <T : Any> tryWithReadSnapshotLocked(
            command: String,
            action: (LiveCacheSourceState) -> T,
        ): T? = taskRunnerManager.tryRunProjectWriteLocked(command, claimRuntimeOwner = false) {
            action(
                LiveCacheSourceState(
                    pathManager = this@JuggManager.pathManager,
                    ownsPendingCompileLog = deployHistoryManager.ownsPendingCompileLog,
                    compiledSinceLastDeployPaths = deployFileManager.getCompiledSinceLastDeployPaths(),
                    forcedRecompileRelativePaths = deployHistoryManager.getForcedRecompilePaths(),
                    hasPendingStagingOutputs = deployFileManager.getStagingFiles().isNotEmpty(),
                )
            )
        }
    }

    private fun reloadFromDiskAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
        gitFileChangesDetector.cancelPendingRefresh()
        juggRunningTaskStatusManager.isProjectSwitchedThisRun = true
        juggRunningTaskStatusManager.resetHasRun()
        deploymentService.invalidateMemoryCache()
        deployHistoryManager.invalidateCache()
        deployStateManager.isBuildFileChanged = false
        deployStateManager.whatBuildFileChanged = ""
        val recovered = recoverDeployContextFromDisk(reloadProjectModel = true)
        if (recovered && forcedRecompileRelativePaths.isNotEmpty()) {
            val forcedFiles = forcedRecompileRelativePaths.map { File(pathManager.projectDir, it) }
            deployFileManager.setForcedRecompilePaths(forcedFiles)
        }
        return recovered
    }

    private fun clearStateAfterCacheRollback() {
        juggCompilerHelper.juggCompiler = null
        deployTargetManager.setApks(emptyList())
        deployFileManager.init(emptyList(), emptyList(), null)
        juggRunningTaskStatusManager.resetHasRun()
        deploymentService.invalidateMemoryCache()
        deployHistoryManager.invalidateCache()
    }

    private fun recoverAfterRuntimeOwnerChange(): Boolean {
        val change = taskRunnerManager.consumeRuntimeOwnerChange()
        if (change != null) deployHistoryManager.invalidateCache()
        val settingsChanged = JuggSettingsProjectEffects(pathManager, deployHistoryManager).apply()
        if (change == null && !settingsChanged) return false
        if (change != null) {
            logger.info("Recovering project state after runtime ownership changed: ${change.previousOwner.runtimeType} -> " +
                    change.currentOwner.runtimeType)
        }
        juggRunningTaskStatusManager.isProjectSwitchedThisRun = true
        deploymentService.invalidateMemoryCache()
        if (!recoverDeployContextFromDisk(reloadProjectModel = true)) {
            juggCompilerHelper.juggCompiler = null
            deployTargetManager.setApks(emptyList())
            deployFileManager.init(emptyList(), emptyList(), null)
            juggRunningTaskStatusManager.resetHasRun()
            gitFileChangesDetector.updateChangedFiles()
        }
        return true
    }

    fun updateDeployState(): JuggDeployState {
        val oldDeployState = deployStateManager.deployState
        val deployState = deployStateManager.updateDeployState()
        if (deployState == oldDeployState) {
            // won't do anything if deploy state is not changed
            return deployState
        }

        return deployState
    }
    override fun runTask(options: JuggRunConfigurationOptions): ExecutionResult {
        return runTask(options, null, null, null)
    }

    override fun runTask(
        options: JuggRunConfigurationOptions,
        executor: Executor?,
        runProfile: RunProfile?,
        androidTestRunSpec: AndroidTestRunSpec?,
    ): ExecutionResult {
        val isJuggDebugRun = shouldForceRestartAppForDebugExecutor(
            executorId = executor?.id,
            hasAndroidTestRunSpec = androidTestRunSpec != null,
        )
        val debugSessionManager = if (isJuggDebugRun) {
            JuggDebugSessionManager(project, deployTargetManager)
        } else {
            null
        }
        lateinit var compileUiHandler: JuggCompileUiHandler
        compileUiHandler = JuggCompileUiHandler(project,
            isForceGradleCompile = ForceGradleCompileHelper.isForceGradleCompileNextTime,
            isRpcMode = false,
            options.toCompileOptions(pathManager),
            logger,
            isAlwaysRestartApp = isJuggDebugRun,
            isDebugRun = isJuggDebugRun,
            isGradleCacheRefreshRequested = ForceGradleCompileHelper.isGradleCacheRefreshNextTime,
            userActions = controlPanelController,
            onEndListener = { runResult ->
                debugSessionManager?.attachAfterSuccessfulRun(runResult, compileUiHandler)
            },
        )
        return juggConfigurationRunner.runTask(options.toCompileOptions(pathManager), compileUiHandler, executor, runProfile, androidTestRunSpec)
    }

    @TestOnly
    fun compileChanges() {
        juggCompilerHelper.incrementalCompile(CompileUiHandler.DEFAULT)
    }

    @TestOnly
    fun initIncrementalCompileAfterFullBuild(startCompileTime: Long, options: JuggGradleCompileOptions) {
        JuggLogger.resetLatestCompileLog(project)
        juggServer.afterFullCompile()
        pathManager.stagingDir.deleteRecursively()
        compileContextManager.compileContext.tempCompileDir.deleteRecursively()

        val isRemoteCompile = options.isRemoteCompile
        logger.debug("Init compile after full build, isRemoteCompile=$isRemoteCompile")
        if (!isRemoteCompile) {
            compileContextManager.updateCompileContextAfterLocalFetch(options.buildTarget)
        } else {
            if (!gradleProjectInfoLocalFetchManager.waitForRemoteInitUpdate()) {
                logger.debug("Skip incremental compile initialization after project info manager closed")
                return
            }
        }

        var projectInfo = compileContextManager.getProjectInfo()

        if (isRemoteCompile || JuggSettings.isEnableBackupClasspath) {
            logger.info("Fetching classpath...")
            val backupProjectInfo = juggCompilerHelper.fetchClasspath(
                isRemoteCompile, projectInfo, hostTaskExecutor.currentIndicator, coroutineScope)
            if (backupProjectInfo == null) {
                if (isRemoteCompile) {
                    logger.warn("Fetch classpath failed, unable to init incremental compile. Please check log for details.")
                    // unable to continue
                    return
                }
                logger.warn("Fetch backup classpath failed, use local classpath instead.")
            } else {
                projectInfo = backupProjectInfo
            }
        } else {
            logger.debug("Backup classpath is disabled, use local classpath instead.")
        }

        TimeLogger.start("reInitAfterFullCompiled")
        pathManager.compileRootDir.clearDir()
        val apkInfos = deployTargetManager.getApks()
        if (apkInfos.isEmpty()) {
            logger.warn("Init compile failed for no apk found")
            return
        }
        try {
            taskRunnerManager.runProjectWriteLocked("Update CLI run configuration after Gradle build") {
                ideaCliRunConfigurationManager.updateAfterSuccessfulGradleBuild(options)
            }
        } catch (e: Throwable) {
            logger.warn("Update CLI run configuration after Gradle build failed", e)
        }
        val compileContextInfo = deployHistoryManager.reInitAfterFullCompiled(
            FullBuildInfo(options.compileCommand, options.buildTarget, System.currentTimeMillis()),
            apkInfos,
            projectInfo.modules,
            startCompileTime,
        )
        TimeLogger.end("reInitAfterFullCompiled", logger)

        if (isRemoteCompile) {
            copyGeneratedSourceHelper.copy(projectInfo.modules)
        }
        initCompile(compileContextInfo, emptyList(),
            startCompileTime = startCompileTime,
        )

        // checks whether project info is missing(cleaned by gradle)
        if (ideSyncProblemResolver.isNeedSyncAfterBuild()) {
            // The APK and Gradle project info come from the same full build. IDE data is supplemental here.
            updateProjectInfo(true, preferGradleLibraryDependencies = true)
        } else {
            updateProjectInfo(false)
        }
    }

    override fun gradleCompile() {
        controlPanelController.recordUserAction("Fallback to Gradle")
        logger.debug("[action] gradleCompile")
        forceGradleCompileHelper.executeGradleCompile()
    }

    /** Runs a non-interactive command with the currently selected remote Jugg configuration. */
    fun runRemoteCommand() {
        val selectedSettings = RunManager.getInstance(project).selectedConfiguration
        val configuration = selectedSettings?.configuration as? JuggRunConfiguration
            ?: return showRemoteCommandWarning("Select a Jugg run configuration first.")
        val state = configuration.state
            ?: return showRemoteCommandWarning("The selected Jugg configuration is unavailable.")
        if (!state.isRemoteCompile) {
            return showRemoteCommandWarning("The selected Jugg configuration does not use remote compilation.")
        }
        if (state.remoteSshUser.isNullOrBlank() || state.remoteSshIp.isNullOrBlank() || state.remoteSshPort <= 0) {
            return showRemoteCommandWarning("Complete the SSH user, host, and port in the selected Jugg configuration.")
        }
        val (options, workingDirectory) = try {
            state.toCompileOptions(pathManager).let { it to it.remoteProjectPath }
        } catch (e: Exception) {
            logger.warn("Failed to prepare remote command configuration", e)
            return showRemoteCommandWarning(e.message ?: "Failed to resolve the remote project directory.")
        }
        val target = "${options.remoteSshUser}@${options.remoteSshIp}:${options.remoteSshPort}"
        val targetKey = "$target|$workingDirectory"
        val dialog = RemoteCommandDialog(
            project,
            selectedSettings.name,
            target,
            workingDirectory,
            JuggSettings.getRemoteCommandHistory(targetKey),
        )
        if (!dialog.showAndGet()) return
        controlPanelController.recordUserAction("Exec remote CMD")
        val command = dialog.command()
        RemoteCommandRunner(project, logger).run(selectedSettings.name, options, command)
        JuggSettings.recordRemoteCommand(targetKey, command)
    }

    private fun showRemoteCommandWarning(message: String) {
        Messages.showWarningDialog(project, message, "Run remote command")
    }

    override fun restartApp() {
        controlPanelController.restartApp()
    }

    /** Starts a full Gradle build that clears app data before reinstalling the selected app. */
    override fun cleanAndReinstall() {
        forceGradleCompileHelper.executeGradleCompile(autoConfirm = true, useCleanAndReinstall = true)
    }

    /** Resets the Jugg cache through the existing maintenance flow. */
    override fun resetJuggCache() {
        logger.info("[options] cleanAndResetJugg")
        val confirmed = CommonConfirmDialog.showAndGetResult(
            "Confirm clean and reset Jugg",
            "<html>This will delete all cache files and reopen project.<br>Are you sure to continue?</html>"
        )
        controlPanelController.recordUserAction(
            action = if (confirmed) "confirmed" else "canceled",
            title = "Clear Jugg build",
            status = if (confirmed) JuggEvent.Status.SUCCEEDED else JuggEvent.Status.CANCELED,
        )
        if (!confirmed) return
        logger.info("cleanAndResetJugg confirmed, start delete all files")
        pathManager.juggRootDir.listFiles()?.forEach {
            try {
                it.deleteRecursively()
            } catch (e: Exception) {
                logger.warn("Cannot delete dir ${it.name}, skip", e)
            }
        }
        logger.info("cleanAndResetJugg delete finished, start reopen all projects")
        JuggInitializer.reopenAllProjectsAsync()
    }

    fun forceReInstallNextTime() {
        juggConfigurationRunner.forceReInstallNextTime()
    }

    /** Keeps the stable ClassLoader bridge compatible after the legacy menu was removed. */
    @Deprecated("for compatibility")
    override fun getMoreOptions(options: JuggRunConfigurationOptions): ActionGroup {
        return DefaultActionGroup()
    }

    override fun installSkills() {
        controlPanelController.recordUserAction("Install CLI & skill")
        InstallJuggSkillsDialog.installJuggMcpAndSkills(project, pathManager.projectDir, taskRunnerManager, logger)
    }

    override fun checkUpdates() {
        controlPanelController.recordUserAction("Check updates")
        val dialog = CheckUpdatesProgressDialog()
        taskRunnerManager.runBackgroundSafe("Check updates") {
            val hotUpdateData = if (juggServer.hasAvailableServer) {
                ideaHotUpdateCoordinator.checkHotUpdate(isPositiveCheck = true)
            } else {
                null
            }

            if (hotUpdateData != null) {
                dialog.setHotUpdateData(hotUpdateData) {
                    taskRunnerManager.runBackgroundSafe("Download updates") {
                        try {
                            ideaHotUpdateCoordinator.downloadAndInstallUpdate(hotUpdateData)
                            dialog.setResult(hotUpdateData.targetVersion, true, hotUpdateData.isNeedReinstall, null) {
                                if (hotUpdateData.isNeedReinstall) {
                                    CoroutineScope(Dispatchers.IO).launch {
                                        ApplicationManager.getApplication().restart()
                                    }
                                } else {
                                    JuggInitializer.reopenAllProjectsAsync()
                                }
                            }
                        } catch (e: Exception) {
                            logger.warn("Download updates failed: ", e)
                            dialog.setResult(
                                hotUpdateData.targetVersion,
                                isSuccess = false,
                                isNeedReinstall = false,
                                failedReason = e.toString(),
                                onConfirmReopenProject = null,
                            )
                        }
                    }
                }
            } else {
                val currentVersion = juggServer.version
                val publicResult = runBlocking { PublicUpdateChecker().check(currentVersion) }
                dialog.setPublicCheckResult(publicResult) { updateInfo ->
                    PublicUpdateInstaller().openUpdate(project, updateInfo)
                }
            }
        }
        dialog.show()
    }

    fun setCustomServerUrl() {
        controlPanelController.recordUserAction("Set custom server URL")
        logger.info("[options] setNewServerUrl")
        juggServer.setCustomServer()
    }

    fun markAsProjectSyncedAndReInitCompiler() {
        logger.info("[test options] markAsSyncedAndReInitCompiler")
        onSyncEvent(SyncEvent.SUCCEEDED)
    }

    /** Reuses the selected Jugg configuration outputs as a full-build baseline without rebuilding. */
    fun markAsGradleCompiledAndReInitCompiler() {
        val selected = RunManager.getInstance(project).selectedConfiguration
        val options = (selected?.configuration as? JuggRunConfiguration)?.state
        if (options == null) {
            Messages.showWarningDialog(
                project,
                "Select a Jugg run configuration first.",
                "Mark as Gradle compiled"
            )
            return
        }
        logger.info("[test options] markAsGradleCompiledAndReInitCompiler")
        taskRunnerManager.runTaskSafe("Mark as Gradle compiled", {
            dependencyChangeManager.onStartBuilding()
            val compileOptions = options.toCompileOptions(pathManager)
            val result = juggCompilerHelper.gradleCompile(
                compileOptions,
                JuggCompileUiHandler(project,
                    isForceGradleCompile = true, isRpcMode = false,
                    compileOptions, logger,
                    progressIndicator = hostTaskExecutor.currentIndicator ?: DumbProgressIndicator.INSTANCE,
                    userActions = controlPanelController,
                ),
                isOnlyFetchResult = true,
            )
            dependencyChangeManager.onEndBuilding(result.isSuccess, result.isCanceled)
            if (!result.isSuccess) {
                logger.warn("gradleCompile(isOnlyFetchResult) failed, please check log for details.")
                return@runTaskSafe
            }
            initIncrementalCompileAfterFullBuild(System.currentTimeMillis(), compileOptions)
        })
    }

    override fun getJuggRunSettingsComponent(): IJuggRunSettingsComponent {
        try {
            val result = JuggRunSettingsComponent()
            logger.debug("getJuggRunSettingsComponent ok")
            return result
        } catch (e: LinkageError) {
            logger.warn("getJuggRunSettingsComponent failed: ", e)
            throw e
        }
    }

    fun applyFileSelection(candidates: List<ChangedFile>, selectedPaths: Set<String>): Boolean =
        // Invoked synchronously on Swing EDT from non-modal FileChangeManagerDialog; never block on the project lock.
        taskRunnerManager.tryRunProjectWriteLocked("Update selected files") {
            if (juggConfigurationRunner.isCompiling || deployStateManager.isInitializingIncrementalCompile) {
                return@tryRunProjectWriteLocked false
            }
            val managedPaths = candidates.map { it.file.absolutePath }.toSet()
            val discardedCompiledInput = deployFileManager.getCompiledFiles().any {
                it.file.absolutePath in managedPaths && it.file.absolutePath !in selectedPaths
            }
            deployFileManager.applyFileSelection(candidates, selectedPaths)
            if (discardedCompiledInput) {
                // Stateful resource tables must reload the deployed baseline after discarding compiled inputs.
                val compiler = JuggCompiler(compileContextManager.compileContext, this)
                juggCompilerHelper.juggCompiler = compiler
                customCompilerManager.init(compileContextManager.compileContext)
            }
            dependencyChangeManager.onUpdateChangedBuildFiles(deployFileManager.getUndeployedFiles()
                .filter { it.type == CompileFile.Type.BuildFile }.map { it.file })
            true
        } ?: false

    fun refreshFileChanges(): Boolean = taskRunnerManager.runProjectWriteLocked("Update selected files") {
        val success = gitFileChangesDetector.refreshFileChanges()
        dependencyChangeManager.onUpdateChangedBuildFiles(deployFileManager.getUndeployedFiles()
            .filter { it.type == CompileFile.Type.BuildFile }.map { it.file })
        success
    }

    fun loadCacheSnapshotInventory(): ManagedCacheSnapshotInventory {
        return cacheSnapshotStore.loadManagedInventory()
    }

    fun measureCacheSnapshotDirBytes(dir: File): Long? {
        return cacheSnapshotStore.measureDirectorySizeBytes(dir)
    }

    fun assessCacheSnapshotSave(name: String?): com.sickworm.intellij.jugg.project.runtime.ManualSaveAssessment {
        return cacheSnapshotStore.assessManualSave(name)
    }

    fun saveCacheSnapshot(name: String?): CacheOperationResult {
        return cacheSnapshotStore.saveSnapshot(name)
    }

    fun dropCacheSnapshot(id: String): CacheOperationResult {
        return cacheSnapshotStore.dropSnapshot(id)
    }

    override fun getJuggControlPanel(page: String): JComponent {
        return controlPanelController.getPanel(page)
    }

    override fun reportIssue() {
        controlPanelController.recordUserAction("Report issue")
        val destination = juggServer.issueReportDestination
        val progressDialog = ReportIssueProgressDialog("Preparing diagnostics...")
        taskRunnerManager.runBackgroundSafe("Prepare issue report") {
            try {
                val logcatErrorLog = deployTargetManager.dumpErrorLogs()
                val compileSettings = JuggSettings.defaultCompileSettings
                val gitUserName = GitManager.createGitManagerAndTrySearchParent(pathManager.projectDir).userName
                val knownSecrets = setOfNotNull(
                    compileSettings.remoteSshPassword,
                    compileSettings.remoteSshUser,
                    compileSettings.remoteSshIp,
                    gitUserName,
                    System.getProperty("user.name"),
                )
                val builder = IssueReportBundleBuilder(
                    pathManager.diagnosticsDir,
                    pathManager.projectDir,
                    File(System.getProperty("user.home")),
                    logger.getInstance("IssueReportBundleBuilder"),
                    destination,
                )
                val logFiles = IssueReportBundleBuilder.selectRecentLogFiles(
                    pathManager.logDir, pathManager.standaloneCliLogDir,
                )
                val candidates = builder.prepare(
                    environment = mapOf(
                        "pluginVersion" to juggServer.version,
                        "ideVersion" to PlatformApi.getIdeVersion(),
                        "os" to System.getProperty("os.name"),
                        "jvm" to System.getProperty("java.version"),
                    ),
                    projectSummary = mapOf(
                        "moduleCount" to compileContextManager.compileContext.modules.size,
                    ),
                    projectInfoDir = pathManager.projectInfosDir,
                    logFiles = logFiles,
                    standaloneLogDir = pathManager.standaloneCliLogDir,
                    logFileLimit = 10,
                    logcat = logcatErrorLog,
                    hookDebugLog = File(JuggGlobalPathManager.rootDir, "skills/hooks/jugg-hook-debug.log"),
                    knownSecrets = knownSecrets,
                )
                SwingUtilities.invokeLater {
                    progressDialog.close(DialogWrapper.OK_EXIT_CODE)
                    if (destination.backendServerUrl == null) {
                        showReportIssueDialog(builder, candidates, destination.uploadUrl)
                    } else {
                        taskRunnerManager.runBackgroundSafe("Create issue report") {
                            val selectedPaths = candidates.filter {
                                it.isSelectedByDefault || it.path.startsWith("diagnostics/logs/")
                            }.map { it.path }.toSet()
                            uploadIssueReport(builder.build(selectedPaths))
                        }
                    }
                }
            } catch (e: Throwable) {
                SwingUtilities.invokeLater {
                    progressDialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                }
                throw e
            }
        }
        progressDialog.show()
    }

    fun askAi() = askAiInvestigation.askAi(juggConfigurationRunner)

    private fun showReportIssueDialog(
        builder: IssueReportBundleBuilder,
        candidates: List<com.sickworm.intellij.jugg.diagnostics.IssueReportCandidate>,
        uploadUrl: String,
    ) {
        val dialog = ReportIssueDialog(candidates, uploadUrl)
        if (!dialog.showAndGet()) {
            return
        }
        taskRunnerManager.runBackgroundSafe("Create issue report") {
            val bundle = builder.build(dialog.selectedPaths)
            if (dialog.isSaveLocally) {
                SwingUtilities.invokeLater {
                    RevealFileAction.openFile(bundle.file)
                    ReportIssueResultDialog(null).show()
                }
            } else {
                uploadIssueReport(bundle)
            }
        }
    }

    private fun uploadIssueReport(bundle: IssueReportBundle) {
        SwingUtilities.invokeLater {
            val progressDialog = ReportIssueProgressDialog("Uploading logs...")
            taskRunnerManager.runBackgroundSafe("Upload issue report") {
                val uploadResult = IssueReportUploader().upload(
                    bundle, projectName = juggServer.projectName, username = juggServer.username,
                )
                SwingUtilities.invokeLater {
                    progressDialog.close(DialogWrapper.OK_EXIT_CODE)
                    ReportIssueResultDialog(
                        uploadResult,
                        bundle.destination.backendServerUrl,
                        bundleFile = bundle.file.takeIf { bundle.destination.backendServerUrl != null },
                    ) {
                        uploadIssueReport(bundle)
                    }.show()
                }
            }
            progressDialog.show()
        }
    }

    override fun invokeMcp(request: McpJsonRpcRequest): McpJsonRpcResponse {
        return mcpInvoker.invokeMcp(request)
    }

    private fun rebindCompileContext() {
        val context = compileContextManager.compileContext
        deployFileManager.updateModuleInfos(context.modules, context.mappingFile)
        val juggCompiler = JuggCompiler(context, this)
        juggCompilerHelper.juggCompiler = juggCompiler
        fileChangesHandler.init(context)
        fileChangeManager.init(pathManager.projectDir, context.modules)
        customCompilerManager.init(context)
    }

    private fun initCompile(
        compileContextInfo: CompileContextInfo,
        deployedFiles: List<CompileOutput>,
        startCompileTime: Long?,
        reloadProjectModel: Boolean = false,
    ) {
        logger.debug("Init compile...")

        deployStateManager.isBuildFileChanged = false

        var finalApkInfos = compileContextInfo.apkInfos
        logger.debug("hasEmbeddedApks: ${projectCustomConfigManager.hasEmbeddedApks()}")
        if (projectCustomConfigManager.hasEmbeddedApks()) {
            finalApkInfos = projectCustomConfigManager.fillApkInfosWithEmbeddedApks(
                finalApkInfos,
                pathManager.localClasspathStoragePathManager.embeddedApkDir,
            )
        }

        val costTime = measureTimeMillis {
            compileContextManager.setCompileContext(compileContextInfo, reloadProjectModel)
            deployFileManager.init(finalApkInfos, deployedFiles, startCompileTime)
            dependencyChangeManager.init(pathManager.projectInfosDir, compileContextManager.compileContext)
            rebindCompileContext()
        }
        logger.debug("Init compile cost ${costTime}ms")
        startFileMonitoring()
    }

    private fun startFileMonitoring() {
        fileChangeManager.start(fileChangesDetector, ::handleFileChangeResult)
        logger.debug("Jugg init complete, start listening file changes.")
        controlPanelController.refresh()

        if (JuggSettings.isEnableWarmUp) {
            warmUpCompile()
        }
    }

    private fun handleFileChangeResult(result: FileChangeResult) {
        if (result.hasChanges && JuggSettings.compileOnSave) {
            runTaskSafe("Compile changes", ::compileChanges)
        }
        controlPanelController.refresh()
    }

    fun moveGlobalDirectory() {
        val root = JuggGlobalPathManager.rootDir
        val processes = JuggProcessLease.liveProcesses("idea", root)
        if (processes.size > 1) {
            Messages.showInfoMessage(project, "Close other Android Studio instances before moving Jugg storage.", "Move Jugg storage")
            return
        }
        if (System.getProperty("jugg.root.dir") != null) {
            Messages.showInfoMessage(project, "Remove the jugg.root.dir JVM override before moving Jugg storage.", "Move Jugg storage")
            return
        }
        if (JuggGlobalPathManager.configuredRootDir.canonicalFile != root.canonicalFile) {
            restartAfterDirectoryMigration(root)
            return
        }
        val target = DirectorySelector(project, "Move Jugg storage",
            "Choose an empty directory. Android Studio must restart after copying.", root.parentFile).selectDirectory() ?: return
        taskRunnerManager.runTaskSafe("Move Jugg storage", Runnable {
            JuggGlobalDirectoryMigration().prepare(target)
            logger.info("Jugg storage copied to ${target.absolutePath}; restart Android Studio to finish migration")
            ApplicationManager.getApplication().invokeLater { restartAfterDirectoryMigration(root) }
        })
    }

    private fun restartAfterDirectoryMigration(root: File) {
        val answer = Messages.showYesNoDialog(project,
            "Jugg storage is ready. Restart Android Studio now? Standalone Jugg runtimes will stop and the old directory will be removed on next startup. New logs and events since copying may remain only in the old directory.",
            "Move Jugg storage", "Restart", "Later", Messages.getQuestionIcon())
        if (answer != Messages.YES) return
        taskRunnerManager.runTaskSafe("Restart after Jugg storage migration", Runnable {
            check(JuggProcessLease.liveProcesses("idea", root).size <= 1) {
                "Close other Android Studio instances before restarting."
            }
            JuggProcessLease.stopStandaloneProcesses(root)
            ApplicationManager.getApplication().invokeLater { ApplicationManager.getApplication().restart() }
        })
    }

    private fun warmUpCompile() {
        runTaskSafe("Warm up compile", {
            juggCompilerHelper.warmUp()
        })
    }

    private fun runTaskSafe(jobName: String, action: Runnable, isNeedShowIndicator: Boolean = true) {
        taskRunnerManager.runTaskSafe(jobName, action, isNeedShowIndicator)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private fun observeRunConfigurationSelection() {
        project.messageBus.connect(this).subscribe(RunManagerListener.TOPIC, object : RunManagerListener {
            @Suppress("OVERRIDE_DEPRECATION")
            override fun runConfigurationSelected(settings: RunnerAndConfigurationSettings?) {
                taskRunnerManager.runBackgroundSafe("Select CLI run configuration", isProjectWrite = true) {
                    try {
                        ideaCliRunConfigurationManager.onRunConfigurationSelected(settings)
                    } catch (e: Throwable) {
                        logger.warn("Update current CLI run configuration failed", e)
                    }
                }
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun runConfigurationAdded(settings: RunnerAndConfigurationSettings) {
                updateConfiguration(settings)
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun runConfigurationChanged(settings: RunnerAndConfigurationSettings) {
                updateConfiguration(settings)
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun runConfigurationRemoved(settings: RunnerAndConfigurationSettings) {
                if (settings.configuration !is JuggRunConfiguration) {
                    return
                }
                taskRunnerManager.runBackgroundSafe("Delete CLI run configuration", isProjectWrite = true) {
                    try {
                        ideaCliRunConfigurationManager.onRunConfigurationRemoved(settings)
                    } catch (e: Throwable) {
                        logger.warn("Delete CLI run configuration failed", e)
                    }
                }
            }

            private fun updateConfiguration(settings: RunnerAndConfigurationSettings) {
                taskRunnerManager.runBackgroundSafe("Update CLI run configuration", isProjectWrite = true) {
                    try {
                        ideaCliRunConfigurationManager.onRunConfigurationChanged(settings)
                    } catch (e: Throwable) {
                        logger.warn("Update CLI run configuration failed", e)
                    }
                }
            }
        })
    }

    override fun dispose() {
        logger.debug("project ${pathManager.projectDir} dispose")
        IdeE2eServer.unregister(project)
        JuggRunningTask.clearFirstRun(project)
        controlPanelController.clear()
        gradleProjectInfoLocalFetchManager.close()
        customCompilerManager.close()
        juggCompilerHelper.close()
        deployFileManager.dispose()
        taskRunnerManager.dispose()
        coroutineScope.cancel()
    }

    private fun clearLegacySystemJuggDir(systemPath: File = File(PathManager.getSystemPath())) {
        val legacyDir = File(systemPath, "jugg")
        if (legacyDir.exists() && !legacyDir.deleteRecursively() && legacyDir.exists()) {
            throw IllegalStateException("Failed to delete legacy Jugg system dir: ${legacyDir.absolutePath}")
        }
    }

    private inner class JuggRunningTaskCreator : IJuggRunningTaskCreator {
        override fun createAndRun(
            options: JuggGradleCompileOptions,
            compileUiHandler: CompileUiHandler
        ): IJuggRunningTask {
            return createAndRun(options, compileUiHandler, androidTestRunSpec = null)
        }

        override fun createAndRun(
            options: JuggGradleCompileOptions,
            compileUiHandler: CompileUiHandler,
            androidTestRunSpec: AndroidTestRunSpec?,
        ): IJuggRunningTask {
            logger.debug("Create running task: ${options.toSafeString()}")

            projectCustomConfigManager.refresh()
            val customConfig = projectCustomConfigManager.config

            val startCompileTime = System.currentTimeMillis()
            val initIncrementalCompileTask = task@{
                // do it async
                var scheduled = false
                try {
                    fun action() {
                        try {
                            initIncrementalCompileAfterFullBuild(startCompileTime, options)
                        } finally {
                            if (options.isRemoteCompile) {
                                juggCompilerHelper.endRemoteBuildSession()
                            }
                        }
                    }
                    runTaskSafe("Init incremental compile", ::action)
                    scheduled = true
                } finally {
                    if (!scheduled && options.isRemoteCompile) {
                        juggCompilerHelper.endRemoteBuildSession()
                    }
                }
            }
            val task = JuggRunningTask(options, project, juggServer, deployTargetManager, dependencyChangeManager,
                juggRunningTaskStatusManager, deployHistoryManager, juggCompilerHelper, juggDeployerHelper, initIncrementalCompileTask,
                compileUiHandler, controlPanelController.model, taskRunnerManager, projectCustomConfigManager,
                ::recoverAfterRuntimeOwnerChange,
                androidTestRunSpec,
                controlPanelController = controlPanelController,
                autoUploadFailureLogs = customConfig?.autoUploadFailureLogs == true,
                autoUploadFailureLogsExcludeRegex = customConfig?.autoUploadFailureLogsExcludeRegex,
                projectModuleCount = compileContextManager.compileContext.modules.size,
            )

            ProgressManager.getInstance().run(task)

            return task
        }

    }

}
