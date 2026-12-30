package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.JuggCompiler
import com.sickworm.intellij.jugg.compiler.JuggCompilerHelper
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.deploy.CompileContextInfo
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployHistoryManager
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.JuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.getTargetDeviceSerialList
import com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStore
import com.sickworm.intellij.jugg.deploy.run.IAsDeployerCompat
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelper
import com.sickworm.intellij.jugg.deploy.run.JuggDeploymentService
import com.sickworm.intellij.jugg.deploy.run.StandaloneApplyChangesExecutor
import com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager
import com.sickworm.intellij.jugg.deploy.run.instrument.LibraryTestApkBackfillHelper
import com.sickworm.intellij.jugg.gradle.compile.CopyGeneratedSourceHelper
import com.sickworm.intellij.jugg.gradle.compile.LocalGradleCompileClient
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.project.runtime.JuggSettingsProjectEffects
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.JuggArtifactCleanupManager
import com.sickworm.intellij.jugg.project.change.FileChangeManager
import com.sickworm.intellij.jugg.project.change.FileChangeSource
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import com.sickworm.intellij.jugg.project.change.WatchServiceFileChangeMonitor
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.dependency.create
import com.sickworm.intellij.jugg.project.info.GradleProjectModelSource
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationGenerator
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.CompileCacheCopier
import com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStore
import com.sickworm.intellij.jugg.project.runtime.ICompileCacheHostBridge
import com.sickworm.intellij.jugg.project.runtime.IHostTaskExecutor
import com.sickworm.intellij.jugg.project.runtime.ILiveCacheSourceHost
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.LiveCacheSourceState
import com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.project.runtime.RuntimeOwnerChangeEvent
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Owns the standalone project domain shared by MCP compile, deploy, and status tools. */
internal class StandaloneProjectServices(
    val projectDir: File,
    runtimeInfo: RuntimeInfo,
    private val activity: StandaloneDaemonActivity,
    private val resources: StandaloneProjectResources,
    private val findLiveSourceHost: (File) -> ILiveCacheSourceHost? = { null },
) : AutoCloseable {
    val pathManager = JuggPathManager(projectDir)
    internal val logKey = projectDir.absolutePath

    init {
        JuggLogger.register(logKey, pathManager.standaloneCliLogDir)
        JuggLogger.linkLegacyLogDir(logKey, File(pathManager.legacyLogDir, "standlone_cli"))
        resources.register { JuggLogger.unregister(logKey) }
    }

    val logger: Logger = JuggLogger.getInstance(logKey, "StandaloneProjectRuntime")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope ->
        resources.register { scope.cancel() }
    }

    init {
        logger.info("Start Init Jugg standalone on ${projectDir.absolutePath}, version=${runtimeInfo.runtimeVersion}, " +
                "host=${runtimeInfo.hostVersion}")
    }

    val compileEnvironmentSource = StandaloneCompileEnvironmentSource(projectDir)
    private var deviceManager: StandaloneDeviceManager? = null
    private val adbFile = compileEnvironmentSource.resolveAdb(logger)
    private val fileChangesHandler: IFileChangesHandler = FileChangesHandler(projectDir, pathManager.juggRootDir, logger)
    internal val deployHistoryManager: IDeployHistoryManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
    private val deployTargetManagerInside = StandaloneDeployTargetManager(::getDeviceManager, ::deployEnvironment, logger)
    private val juggServer = JuggServer(projectDir.name, pathManager, scope, runtimeInfo, logger)
    private val deployStateManagerInside = DeployStateManager(
        deployTargetManagerInside, deployHistoryManager, StandaloneHostDeployStateResolver(::deployEnvironment, logger), logger,
    )
    val deployStateManager: IDeployStateManager get() = deployStateManagerInside
    private val taskRunnerManager = TaskRunnerManager(
        logger, deployStateManager, juggServer, ImmediateHostTaskExecutor, pathManager,
        runtimeInfo.runtimeType, runtimeInfo.runtimeVersion, scope,
    ).also { manager -> resources.register(manager::dispose) }
    val deployFileManager = DeployFileManager(pathManager, taskRunnerManager, logger).also { manager ->
        resources.register(manager::dispose)
    }
    private val customCompilerManager = CustomCompilerManager(
        projectDir,
        pathManager.customCompilerDir,
        juggServer,
        logger,
    ).also { manager -> resources.register(manager::close) }
    internal val compileContextManager = CompileContextManager(
        pathManager, GradleProjectModelSource(pathManager, logger), deployFileManager, deployHistoryManager,
        customCompilerManager, compileEnvironmentSource, ICompileContext.Scene.IDE, logger,
    )
    val runningTaskStatusManager: IJuggRunningTaskStatusManager = JuggRunningTaskStatusManager()
    private val dependencyChangeManager: IDependencyChangeManager = IDependencyChangeManager.create(logger)
    private val gradleProjectInfoManager = GradleProjectInfoLocalFetchManager(
        pathManager, compileContextManager, taskRunnerManager, dependencyChangeManager,
        deployHistoryManager, compileEnvironmentSource, logger,
    ).also { manager -> resources.register(manager::close) }
    private val gitFileChangesDetector = GitFileChangesDetector(
        deployHistoryManager, deployFileManager, taskRunnerManager, logger,
    )
    internal val fileChangeManager = FileChangeManager(
        fileChangesHandler, deployFileManager, dependencyChangeManager, gitFileChangesDetector,
        deployStateManager, taskRunnerManager, logger,
    )
    private val fileMonitor = WatchServiceFileChangeMonitor(projectDir, logger).also { monitor ->
        resources.register(monitor::close)
    }
    private val applyChangesExecutor = StandaloneApplyChangesExecutor()
    private val deploymentService by lazy {
        JuggDeploymentService(
            pathManager,
            JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, taskRunnerManager),
            applyChangesExecutor,
        )
    }
    private val projectCustomConfigManager = ProjectCustomConfigManager(
        pathManager.configDir, logger, juggServer, fileChangesHandler, deployHistoryManager,
        compileContextManager, customCompilerManager,
    )
    private val copyGeneratedSourceHelper = CopyGeneratedSourceHelper(taskRunnerManager, logger)
    val compilerHelper = JuggCompilerHelper(
        pathManager, juggServer, deployTargetManagerInside, deployStateManager, deployFileManager,
        deployHistoryManager, runningTaskStatusManager, compileContextManager, fileChangesHandler,
        dependencyChangeManager, gradleProjectInfoManager, compileEnvironmentSource,
        gitFileChangesDetector, taskRunnerManager, logger,
    ).also { helper -> resources.register(helper::close) }
    val deployerHelper: JuggDeployerHelper by lazy {
        JuggDeployerHelper(
            deployTargetManagerInside, deployFileManager, deployHistoryManager, deployStateManager,
            dependencyChangeManager, runningTaskStatusManager, compileContextManager, juggServer,
            taskRunnerManager, logger,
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
                    deployTargetManagerInside.setApks(apks)
                    deployFileManager.updateApks(apks)
                },
            ),
            deploymentService = deploymentService,
            environment = deployEnvironment(),
        )
    }
    val configurationStore = CliRunConfigurationStore(pathManager)
    val deployTargetManager get() = deployTargetManagerInside
    internal var isCompilingProvider: () -> Boolean = { false }
    private val cacheHostBridge = object : ICompileCacheHostBridge {
        override val pathManager: JuggPathManager get() = this@StandaloneProjectServices.pathManager
        override val deployHistoryManager: IDeployHistoryManager get() = this@StandaloneProjectServices.deployHistoryManager
        override val deployFileManager: DeployFileManager get() = this@StandaloneProjectServices.deployFileManager
        override fun isCompiling(): Boolean = isCompilingProvider()

        override fun <T : Any> tryWithProjectWriteLocked(
            command: String,
            claimRuntimeOwner: Boolean,
            action: () -> T,
        ): T? {
            activity.beginProjectWrite()
            return try {
                taskRunnerManager.tryRunProjectWriteLocked(command, claimRuntimeOwner) {
                    if (claimRuntimeOwner) {
                        recoverAfterOwnerChange(taskRunnerManager.consumeRuntimeOwnerChange())
                    }
                    action()
                }
            } finally {
                activity.endProjectWrite()
            }
        }

        override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
            return reloadFromDiskAfterCacheImport(forcedRecompileRelativePaths)
        }

        override fun clearRuntimeStateAfterCacheRollback() {
            clearStateAfterCacheRollback()
        }

        override fun findLiveSourceHost(canonicalSourceProjectDir: File): ILiveCacheSourceHost? {
            return this@StandaloneProjectServices.findLiveSourceHost.invoke(canonicalSourceProjectDir)
        }

        override fun currentCompileTarget(): Pair<com.sickworm.intellij.jugg.compiler.BuildTarget, String>? {
            val current = configurationStore.loadCurrent() ?: return null
            val cmd = current.compileCommand.trim()
            if (cmd.isEmpty()) return null
            return current.buildTarget to cmd
        }

        override fun customBuildFileRules(): List<String> =
            (fileChangesHandler as? FileChangesHandler)?.getCustomBuildFileRules().orEmpty()

        override fun doNotIgnoreModulePaths(): List<String> =
            (fileChangesHandler as? FileChangesHandler)?.getDoNotIgnoreModulePaths().orEmpty()
    }
    val cacheSnapshotStore = CompileCacheSnapshotStore(
        host = cacheHostBridge,
        logger = logger,
    ).also { store ->
        compilerHelper.cacheSnapshotStore = store
    }
    var ownerChange: RuntimeOwnerChangeEvent? = null
        private set
    private val monitoringStarted = AtomicBoolean()
    private val closed = AtomicBoolean()

    init {
        juggServer.initialize()
        IAsDeployerCompat.updateMinApi(JuggSettings.finalIsEnableCompatibleDeploymentMode)
        activity.beginProjectWrite()
        try {
            taskRunnerManager.runProjectWriteLocked("Initialize standalone runtime") {
                ownerChange = taskRunnerManager.consumeRuntimeOwnerChange()
                projectCustomConfigManager.refresh()
                deployHistoryManager.checkProjectDirChanged()
                deploymentService.preInit(logger)
                JuggSettingsProjectEffects(pathManager, deployHistoryManager).apply()
                recoverDeployContext()
                deployStateManagerInside.updateBaselineDeployState()
            }
        } finally {
            activity.endProjectWrite()
        }
        taskRunnerManager.runBackgroundSafe("Cleanup Jugg artifacts", delayMs = 120_000) {
            JuggArtifactCleanupManager(pathManager, JuggLogger.getInstance(logKey, "JuggArtifactCleaner")).cleanup()
        }
    }

    internal fun initializeProject() = runProjectWriteLocked("Initialize standalone project") {
        StandaloneProjectInitializer(pathManager, compileEnvironmentSource, logger).initialize()
    }

    internal fun currentProjectInfoOrNull() = runCatching {
        compileContextManager.getProjectInfo()
    }.getOrNull()

    fun <T> runProjectWriteLocked(jobName: String, action: () -> T): T {
        activity.beginProjectWrite()
        return try {
            taskRunnerManager.runProjectWriteLocked(jobName) {
                recoverAfterOwnerChange(taskRunnerManager.consumeRuntimeOwnerChange())
                action()
            }
        } finally {
            activity.endProjectWrite()
        }
    }

    fun <T : Any> tryRunProjectWriteLocked(jobName: String, action: () -> T): T? {
        activity.beginProjectWrite()
        return try {
            taskRunnerManager.tryRunProjectWriteLocked(jobName) {
                recoverAfterOwnerChange(taskRunnerManager.consumeRuntimeOwnerChange())
                action()
            }
        } finally {
            activity.endProjectWrite()
        }
    }

    fun onBuildStarted(isProjectSwitched: Boolean) {
        runningTaskStatusManager.isProjectSwitchedThisRun =
            runningTaskStatusManager.isProjectSwitchedThisRun || isProjectSwitched
        dependencyChangeManager.onStartBuilding()
    }

    fun onBuildFinished(runResult: RunResult?, handler: StandaloneCompileUiHandler) {
        val isCanceled = handler.isCanceled && !handler.processHandler.isCanceledByNextTask
        val isSuccess = if (runResult?.isGradleCompile == true) {
            runResult.isCompileSuccess
        } else {
            runResult?.isDeploySuccess == true
        }
        dependencyChangeManager.onEndBuilding(isSuccess, isCanceled)
        if (runResult?.isGradleCompile == true && !handler.isCanceled) {
            deployHistoryManager.isLastFullCompileFailed = !runResult.isCompileSuccess
        }
        if (isCanceled || runResult?.isNeedResetHasRun == true) {
            runningTaskStatusManager.resetHasRun()
        } else {
            runningTaskStatusManager.setHasRun(deployTargetManagerInside.getTargetDeviceSerialList(handler.targetDeviceSerial))
        }
        runningTaskStatusManager.isProjectSwitchedThisRun = false
    }

    fun reportRunFailure(result: RunResult, hasAttemptedDeploy: Boolean) {
        val config = projectCustomConfigManager.config
        juggServer.reportRunFailure(
            result, com.sickworm.intellij.jugg.server.isFailureLogUploadEligible(result, hasAttemptedDeploy),
            config?.autoUploadFailureLogs == true, config?.autoUploadFailureLogsExcludeRegex,
            compileContextManager.compileContext.modules.size,
        )
    }

    fun refreshChangedFiles() {
        if (deployHistoryManager.hasBeenFullCompiled) {
            fileChangeManager.refreshChangedFiles()
        }
    }

    fun refreshCustomConfig() {
        projectCustomConfigManager.refresh()
    }

    fun initAfterFullBuild(startCompileTime: Long, options: JuggGradleCompileOptions) {
        JuggLogger.resetLatestCompileLog(logKey)
        logger.info("Standalone Gradle build completed, reinitializing project runtime on ${projectDir.absolutePath}")
        juggServer.afterFullCompile()
        pathManager.stagingDir.deleteRecursively()
        val isRemoteCompile = options.isRemoteCompile
        logger.debug("Init compile after full build, isRemoteCompile=$isRemoteCompile")
        if (!isRemoteCompile) {
            compileContextManager.updateCompileContextAfterLocalFetch(options.buildTarget)
        } else if (!gradleProjectInfoManager.waitForRemoteInitUpdate()) {
            logger.debug("Skip incremental compile initialization after project info manager closed")
            return
        }
        var projectInfo = compileContextManager.getProjectInfo()
        if (isRemoteCompile || JuggSettings.finalIsEnableBackupClasspath) {
            logger.info("Fetching classpath...")
            val backupProjectInfo = try {
                compilerHelper.fetchClasspath(isRemoteCompile, projectInfo, null, scope)
            } catch (e: Exception) {
                if (e is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                logger.warn("Fetch classpath failed", e)
                null
            }
            if (backupProjectInfo == null) {
                if (isRemoteCompile) {
                    logger.warn("Fetch classpath failed, unable to init incremental compile. Please check log for details.")
                    return
                }
                logger.warn("Fetch backup classpath failed, use local classpath instead.")
            } else {
                projectInfo = backupProjectInfo
            }
        } else {
            logger.debug("Backup classpath is disabled, use local classpath instead.")
        }
        pathManager.compileRootDir.deleteRecursively()
        val apkInfos = deployTargetManagerInside.getApks()
        check(apkInfos.isNotEmpty()) { "Gradle build succeeded but no APK was found" }
        configurationStore.loadCurrent()?.let { current ->
            val updated = CliRunConfigurationGenerator.fromCompileOptions(current, options, projectInfo)
            configurationStore.save(updated)
            configurationStore.select(updated.id)
        }
        val contextInfo = deployHistoryManager.reInitAfterFullCompiled(
            FullBuildInfo(options.compileCommand, options.buildTarget, System.currentTimeMillis()),
            apkInfos, projectInfo.modules, startCompileTime,
        )
        if (isRemoteCompile) {
            copyGeneratedSourceHelper.copy(projectInfo.modules)
        }
        initCompile(contextInfo, emptyList(), startCompileTime)
        deployStateManagerInside.updateBaselineDeployState()
    }

    private fun recoverDeployContext(reloadProjectModel: Boolean = false): Boolean {
        val recoverInfo = deployHistoryManager.tryGetContextRecoverInfoFromDb(isOnInit = true) ?: return false
        initCompile(recoverInfo.compileContextInfo, recoverInfo.deployedFiles, null, reloadProjectModel)
        deployTargetManagerInside.setApks(recoverInfo.compileContextInfo.apkInfos)
        deployFileManager.setForcedRecompilePaths(
            deployHistoryManager.getForcedRecompilePaths().map { File(pathManager.projectDir, it) }
        )
        fileChangeManager.processFileChanges(recoverInfo.changedFiles, emptyList(), FileChangeSource.RECOVER)
        return true
    }

    internal fun liveCacheSourceHost(): ILiveCacheSourceHost = object : ILiveCacheSourceHost {
        override val pathManager: JuggPathManager get() = this@StandaloneProjectServices.pathManager
        override fun isCompiling(): Boolean = isCompilingProvider()
        override fun <T : Any> tryWithReadSnapshotLocked(
            command: String,
            action: (LiveCacheSourceState) -> T,
        ): T? {
            activity.beginProjectWrite()
            return try {
                taskRunnerManager.tryRunProjectWriteLocked(command, claimRuntimeOwner = false) {
                    action(
                        LiveCacheSourceState(
                            pathManager = this@StandaloneProjectServices.pathManager,
                            ownsPendingCompileLog = deployHistoryManager.ownsPendingCompileLog,
                            compiledSinceLastDeployPaths = deployFileManager.getCompiledSinceLastDeployPaths(),
                            forcedRecompileRelativePaths = deployHistoryManager.getForcedRecompilePaths(),
                            hasPendingStagingOutputs = deployFileManager.getStagingFiles().isNotEmpty(),
                        )
                    )
                }
            } finally {
                activity.endProjectWrite()
            }
        }
    }

    private fun reloadFromDiskAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
        gitFileChangesDetector.cancelPendingRefresh()
        runningTaskStatusManager.isProjectSwitchedThisRun = true
        runningTaskStatusManager.resetHasRun()
        deploymentService.invalidateMemoryCache()
        deployHistoryManager.invalidateCache()
        deployStateManager.isBuildFileChanged = false
        deployStateManager.whatBuildFileChanged = ""
        val recovered = recoverDeployContext(reloadProjectModel = true)
        if (recovered && forcedRecompileRelativePaths.isNotEmpty()) {
            deployFileManager.setForcedRecompilePaths(
                forcedRecompileRelativePaths.map { File(pathManager.projectDir, it) }
            )
        }
        deployStateManagerInside.updateBaselineDeployState()
        return recovered
    }

    private fun clearStateAfterCacheRollback() {
        compilerHelper.juggCompiler = null
        deployTargetManagerInside.setApks(emptyList())
        deployFileManager.init(emptyList(), emptyList(), null)
        runningTaskStatusManager.resetHasRun()
        deploymentService.invalidateMemoryCache()
        deployHistoryManager.invalidateCache()
        deployStateManagerInside.updateBaselineDeployState()
    }

    private fun recoverAfterOwnerChange(change: RuntimeOwnerChangeEvent?) {
        if (change != null) deployHistoryManager.invalidateCache()
        val settingsChanged = JuggSettingsProjectEffects(pathManager, deployHistoryManager).apply()
        if (change == null && !settingsChanged) return
        if (change != null) logger.debug("Recover standalone runtime after owner changed: ${change.previousOwner.runtimeType} -> " +
                change.currentOwner.runtimeType)
        runningTaskStatusManager.isProjectSwitchedThisRun = true
        deploymentService.invalidateMemoryCache()
        if (!recoverDeployContext(reloadProjectModel = true)) {
            compilerHelper.juggCompiler = null
            deployTargetManagerInside.setApks(emptyList())
            deployFileManager.init(emptyList(), emptyList(), null)
            runningTaskStatusManager.resetHasRun()
            refreshChangedFiles()
        }
        deployStateManagerInside.updateBaselineDeployState()
    }

    private fun initCompile(
        compileContextInfo: CompileContextInfo,
        deployedFiles: List<com.sickworm.intellij.jugg.compiler.CompileOutput>,
        startCompileTime: Long?,
        reloadProjectModel: Boolean = false,
    ) {
        deployStateManager.isBuildFileChanged = false
        val apkInfos = if (projectCustomConfigManager.hasEmbeddedApks()) {
            projectCustomConfigManager.fillApkInfosWithEmbeddedApks(
                compileContextInfo.apkInfos, pathManager.localClasspathStoragePathManager.embeddedApkDir,
            )
        } else {
            compileContextInfo.apkInfos
        }
        compileContextManager.setCompileContext(compileContextInfo, reloadProjectModel)
        deployTargetManagerInside.setApks(apkInfos)
        deployFileManager.init(apkInfos, deployedFiles, startCompileTime)
        dependencyChangeManager.init(pathManager.projectInfosDir, compileContextManager.compileContext)
        rebindCompileContext()
        if (monitoringStarted.compareAndSet(false, true)) {
            fileChangeManager.start(fileMonitor) {}
        }
    }

    private fun rebindCompileContext() {
        val context = compileContextManager.compileContext
        deployFileManager.updateModuleInfos(context.modules, context.mappingFile)
        compilerHelper.juggCompiler = JuggCompiler(context, object : com.intellij.openapi.Disposable {
            override fun dispose() = Unit
        })
        fileChangesHandler.init(context)
        fileChangeManager.init(projectDir, context.modules)
        customCompilerManager.init(context)
    }

    private var deployEnvironmentInside: StandaloneDeployEnvironment? = null

    internal fun deployEnvironment(): StandaloneDeployEnvironment {
        deployEnvironmentInside?.let { return it }
        val deviceManager = getDeviceManager()
        return StandaloneDeployEnvironment(
            deviceManager, compileContextManager, logger, deviceManager.adbExecutablePath, applyChangesExecutor,
        ).also {
            deployEnvironmentInside = it
        }
    }

    private fun getDeviceManager(): StandaloneDeviceManager {
        deviceManager?.let { return it }
        check(adbFile.isFile) { "ADB executable not found. Set ANDROID_HOME, ANDROID_SDK_ROOT, or sdk.dir in local.properties." }
        return StandaloneDeviceManager(adbFile).also { manager ->
            resources.register(manager::close)
            deviceManager = manager
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val errors = mutableListOf<Throwable>()
        runCatching { logger.info("Close Jugg standalone project on ${projectDir.absolutePath}") }
            .exceptionOrNull()
            ?.let(errors::add)
        errors += resources.cleanup()
        if (errors.isNotEmpty()) {
            throw errors.first().also { first -> errors.drop(1).forEach(first::addSuppressed) }
        }
    }

    private object ImmediateHostTaskExecutor : IHostTaskExecutor {
        override val isOnEdt: Boolean = false
        override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
    }
}
