package com.sickworm.intellij.jugg.compiler

import com.google.gson.Gson
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.apk.ApkInfoReader
import com.sickworm.intellij.jugg.ai.mcp.util.LastCompileTimestampRegistry
import com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.ICompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import com.sickworm.intellij.jugg.compiler.external.ExternalBuildTarget
import com.sickworm.intellij.jugg.compiler.external.deriveExternalBuildCommand
import com.sickworm.intellij.jugg.compiler.external.matchedPrerequisites
import com.sickworm.intellij.jugg.compiler.external.resolveExternalBuilds
import com.sickworm.intellij.jugg.deploy.*
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.instrument.LibraryTestApkBuildHistory
import com.sickworm.intellij.jugg.deploy.run.IdeDeployState
import com.sickworm.intellij.jugg.gradle.compile.*
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.bean.inferLibraryTestApkHistoryBuildVariant
import com.sickworm.intellij.jugg.ide.bean.requestedGradleTasks
import com.sickworm.intellij.jugg.ide.bean.withGradleCacheRefresh
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.info.ClasspathBackupHelper
import com.sickworm.intellij.jugg.project.info.ExternalBuildInfo
import com.sickworm.intellij.jugg.project.info.ExternalBuildType
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.runtime.CacheRollbackException
import com.sickworm.intellij.jugg.project.runtime.CompileCacheSnapshotStore
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.SwitchBackupAssessment
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.project.dependency.DependencyDiffResultSet
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.server.JuggServer
import com.sickworm.intellij.jugg.server.toRunConfigurationTemplate
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.annotations.TestOnly
import java.io.File

class JuggCompilerHelper(
    private val pathManager: JuggPathManager,
    private val juggServer: JuggServer,
    private val deployTargetManager: IDeployTargetManager,
    private val deployStateManager: IDeployStateManager,
    private val deployFileManager: DeployFileManager,
    private val deployHistoryManager: IDeployHistoryManager,
    private val juggRunningTaskStatusManager: IJuggRunningTaskStatusManager,
    private val compileContextManager: CompileContextManager,
    private val fileChangesHandler: IFileChangesHandler,
    private val dependencyChangeManager: IDependencyChangeManager,
    private val gradleProjectInfoLocalFetchManager: GradleProjectInfoLocalFetchManager,
    private val compileEnvironmentSource: ICompileEnvironmentSource,
    private val gitFileChangesDetector: GitFileChangesDetector,
    taskRunnerManager: TaskRunnerManager,
    private val logger: Logger,
    private val gitChangeChecker: GitChangesCompileChecker = GitChangesCompileChecker(
        gitFileChangesDetector,
        deployFileManager,
        taskRunnerManager,
        logger,
    ),
): AutoCloseable, IIncrementalCompileFallbackChecker {
    companion object {
        private const val FILE_PROCESSING_WAIT_TIMEOUT_MS = 1_000L
        private const val GRADLE_PROJECT_INFO_UNAVAILABLE = "Gradle project info unavailable"

        internal fun formatCacheProgressTitle(
            action: String,
            branchName: String?,
            buildVariant: String?,
        ): String {
            val branch = branchName?.trim()?.takeIf { it.isNotEmpty() }
            val variant = buildVariant?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                branch != null && variant != null -> "$action for $branch ($variant)"
                branch != null -> "$action for $branch"
                variant != null -> "$action for $variant"
                else -> action
            }
        }
    }

    var juggCompiler: JuggCompiler? = null
        set(value) {
            field?.let(Disposer::dispose)
            field = value
        }

    /** Optional snapshot store used for single-shot pre-fallback cache recovery. */
    var cacheSnapshotStore: CompileCacheSnapshotStore? = null

    private var allowLargeIncrementalThisCompile = false
    private var attemptedSwitchBackupThisCompile = false

    private val gradleCompileClientManager = GradleCompileClientManager(
        pathManager.projectDir, compileEnvironmentSource, logger,
    )

    private val dependencyMissingResolver = IncrementalCompileRetryResolverChain(
        listOf(
            GitChangesRetryResolver(gitFileChangesDetector, deployFileManager, logger),
            IncrementalCompileRetryResolver(compileContextManager, gradleProjectInfoLocalFetchManager, logger),
        )
    )

    /**
     * Checks whether incremental compile would fall back to Gradle at query time, without
     * performing any compile operations or triggering git scans.
     *
     * Returns the fallback reason when fallback is required, or null when incremental compile
     * can proceed.
     */
    override fun checkFallback(): String? {
        getInitialFullCompileReason()?.let { return it }
        if (!gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable) {
            return GRADLE_PROJECT_INFO_UNAVAILABLE
        }
        checkDeviceFallback()?.let { return it.failedReason }
        val deployState = deployStateManager.updateDeployState()
        if (!deployState.isReadyIncCompile) {
            return deployState.msg
        }
        checkFilesFallback(deployFileManager.getUncompiledFiles(), logFallback = false)?.let {
            return it.failedReason
        }
        return null
    }

    override fun checkFallback(deployState: JuggDeployState): String? {
        if (!deployHistoryManager.hasBeenFullCompiled) {
            return deployState.msg
        }
        if (!gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable) {
            return GRADLE_PROJECT_INFO_UNAVAILABLE
        }
        checkDeviceFallback(deployState)?.let { return it.failedReason }
        if (!deployState.isReadyIncCompile) {
            return deployState.msg
        }
        checkFilesFallback(deployFileManager.getUncompiledFiles())?.let { return it.failedReason }
        return null
    }

    private fun getInitialFullCompileReason(): String? {
        if (deployHistoryManager.hasBeenFullCompiled) {
            return null
        }
        return deployStateManager.updateDeployState().msg
    }

    @Synchronized
    fun compile(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        isAndroidTestRun: Boolean = false,
    ): CompileTaskResult {
        // Record compile-tool invocation baseline for MCP status/hook gating.
        LastCompileTimestampRegistry.INSTANCE.recordNow(pathManager.projectDir.absolutePath)
        logger.trace("[PERF] JuggCompileHelper.compile entered, thread=${Thread.currentThread().name}")
        val result = doCompile(options, uiHandler, isAndroidTestRun)

        if (uiHandler.isCanceled) {
            logger.warn("Compile canceled.")
            return result.copy(
                isSuccess = false,
                isCanFallback = false,
                failedReason = "Compile canceled",
            )
        }
        return result
    }

    @Synchronized
    private fun doCompile(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        isAndroidTestRun: Boolean,
    ): CompileTaskResult {
        allowLargeIncrementalThisCompile = false
        attemptedSwitchBackupThisCompile = false
        if (deployStateManager.isInitializingIncrementalCompile) {
            logger.info("Waiting Jugg initializing finish...")
            while (deployStateManager.isInitializingIncrementalCompile) {
                Thread.sleep(200)
            }
        }
        if (deployStateManager.hasPendingFileProcessing()) {
            logger.info("Waiting file processing finish...")
            val waitResult = deployStateManager.waitForPendingFileProcessing(FILE_PROCESSING_WAIT_TIMEOUT_MS)
            if (waitResult.isTimeout) {
                logger.debug(
                    "waitForPendingFileProcessing timeout, timeoutMs=$FILE_PROCESSING_WAIT_TIMEOUT_MS, " +
                        "pendingCount=${waitResult.pendingCount}, initialPendingCount=${waitResult.initialPendingCount}, " +
                        "waitedMs=${waitResult.waitedMs}, thread=${Thread.currentThread().name}"
                )
            }
            logger.trace("[PERF] waitForPendingFileProcessing done, cost=${waitResult.waitedMs}ms, thread=${Thread.currentThread().name}")
        }

        // decide gradle compile or incremental compile
        var incrementalResult: CompileTaskResult? = preprocessIncrementalCompile(options, uiHandler)
        val isGradleCompile = incrementalResult != null

        val startTime = System.currentTimeMillis()
        if (uiHandler.isCanceled) {
            return CompileTaskResult.incrementalCanceled(startTime)
        }

        if (!isGradleCompile) {
            uiHandler.onCompileStarted(false, null)
            deployHistoryManager.beforeIncrementalCompile(deployFileManager.getUndeployedFiles())

            incrementalResult = incrementalCompile(uiHandler, options.buildTarget, isAndroidTestRun)

            // Consume the async Git check only when it finished during compilation.
            val foundResult = gitChangeChecker.getAsyncResultIfCompleted()
            if (foundResult?.isFoundNewChangedFiles == true) {
                logger.info("Git check after compile, found ${foundResult.foundFilesSize} new file(s) after compile success, compile again.")
                incrementalResult = incrementalCompile(uiHandler, options.buildTarget, isAndroidTestRun)
            } else if (foundResult != null) {
                logger.debug("Git check after compile found no new changed files.")
            } else {
                logger.debug("Git check after compile but timeout.")
            }

            incrementalResult = incrementalResult.copy(costTime = System.currentTimeMillis() - startTime)
            juggServer.report {
                action = "incremental_compile"
                isSuccess = incrementalResult.isSuccess
                costTime = incrementalResult.costTime
                detail = incrementalResult.failedReason
            }

            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(startTime)
            }

            if (incrementalResult.isSuccess) {
                return incrementalResult
            } else if (!incrementalResult.isCanFallback && !(uiHandler.isCanceled)) {
                logger.warn("\nFound incremental compile error. Please see logs for details.")
                if (!uiHandler.isRpcMode) {
                    logger.warn("Running again without changing any files will fall back to a Gradle build.\n")
                }
                return incrementalResult
            }
        }

        if (!uiHandler.isRpcMode && !deployHistoryManager.isLastFullCompileFailed) {
            maybeBackupBeforeBaselineSwitch(options, uiHandler, incomingCandidateId = null)
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(startTime)
            }
        }

        logger.debug("incremental compile not proceed. Will fall back to gradle compile.")
        if (!uiHandler.isForceGradleCompile) {
            uiHandler.notifyFallbackByBalloon(incrementalResult?.failedReason ?: "See log for details.")
        }

        val gradleOptions = if (uiHandler.isGradleCacheRefreshRequested) {
            options.withGradleCacheRefresh()
        } else {
            options
        }
        uiHandler.onCompileStarted(true, incrementalResult?.failedReason)
        val result = gradleCompile(gradleOptions, uiHandler)
        if (result.isSuccess) {
            JuggSettings.defaultCompileSettings = options.toRunConfigurationTemplate()
        }
        return CompileTaskResult(isSuccess = result.isSuccess,
            isGradleCompile = true,
            isCanFallback = false,
            costTime = System.currentTimeMillis() - startTime,
            failedReason = result.failedReason,
            incrementalFailedReason = incrementalResult?.failedReason,
            errorLog = result.errorLog,
            hasFileChanges = incrementalResult?.hasFileChanges ?: true,
        )
    }

    fun gradleCompile(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        isOnlyFetchResult: Boolean = false,
    ): GradleCompileResult {
        compileContextManager.ensureInitProjectInfoIfAvailable()
        val effectiveOptions = withLibraryTestApkHistory(options)
        GradleWrapperRepairer(logger).repairIfNeeded(
            pathManager.projectDir,
            effectiveOptions.compileCommand,
            normalizeGradlewLineEndings = isWindows && effectiveOptions.isRemoteCompile && !isOnlyFetchResult,
        )
        val isLocalBuildTargetChanged = !effectiveOptions.isRemoteCompile &&
                deployHistoryManager.isBuildTargetChanged(effectiveOptions)
        deployHistoryManager.beforeFullCompiled(deployFileManager.getUndeployedFiles())

        if (effectiveOptions.isRemoteCompile) {
            prepareRemoteProjectInfo(effectiveOptions, uiHandler)
        }

        GradleScriptWriter(pathManager, logger).writeInitGradleFile()
        val client = gradleCompileClientManager.getClient(
            effectiveOptions.isRemoteCompile,
            pathManager.localClasspathStoragePathManager.classpathDir,
        )
        val task = JuggGradleCompileTask(client, effectiveOptions, uiHandler, isOnlyFetchResult, logger)
        val result = task.run()
        if (result.isSuccess) {
            val apkInfos = ApkInfoReader(logger).createApkInfo(result.compileOutputFile)
            deployTargetManager.setApks(apkInfos)
            // reset expect overlay ids after gradle compilation, to avoid using old status if install failed
            deployHistoryManager.lastDeployOverlayIds = emptyMap()
            if (isLocalBuildTargetChanged) {
                compileContextManager.updateCompileContextAfterLocalFetch(effectiveOptions.buildTarget)
            }
        }

        return result
    }

    private fun prepareRemoteProjectInfo(options: JuggGradleCompileOptions, uiHandler: CompileUiHandler) {
        val isCompileCommandChanged = isCompileCommandChanged(options)
        if (!gradleProjectInfoLocalFetchManager.isProjectInfoAvailable || isCompileCommandChanged) {
            uiHandler.updateIndicatorText("Updating Gradle project info...")
            gradleProjectInfoLocalFetchManager.runUpdateIfNeeded(
                isForce = true,
                specificCompileCommand = options.compileCommand,
                buildTarget = options.buildTarget,
                shouldWaitForRemoteInit = true,
            )
            return
        }

        val changedBuildFiles = deployFileManager.getUndeployedFiles().filter {
            it.type == CompileFile.Type.BuildFile
        }
        logger.debug("Remote build changed files: ${changedBuildFiles.map { it.file.name }}")
        if (changedBuildFiles.isEmpty()) {
            return
        }
        val lastBuildModifiedTime = changedBuildFiles.maxOf { it.file.lastModified() }
        gradleProjectInfoLocalFetchManager.markIsNeedUpdate(true, lastBuildModifiedTime)
        if (gradleProjectInfoLocalFetchManager.isNeedUpdate) {
            uiHandler.updateIndicatorText("Updating Gradle project info...")
        }
        gradleProjectInfoLocalFetchManager.runUpdateIfNeeded(
            isForce = false,
            specificCompileCommand = options.compileCommand,
            buildTarget = options.buildTarget,
            shouldWaitForRemoteInit = true,
        )
    }

    private fun withLibraryTestApkHistory(options: JuggGradleCompileOptions): JuggGradleCompileOptions {
        if (options.buildTarget != BuildTarget.ANDROID_TEST) {
            return options
        }
        val projectInfo = compileContextManager.getProjectInfoOrNull() ?: return options
        val buildVariant = inferLibraryTestApkHistoryBuildVariant(options, projectInfo.modules)
            ?: return options
        val requestedTasks = options.requestedGradleTasks()
        val records = LibraryTestApkBuildHistory(pathManager.projectDir, logger = logger)
            .selectRecentForAndroidTest(
                modules = projectInfo.modules,
                buildVariant = buildVariant,
                requestedTasks = requestedTasks,
            )
        if (records.isEmpty()) {
            return options
        }
        val tasks = records.map { it.gradleTask }
        logger.info("Going to build recent library Test APKs: ${tasks.joinToString()}")
        return options.copy(
            libraryTestApkGradleTasks = tasks,
            libraryTestApkOutputPatterns = records.map { it.outputApkPattern },
        )
    }

    /**
     * Check file whether is rollback
     * We need to do it here because file may not change on disk when AsyncFileListener callback
     */
    private fun checkFilesRollback() {
        if (JuggSettings.isCheckChecksumWhenFileChanges) {
            val uncompiledFiles = deployFileManager.getUncompiledFiles()
            val changedBuildFile = uncompiledFiles.find {
                it.type == CompileFile.Type.BuildFile
            }

            val isFirstTimeDeploy = deployFileManager.getDeployedFiles().isEmpty()
            val changedOverlayFiles = uncompiledFiles.filter {
                it.type == CompileFile.Type.Resource || it.type == CompileFile.Type.Asset
            }

            // unnecessary to check if file size is small and no build file changed
            val isShouldCheck = uncompiledFiles.size > JuggSettings.sourceFileSizeToTriggerDetectRollback
                    || (changedBuildFile != null)
                    // some files may regenerate during gradle compile with same content, and it may trigger full overlay deployment
                    // here we check rollback for them
                    || (isFirstTimeDeploy && changedOverlayFiles.isNotEmpty())
            logger.debug("checkFilesRollback file size: ${uncompiledFiles.size}, " +
                    "changedBuildFile: ${changedBuildFile != null}, " +
                    "isFirstTimeDeploy: $isFirstTimeDeploy, changedOverlayFiles: ${changedOverlayFiles.size}, " +
                    "isShouldCheck: $isShouldCheck")

            if (isShouldCheck) {
                gitFileChangesDetector.rollbackUnchangedFiles(uncompiledFiles)
            }
        }
    }

    private fun preprocessIncrementalCompile(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
    ): CompileTaskResult? {
        val gitRefreshResult = gitFileChangesDetector.refreshFileChangesIfHeadChanged()
        val isLastGradleCompileFailed = deployHistoryManager.isLastFullCompileFailed
        logger.debug("preprocessIncrementalCompile isForceInstall ${uiHandler.isForceGradleCompile}, " +
                "gitRefreshResult=$gitRefreshResult")

        if (uiHandler.isForceGradleCompile) {
            return CompileTaskResult.incrementalFailed(true, "Force fallback")
        }
        if (gitRefreshResult == GitFileChangesDetector.GitRefreshResult.FAILED) {
            return CompileTaskResult.incrementalFailed(true, "Git HEAD changed but file refresh failed")
        }

        // Keep the full asynchronous scan for uncommitted changes and missed IDE callbacks.
        gitChangeChecker.checkUndetectedFilesAsync(deployFileManager.getUndeployedFiles())
        var attemptedAutoRecovery = false

        fun tryAutoRecover(reason: String): Boolean {
            if (attemptedAutoRecovery) {
                return false
            }
            attemptedAutoRecovery = true
            return try {
                attemptAutoRecoverBeforeFallback(reason, options, uiHandler)
            } catch (e: Exception) {
                if (e is CacheRollbackException || e is java.util.concurrent.CancellationException ||
                    e is InterruptedException || uiHandler.isCanceled
                ) throw e
                logger.warn("Cache recovery unavailable, retaining the original fallback decision", e)
                false
            }
        }

        fun finishAfterEmbeddedCheck(): CompileTaskResult? {
            if (JuggSettings.isEmbeddedToApk) {
                val isStillNeedEmbedded = uiHandler.confirmEmbeddedToApk()
                if (isStillNeedEmbedded != ConfirmResult.POSITIVE) {
                    JuggSettings.isEmbeddedToApk = false
                }
            }
            return null
        }

        val externalBuildSources = deployFileManager.getUncompiledFiles().filter {
            it.type == CompileFile.Type.ExternalBuildSource
        }
        val hasExternalBuildSources = externalBuildSources.isNotEmpty()
        if (hasExternalBuildSources && options.isRemoteCompile) {
            logger.info("External source changes require local build outputs, forcing remote Gradle full compile.")
            return CompileTaskResult.incrementalFailed(true, "External build output is unavailable locally")
        }

        // Build target switch (APP <-> ANDROID_TEST) requires a full Gradle compile to produce correct APKs.
        if (deployHistoryManager.isBuildTargetChanged(options)) {
            val reason = "Build target changed to ${options.buildTarget}"
            if (tryAutoRecover(reason)) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            logger.info("$reason, forcing Gradle full compile.")
            return CompileTaskResult.incrementalFailed(true, reason)
        }

        val lastCompileCommand = deployHistoryManager.getFullBuildInfo()?.compileCommand
        if (lastCompileCommand != null && lastCompileCommand != options.compileCommand) {
            if (tryAutoRecover("Compile command changed")) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            logger.info("Compile command changed, forcing Gradle full compile. " +
                    "last=$lastCompileCommand current=${options.compileCommand}")
            return CompileTaskResult.incrementalFailed(true, "Compile command changed")
        }

        findExternalBuildFallbackReason(externalBuildSources)?.let { reason ->
            if (externalBuildSources.all { it.file.exists() } && tryAutoRecover(reason)) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            logger.info("$reason, forcing Gradle full compile.")
            return CompileTaskResult.incrementalFailed(true, reason)
        }
        if (hasExternalBuildSources) {
            val taskPaths = externalBuildSources.flatMap { source ->
                resolveExternalBuildTargets(source).flatMap { target ->
                    matchedPrerequisites(target.buildInfo, listOf(source.file)).map { it.taskPath } +
                            listOfNotNull(target.buildInfo.taskPath)
                }
            }.distinct()
            if (lastCompileCommand == null || deriveExternalBuildCommand(lastCompileCommand, taskPaths) == null) {
                val reason = "External build command cannot be derived"
                if (tryAutoRecover(reason)) {
                    return finishAfterEmbeddedCheck()
                }
                if (uiHandler.isCanceled) {
                    return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
                }
                logger.info("External source changes require a derivable Gradle command, forcing Gradle full compile.")
                return CompileTaskResult.incrementalFailed(true, reason)
            }
        }

        getInitialFullCompileReason()?.let { reason ->
            if (tryAutoRecover(reason)) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            return CompileTaskResult.incrementalFailed(true, reason)
        }

        if (gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo &&
            deployHistoryManager.getFullBuildInfo()?.compileCommand != null
        ) {
            logger.info("Waiting Gradle project info rebuild finish...")
            while (gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo) {
                Thread.sleep(200)
            }
        }

        if (!gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable) {
            if (tryAutoRecover(GRADLE_PROJECT_INFO_UNAVAILABLE)) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            logger.info("Gradle project info unavailable, forcing Gradle full compile.")
            return CompileTaskResult.incrementalFailed(true, GRADLE_PROJECT_INFO_UNAVAILABLE)
        }

        val targetDeployState = updateDeployState(uiHandler.targetDeviceSerial)
        checkDeviceFallback(targetDeployState)?.let {
            return it
        }
        if (isLastGradleCompileFailed) {
            if (tryAutoRecover("Last Gradle full compile failed")) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            val deployState = deployStateManager.updateDeployState()
            logger.info("Deploy state ${deployStateManager.deployState} not ready for incremental compile. Return.")
            return CompileTaskResult.incrementalFailed(true, deployState.msg)
        }
        if (!deployFileManager.isNoFileChanges()) {
            checkFilesRollback()
        }

        // Check auto-recovery BEFORE prompting the user for too-many-changes or build-file confirmation.
        val currentUncompiled = deployFileManager.getUncompiledFiles()
        val tooManyChanges = TooManyChanges.evaluate(currentUncompiled)
        if (tooManyChanges != null && tryAutoRecover("Too many file changes")) {
            return finishAfterEmbeddedCheck()
        }
        if (uiHandler.isCanceled) {
            return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
        }

        checkFilesFallback(deployFileManager.getUncompiledFiles(), uiHandler = uiHandler)?.let {
            return it
        }

        if (!deployFileManager.isNoFileChanges()) {
            val changedBuildFiles = deployFileManager.getUncompiledFiles().filter { it.type == CompileFile.Type.BuildFile }
            val isAlreadyDecided = dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE ||
                dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.REBUILD
            if (!isAlreadyDecided && JuggSettings.isEnableInjectGradleCompile && changedBuildFiles.isNotEmpty()) {
                if (tryAutoRecover("${changedBuildFiles.first().file.name} changed")) {
                    return finishAfterEmbeddedCheck()
                }
                if (uiHandler.isCanceled) {
                    return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
                }
            }
            checkLibraryIncrementalCompile(options, uiHandler) // user may cancel in this step
        }

        val deployState = updateDeployState(uiHandler.targetDeviceSerial)
        logger.debug("Try incremental compile. Current state: $deployState")
        if (!deployState.isReadyIncCompile) {
            if (deployState.ideDeployState.state == IdeDeployState.State.OK && tryAutoRecover(deployState.msg)) {
                return finishAfterEmbeddedCheck()
            }
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
            logger.info("Deploy state $deployState not ready for incremental compile. Return.")
            return CompileTaskResult.incrementalFailed(true, deployState.msg)
        }

        return finishAfterEmbeddedCheck()
    }

    /**
     * Evaluates and optionally saves the active baseline before a branch or compile-command switch.
     * Returns true when the user opened the snapshot manager during the prompt so callers can refresh
     * any previously selected incoming recovery candidate.
     */
    private fun maybeBackupBeforeBaselineSwitch(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        incomingCandidateId: String?,
    ): Boolean {
        if (attemptedSwitchBackupThisCompile) {
            return false
        }
        val store = cacheSnapshotStore ?: return false
        if (uiHandler.isForceGradleCompile || uiHandler.isGradleCacheRefreshRequested || uiHandler.isCanceled) {
            return false
        }
        if (JuggSettings.cacheBackupOnCompileCommandChange == JuggSettings.CACHE_BACKUP_NEVER) {
            return false
        }
        attemptedSwitchBackupThisCompile = true

        var currentIncomingId = incomingCandidateId
        var managedSnapshots = false
        var activePolicy: String
        var eligible: SwitchBackupAssessment.Eligible

        while (true) {
            activePolicy = JuggSettings.cacheBackupOnCompileCommandChange
            if (activePolicy == JuggSettings.CACHE_BACKUP_NEVER) {
                return managedSnapshots
            }
            val assessment = store.assessSwitchBackup(
                nextBuildTarget = options.buildTarget,
                nextCompileCommand = options.compileCommand,
                protectedFromEvictionSnapshotId = currentIncomingId,
                skipOnSameBaseline = (activePolicy == JuggSettings.CACHE_BACKUP_ASK),
            )
            eligible = when (assessment) {
                is SwitchBackupAssessment.Skip -> {
                    if (assessment.reason != "noSwitchDetected") {
                        logger.debug("Skipping switch cache backup: ${assessment.reason}")
                    }
                    return managedSnapshots
                }
                is SwitchBackupAssessment.AlreadyBackedUp -> {
                    if (assessment.isCompileCommandChanged) {
                        logger.debug("Skipping compile-command switch cache backup; active baseline already matches ${assessment.snapshotId}.")
                    } else {
                        logger.debug("Skipping branch switch cache backup; active baseline already matches ${assessment.snapshotId}.")
                    }
                    return managedSnapshots
                }
                is SwitchBackupAssessment.Eligible -> assessment
            }

            when (activePolicy) {
                JuggSettings.CACHE_BACKUP_AUTO -> {
                    if (eligible.promptInfo.quotaBlocked) {
                        val reason = eligible.promptInfo.quotaBlockedReason ?: "quota exceeded"
                        logger.warn("Skipping auto cache backup before baseline switch because snapshot quota is full: $reason")
                        uiHandler.notifyCacheBackupQuotaBlocked(
                            reason = reason,
                            currentCount = eligible.promptInfo.currentProjectSnapshotCount,
                            maxCount = eligible.promptInfo.maxSnapshotsPerProject,
                        )
                        return managedSnapshots
                    }
                    break
                }
                JuggSettings.CACHE_BACKUP_ASK -> {
                    when (uiHandler.confirmBackupOnCompileCommandChange(eligible.promptInfo)) {
                        CacheSwitchBackupConfirmResult.BACKUP -> break
                        CacheSwitchBackupConfirmResult.SKIP -> return managedSnapshots
                        CacheSwitchBackupConfirmResult.CANCEL -> {
                            uiHandler.cancel()
                            return managedSnapshots
                        }
                        CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE -> {
                            managedSnapshots = true
                            if (uiHandler.isCanceled) {
                                return managedSnapshots
                            }
                            currentIncomingId = store.findAutoRecoveryCandidate(
                                options.buildTarget,
                                options.compileCommand,
                            )?.id
                            continue
                        }
                    }
                }
                else -> return managedSnapshots
            }
        }
        if (uiHandler.isCanceled) {
            return managedSnapshots
        }

        val backupBranch = eligible.snapshotBranchOverride
            ?: eligible.promptInfo.currentBranch
            ?: eligible.promptInfo.nextBranch
        val backupProgressTitle = formatCacheProgressTitle(
            action = "Backing up Jugg cache",
            branchName = backupBranch,
            buildVariant = eligible.buildVariant,
        )
        val saveResult = try {
            uiHandler.runWithCacheProgress(backupProgressTitle) { progress ->
                store.saveSnapshotForSwitch(
                    protectedFromEvictionSnapshotId = currentIncomingId,
                    progress = progress,
                    overrideSnapshotBranch = eligible.snapshotBranchOverride,
                    overrideSnapshotHeadCommit = eligible.snapshotHeadCommitOverride,
                    isBranchChanged = eligible.promptInfo.isBranchChanged,
                    isCompileCommandChanged = eligible.promptInfo.isCompileCommandChanged,
                )
            }
        } catch (_: java.util.concurrent.CancellationException) {
            logger.info("Compilation cache backup was canceled by user.")
            uiHandler.cancel()
            return managedSnapshots
        } catch (e: Exception) {
            logger.warn("Compilation cache backup failed before baseline switch; continuing.", e)
            uiHandler.notifyByBalloon("Cache backup failed: ${e.message ?: e.javaClass.simpleName}")
            return managedSnapshots
        }
        if (uiHandler.isCanceled) {
            return managedSnapshots
        }
        if (saveResult.isSuccess) {
            @Suppress("UNCHECKED_CAST")
            val evictedLabels = (saveResult.data["evictedSnapshotLabels"] as? List<*>)
                ?.mapNotNull { it as? String }
                .orEmpty()
            if (evictedLabels.isNotEmpty()) {
                logger.info("Backed up compilation cache snapshot ${saveResult.data["snapshotId"]} before baseline switch; " +
                        "removed oldest: ${evictedLabels.joinToString(", ")}.")
                if (activePolicy == JuggSettings.CACHE_BACKUP_AUTO) {
                    val savedLabel = (saveResult.data["snapshotLabel"] as? String)
                        ?: backupBranch
                        ?: (saveResult.data["snapshotId"] as? String).orEmpty()
                    val maxCount = (saveResult.data["maxSnapshotsPerProject"] as? Number)?.toInt()
                        ?: JuggSettings.maxCacheSnapshotsPerProject.coerceAtLeast(1)
                    val remainingSlots = (saveResult.data["remainingProjectSlots"] as? Number)?.toInt() ?: 0
                    val currentCount = (maxCount - remainingSlots).coerceAtLeast(1)
                    uiHandler.notifyCacheBackupEvicted(savedLabel, evictedLabels, currentCount, maxCount)
                }
            } else {
                logger.info("Backed up compilation cache snapshot ${saveResult.data["snapshotId"]} before baseline switch.")
            }
        } else if (saveResult.reason == "targetSnapshotOccupiesSlot") {
            logger.debug("Skipping switch cache backup to preserve incoming recovery snapshot: ${saveResult.message}")
        } else if (saveResult.reason == "quotaExceeded") {
            val currentCount = (saveResult.data["currentProjectCount"] as? Number)?.toInt()
                ?: eligible.promptInfo.currentProjectSnapshotCount
            val maxCount = (saveResult.data["maxSnapshotsPerProject"] as? Number)?.toInt()
                ?: eligible.promptInfo.maxSnapshotsPerProject
            logger.warn("Compilation cache backup skipped before baseline switch due to quota: ${saveResult.message}")
            uiHandler.notifyCacheBackupQuotaBlocked(
                reason = eligible.promptInfo.quotaBlockedReason ?: "cache snapshot quota exceeded",
                currentCount = currentCount,
                maxCount = maxCount,
            )
        } else {
            logger.warn("Compilation cache backup skipped before baseline switch: ${saveResult.message}")
            uiHandler.notifyByBalloon("Cache backup skipped: ${saveResult.message}")
        }
        return managedSnapshots
    }

    private fun attemptAutoRecoverBeforeFallback(
        originalReason: String,
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
    ): Boolean {
        val store = cacheSnapshotStore ?: return false
        if (uiHandler.isForceGradleCompile || uiHandler.isGradleCacheRefreshRequested || uiHandler.isCanceled) {
            return false
        }
        var candidate = store.findAutoRecoveryCandidate(options.buildTarget, options.compileCommand)

        // Evaluate switch backup before returning on a missing candidate so the backup prompt precedes
        // TooManyChanges and Build file changes dialogs (matching compile-command switch order).
        if (!uiHandler.isRpcMode && !deployHistoryManager.isLastFullCompileFailed) {
            val managedSnapshots = maybeBackupBeforeBaselineSwitch(options, uiHandler, incomingCandidateId = candidate?.id)
            if (uiHandler.isCanceled) {
                return false
            }
            if (managedSnapshots) {
                candidate = store.findAutoRecoveryCandidate(options.buildTarget, options.compileCommand)
            }
        }

        val recoveryCandidate = candidate ?: return false
        if (store.isRedundantAutoRecoveryCandidate(recoveryCandidate)) {
            logger.debug("Skipping auto-recovery from snapshot ${recoveryCandidate.id} " +
                    "(originalReason=$originalReason): active baseline already matches or supersedes it.")
            return false
        }
        val allowChangedBuildFiles =
            dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE
        store.preflightAutoRecovery(recoveryCandidate, allowChangedBuildFiles = allowChangedBuildFiles)?.let { reason ->
            logger.info("Skipping auto-recovery from snapshot ${recoveryCandidate.id} before restore UI " +
                    "(originalReason=$originalReason, detail=$reason).")
            return false
        }

        // Isolate the candidate reload from any in-flight Git jobs scheduled for the previous baseline.
        gitChangeChecker.cancelAsyncCheck()
        gitFileChangesDetector.cancelPendingRefresh()

        val restoreProgressTitle = formatCacheProgressTitle(
            action = "Restoring Jugg cache",
            branchName = recoveryCandidate.branchName,
            buildVariant = recoveryCandidate.buildVariant,
        )
        val result = try {
            if (!uiHandler.isRpcMode) {
                uiHandler.runWithCacheProgress(restoreProgressTitle) { progress ->
                    store.tryAutoRecover(recoveryCandidate, progress) {
                        isPrecheckSatisfiedAfterAutoRecovery(options, uiHandler)
                    }
                }
            } else {
                store.tryAutoRecover(recoveryCandidate) {
                    isPrecheckSatisfiedAfterAutoRecovery(options, uiHandler)
                }
            }
        } catch (_: java.util.concurrent.CancellationException) {
            logger.info("Compilation cache restore was canceled by user.")
            uiHandler.cancel()
            return false
        }
        if (!uiHandler.isCanceled) {
            gitChangeChecker.checkUndetectedFilesAsync(deployFileManager.getUndeployedFiles())
        }
        if (result.isRecovered) {
            val pendingCount = deployFileManager.getUndeployedFiles().size
            logger.info("Auto-recovered cache snapshot ${result.snapshotId} before Gradle fallback " +
                    "(originalReason=$originalReason, pendingFiles=$pendingCount, cost=${result.costMs}ms).")
            return true
        }
        logger.info("Auto-recovery from snapshot ${recoveryCandidate.id} did not resolve fallback " +
                "(originalReason=$originalReason, detail=${result.failureReason}, cost=${result.costMs}ms); keeping original fallback decision.")
        return false
    }

    private fun isPrecheckSatisfiedAfterAutoRecovery(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
    ): Boolean {
        if (uiHandler.isCanceled) return false
        if (!deployHistoryManager.hasBeenFullCompiled || deployHistoryManager.isLastFullCompileFailed) return false
        if (!gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable) return false
        if (deployHistoryManager.isBuildTargetChanged(options)) return false
        val restoredCommand = deployHistoryManager.getFullBuildInfo()?.compileCommand
        if (restoredCommand != null && restoredCommand != options.compileCommand) return false

        val uncompiledBeforeRollback = deployFileManager.getUncompiledFiles()
        val externalBuildSources = uncompiledBeforeRollback.filter { it.type == CompileFile.Type.ExternalBuildSource }
        if (externalBuildSources.isNotEmpty()) {
            if (options.isRemoteCompile) return false
            if (findExternalBuildFallbackReason(externalBuildSources) != null) return false
            val taskPaths = externalBuildSources.flatMap { source ->
                resolveExternalBuildTargets(source).flatMap { target ->
                    matchedPrerequisites(target.buildInfo, listOf(source.file)).map { it.taskPath } +
                            listOfNotNull(target.buildInfo.taskPath)
                }
            }.distinct()
            if (restoredCommand == null || deriveExternalBuildCommand(restoredCommand, taskPaths) == null) return false
        }

        if (!deployFileManager.isNoFileChanges()) {
            checkFilesRollback()
        }
        val uncompiled = deployFileManager.getUncompiledFiles()
        if (TooManyChanges.evaluate(uncompiled) != null) return false
        if (uncompiled.any { it.type == CompileFile.Type.BuildFile } &&
            dependencyChangeManager.changeStatus != IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE
        ) {
            return false
        }
        val deployState = updateDeployState(uiHandler.targetDeviceSerial)
        if (checkDeviceFallback(deployState) != null) return false
        return deployState.isReadyIncCompile
    }

    private fun updateDeployState(targetDeviceSerial: String?): JuggDeployState {
        if (targetDeviceSerial == null) {
            return deployStateManager.updateDeployState()
        }
        val targetDevice = deployTargetManager.getTargetDevices(targetDeviceSerial).firstOrNull()
            ?: return JuggDeployState(
                JuggDeployState.State.NOTHING_CAN_DO,
                "Device $targetDeviceSerial is not online.",
                IdeDeployState(IdeDeployState.State.INVALID_DEVICE, "device is not online"),
            )
        return deployStateManager.updateDeployState(targetDevice)
    }

    /**
     * Resolves every external input before the incremental compile starts. Any input without usable
     * metadata, task or artifact contract, and any removed input, forces a full Gradle build instead
     * of a partial external build.
     */
    private fun findExternalBuildFallbackReason(files: List<ChangedFile>): String? {
        files.forEach { file ->
            if (!file.file.exists()) {
                return "External build source was removed, full Gradle compile required"
            }
            val targets = resolveExternalBuildTargets(file)
            if (targets.isEmpty()) {
                return "External build metadata not found"
            }
            targets.firstOrNull { !it.buildInfo.isSupported }?.buildInfo?.let { buildInfo ->
                return buildInfo.unsupportedReason ?: "External build is not supported"
            }
        }
        return null
    }

    private fun resolveExternalBuildTargets(file: ChangedFile): List<ExternalBuildTarget> {
        val modules = runCatching { compileContextManager.compileContext.modules.values.toList() }
            .getOrDefault(emptyList())
        val hasAnchor = modules.any { module ->
            module.name == file.module.name &&
                    module.moduleRootDir.absoluteFile.normalize() == file.module.moduleRootDir.absoluteFile.normalize()
        }
        return resolveExternalBuilds(if (hasAnchor) modules else modules + file.module, file.file)
    }

    private fun isCompileCommandChanged(options: JuggGradleCompileOptions): Boolean {
        val lastCompileCommand = deployHistoryManager.getFullBuildInfo()?.compileCommand
        return lastCompileCommand != null && lastCompileCommand != options.compileCommand
    }

    /**
     * @return need fallback when result is not null
     */
    private fun checkDeviceFallback(): CompileTaskResult? {
        return checkDeviceFallback(deployStateManager.updateDeployState())
    }

    private fun checkDeviceFallback(deployState: JuggDeployState): CompileTaskResult? {
        if (!deployState.isReadyDeploy) {
            if (deployState.ideDeployState.state == IdeDeployState.State.INVALID_DEVICE) {
                logger.info("Device not ready for incremental compile(${deployState.ideDeployState.message}). Return.")
                return CompileTaskResult.incrementalFailed(true, deployState.ideDeployState.message)
            }
        }

        return null
    }

    /**
     * @return need fallback when result is not null
     */
    private fun checkFilesFallback(
        undeployedFiles: List<ChangedFile>,
        logFallback: Boolean = true,
        uiHandler: CompileUiHandler? = null,
    ): CompileTaskResult? {
        val tooManyChanges = TooManyChanges.evaluate(undeployedFiles)
        if (tooManyChanges != null) {
            logger.debug("javaSourceSize: ${tooManyChanges.javaFileCount}, " +
                    "kotlinSourceFiles ${tooManyChanges.kotlinFileCount}")
            val confirm = uiHandler?.confirmTooManyChanges(tooManyChanges) ?: TooManyChangesConfirmResult.FALLBACK
            TooManyChanges.applyUserChoice(
                info = tooManyChanges,
                confirm = confirm,
                logger = logger,
                logFallback = logFallback,
                onContinue = { allowLargeIncrementalThisCompile = true },
                onCancel = { uiHandler?.cancel() },
            )?.let { return it }
        }

        return null
    }

    private fun checkLibraryIncrementalCompile(options: JuggGradleCompileOptions, uiHandler: CompileUiHandler) {
        val changedBuildFiles = deployFileManager.getUncompiledFiles().filter {
            it.type == CompileFile.Type.BuildFile
        }
        var isIncrementalCompileLibrary = dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE
        val isFallback = dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.REBUILD
        logger.debug("checkLibraryIncrementalCompile forceIncrementalCompile: $isIncrementalCompileLibrary")
        if (!isIncrementalCompileLibrary && !isFallback && JuggSettings.isEnableInjectGradleCompile && changedBuildFiles.isNotEmpty()) {
            val lastBuildFilesMap = deployHistoryManager.getLastBuildFiles(changedBuildFiles)
            val step1Result = uiHandler.confirmBuildChanges(lastBuildFilesMap.map { it.first.file to it.second })
            var step2Result = ConfirmResult.INVALID
            logger.debug("isConfirmIncrementalCompile: result $step1Result")
            if (step1Result == BuildChangesConfirmResult.FIND_CHANGE) {
                logger.info("Jugg: Start reading dependencies from Gradle...\n")
                uiHandler.notifyByBalloon("Start reading dependencies from Gradle...")
                val startTime = System.currentTimeMillis()
                val runResult = runGradleLibraryDiff(options, uiHandler.createOutputParser())
                val costTime = (System.currentTimeMillis() - startTime) / 1000
                logger.info("\nJugg: Finish reading dependencies from Gradle, cost ${costTime}s.\n")
                step2Result = uiHandler.confirmDependencyChanges(runResult)

                if (step2Result != ConfirmResult.CANCEL) {
                    dependencyChangeManager.applyDependencyChangeDecision(runResult, step2Result.isConfirmed)
                }

                if (step2Result == ConfirmResult.POSITIVE) {
                    compileContextManager.updateTempLibraries(
                        runResult?.diffResultWithFull?.newLibraryDependencies,
                        runResult?.diffResultWithFull?.oldLibraryDependencies,
                    )
                }
            } else if (step1Result == BuildChangesConfirmResult.IGNORE_CHANGE) {
                dependencyChangeManager.onConfirmIncrementalCompile(true)
            } else {
                dependencyChangeManager.onConfirmIncrementalCompile(false)
            }
            isIncrementalCompileLibrary = dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE

            juggServer.report {
                action = "check_dependency_incremental_compile"
                detail = Gson().toJson(mapOf(
                    "confirm_step_1" to step1Result.toString(),
                    "confirm_step_2" to step2Result.toString(),
                ))
            }

            if (step1Result == BuildChangesConfirmResult.CANCEL || step2Result == ConfirmResult.CANCEL) {
                uiHandler.cancel()
                return
            }
        }

        val isNeedRebuild = changedBuildFiles.isNotEmpty()
        if (isNeedRebuild && !isIncrementalCompileLibrary) {
            deployStateManager.isBuildFileChanged = true
            deployStateManager.whatBuildFileChanged = changedBuildFiles.firstOrNull()?.file?.name ?: "null"
            logger.info("${deployStateManager.whatBuildFileChanged} changed, need rebuild")
        } else {
            deployStateManager.isBuildFileChanged = false
            deployStateManager.whatBuildFileChanged = ""
        }
    }

    private fun runGradleLibraryDiff(options: JuggGradleCompileOptions, outputListener: IGradleCompileClient.TerminalOutputListener): DependencyDiffResultSet? {
        GradleScriptWriter(pathManager, logger).writeInitGradleFile()
        val client = gradleCompileClientManager.getClient(options.isRemoteCompile, pathManager.localClasspathStoragePathManager.classpathDir)
        client.terminalOutputListener = outputListener
        client.login(options)

        val deployHistoryData = deployHistoryManager.getDeployHistoryData()
        val incDeployTimes = deployHistoryData?.incDeployTimes ?: 0
        logger.debug("incDeployTimes: $incDeployTimes")
        return client.fetchLibraryChanges(incDeployTimes)
    }

    @TestOnly
    fun incrementalCompile(
        uiHandler: CompileUiHandler,
        buildTarget: BuildTarget = BuildTarget.APP,
        isAndroidTestRun: Boolean = false,
    ): CompileTaskResult {

        val compiler = juggCompiler ?: run {
            logger.warn("Jugg compiler not init, may some error occurs. please see log for details")
            return CompileTaskResult.incrementalFailed(true, "Jugg compiler not init")
        }

        if (deployFileManager.isNoFileChanges() && !dependencyChangeManager.isNeedCompilation) {
            val uncompiledFiles = deployFileManager.getUncompiledFiles()
            if (uncompiledFiles.isEmpty() && buildTarget == BuildTarget.ANDROID_TEST && isAndroidTestRun) {
                logger.info("No file changes for androidTest, but current run should deploy directly.")
                notifyEmptyCompile(uiHandler)
                return CompileTaskResult.incrementalSuccess(
                    CompileResult.empty(uiHandler.createCompileStatusHolder()),
                ).copy(hasFileChanges = false)
            }

            val deviceSerials = deployTargetManager.getTargetDeviceSerialList(uiHandler.targetDeviceSerial)
            if (juggRunningTaskStatusManager.isFirstTimeRun(deviceSerials)) {
                if (uncompiledFiles.isEmpty()) {
                    logger.info("No file changes, but it's first time run, deploy directly.")
                    notifyEmptyCompile(uiHandler)
                    return CompileTaskResult.incrementalSuccess(CompileResult.empty(uiHandler.createCompileStatusHolder()))
                } else {
                    logger.info("No file changes, but last compilation not finished" +
                            ", will run with incremental compile.")
                }
            } else if (juggRunningTaskStatusManager.isProjectSwitchedThisRun) {
                if (uncompiledFiles.isEmpty()) {
                    logger.info("No file changes, but project switched since last run, deploy directly.")
                    notifyEmptyCompile(uiHandler)
                    return CompileTaskResult.incrementalSuccess(CompileResult.empty(uiHandler.createCompileStatusHolder()))
                } else {
                    logger.info("No file changes, but project switched since last run" +
                            ", will run with incremental compile.")
                }
            } else if (uiHandler.isDebugRun && uncompiledFiles.isEmpty()) {
                logger.info("No file changes for debug run, deploy directly.")
                notifyEmptyCompile(uiHandler)
                return CompileTaskResult.incrementalSuccess(
                    CompileResult.empty(uiHandler.createCompileStatusHolder()),
                ).copy(hasFileChanges = false)
            } else {
                val confirmResult =
                    if (!JuggSettings.isConfirmFallbackWhenNoFileChanges) {
                        ConfirmResult.POSITIVE
                    } else {
                        val r = uiHandler.confirmFallbackWhenNoFileChanges()
                        r
                    }

                when (confirmResult) {
                    ConfirmResult.POSITIVE -> {
                        // fallback to gradle compile
                        logger.info("No file changes. will fallback to gradle compile.")
                        return CompileTaskResult.incrementalFailed(true, "No file changes", hasFileChanges = false)
                    }
                    ConfirmResult.CANCEL, ConfirmResult.LEFT -> {
                        // just stop compile
                        uiHandler.cancel()
                        return CompileTaskResult.incrementalFailed(false, "No file changes", hasFileChanges = false)
                    }
                    ConfirmResult.NEGATIVE -> {
                        logger.info("No file changes, dry deploy once.")
                    }
                    else -> {
                        // continue
                    }
                }
            }
        }

        // read all undeployed files
        val allUndeployedFiles = deployFileManager.getUndeployedFiles()
        val missingUndeployedFiles = allUndeployedFiles.filter { !it.file.exists() }
        if (missingUndeployedFiles.isNotEmpty()) {
            logger.warn("Skipping missing source files (likely renamed or deleted): " +
                    missingUndeployedFiles.joinToString { it.file.path })
            deployFileManager.removeChangedFile(missingUndeployedFiles.map { it.file })
        }
        val undeployedFiles = allUndeployedFiles.filter { it.file.exists() }.toMutableList()
        // remove gradle files from undeployed files, it can not be compiled
        // since we go into this method, then it must be an incremental compile
        val buildFileFiles = undeployedFiles.filter { it.type == CompileFile.Type.BuildFile }
        undeployedFiles.removeAll(buildFileFiles)

        if (dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE) {
            // user select libraries incremental compile, add them to undeployed files
            val undeployedLibraries = dependencyChangeManager.getNewLibraryFiles()
            undeployedFiles.addAll(undeployedLibraries)
            logger.debug("Dependency changed, will recompile libraries: $undeployedLibraries")

            // mark gradle files as compiled, to detect isNoFileChanges()
            deployFileManager.updateUncompiledFiles(buildFileFiles.map {
                CompileFile(it.type, it.file, it.baseDir, it.module, it.extraInfo)
            }, emptyList())
        }

        val incrementalCompilerHelper = IncrementalCompilerHelper(
            compiler,
            pathManager,
            deployStateManager,
            deployFileManager,
            fileChangesHandler,
            dependencyMissingResolver,
            logger,
            resolveTargetDevice(uiHandler.targetDeviceSerial),
            skipTooManyChangesCheck = allowLargeIncrementalThisCompile,
        )
        return incrementalCompilerHelper.compile(undeployedFiles, uiHandler, uiHandler.createCompileStatusHolder())
    }

    private fun resolveTargetDevice(targetDeviceSerial: String?): IDevice? {
        return targetDeviceSerial?.let { deployTargetManager.getTargetDevices(it).firstOrNull() }
    }

    private fun notifyEmptyCompile(uiHandler: CompileUiHandler) {
        uiHandler.notifyByBalloon("Compiling ${deployFileManager.getCompiledFiles().size} files...")
    }

    fun warmUp() {
        juggCompiler?.warmUp()
    }

    /**
     * Fetch classpath from gradle compile client.
     */
    fun fetchClasspath(
        isRemote: Boolean,
        projectInfo: JuggProjectInfo,
        progressIndicator: ProgressIndicator?,
        coroutineScope: CoroutineScope,
    ): JuggProjectInfo? {
        val client = gradleCompileClientManager.getClient(isRemote, pathManager.localClasspathStoragePathManager.classpathDir)
        val classpathBackupHelper = ClasspathBackupHelper(client, progressIndicator, coroutineScope, logger)
        return classpathBackupHelper.fetch(projectInfo)
    }

    fun beginRemoteBuildSession() {
        gradleCompileClientManager.beginRemoteBuildSession()
    }

    fun endRemoteBuildSession() {
        gradleCompileClientManager.endRemoteBuildSession()
    }

    override fun close() {
        juggCompiler = null
        gradleCompileClientManager.close()
    }
}

private class GradleCompileClientManager(
    private val projectDir: File,
    private val compileEnvironmentSource: ICompileEnvironmentSource,
    private val logger: Logger,
) : AutoCloseable {

    private var isCacheRemoteClient: Boolean? = null
    private var cacheClient: IGradleCompileClient? = null
    private var localClientEnvSignature: String? = null
    @Volatile
    private var isRemoteBuildSessionActive: Boolean = false

    fun beginRemoteBuildSession() {
        isRemoteBuildSessionActive = true
        if (isCacheRemoteClient == true) {
            cacheClient?.beginRemoteBuildSession()
        }
    }

    fun endRemoteBuildSession() {
        isRemoteBuildSessionActive = false
        cacheClient?.endRemoteBuildSession()
    }

    fun getClient(isRemote: Boolean, localClasspathStorageDir: File): IGradleCompileClient {
        val cacheClient = cacheClient
        val isCacheRemoteClient = isCacheRemoteClient
        val currentLocalEnv = if (isRemote) {
            null
        } else {
            compileEnvironmentSource.buildCompileEnv(logger)
        }
        val currentLocalEnvSignature = currentLocalEnv?.joinToString(separator = "\n")
        val isNeedRecreateLocalClient =
            !isRemote && cacheClient != null && isCacheRemoteClient == false &&
                localClientEnvSignature != currentLocalEnvSignature

        return if (cacheClient != null && isCacheRemoteClient == isRemote && !isNeedRecreateLocalClient) {
            cacheClient
        } else {
            if (isNeedRecreateLocalClient) {
                logger.debug("Recreate LocalGradleCompileClient because compile env changed.")
            }
            cacheClient?.dispose()
            val newClient = if (isRemote)
                RemoteGradleCompileClient(projectDir, logger = logger)
            else
                LocalGradleCompileClient(
                    projectDir,
                    localClasspathStorageDir,
                    currentLocalEnv,
                    logger,
                )
            this.cacheClient = newClient
            this.isCacheRemoteClient = isRemote
            this.localClientEnvSignature = currentLocalEnvSignature
            if (isRemote && isRemoteBuildSessionActive) {
                newClient.beginRemoteBuildSession()
            }
            newClient
        }
    }

    override fun close() {
        isRemoteBuildSessionActive = false
        cacheClient?.endRemoteBuildSession()
        cacheClient?.dispose()
        cacheClient = null
    }
}
