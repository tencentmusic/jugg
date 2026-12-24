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

    private sealed class LocalEligibility {
        data object Ready : LocalEligibility()
        data class ImmediateFallback(val result: CompileTaskResult) : LocalEligibility()
        data class NeedsReconciliation(
            val reason: String,
            val onNotRecovered: () -> CompileTaskResult?,
        ) : LocalEligibility()
    }

    private enum class BaselineReconciliationResult {
        RECOVERED,
        CANCELED,
        NOT_RECOVERED,
    }

    private data class PreprocessOutcome(
        val fallbackResult: CompileTaskResult?,
        val reconciled: Boolean,
    )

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
        val preprocess = preprocessIncrementalCompile(options, uiHandler)
        var incrementalResult: CompileTaskResult? = preprocess.fallbackResult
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

        if (!preprocess.reconciled) {
            reconcileBaselineIfNeeded(
                originalReason = incrementalResult?.failedReason ?: "Gradle fallback",
                options = options,
                uiHandler = uiHandler,
                allowRecovery = false,
            )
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
    ): PreprocessOutcome {
        val gitRefreshResult = gitFileChangesDetector.refreshFileChangesIfHeadChanged()
        logger.debug("preprocessIncrementalCompile isForceInstall ${uiHandler.isForceGradleCompile}, " +
                "gitRefreshResult=$gitRefreshResult")

        if (uiHandler.isForceGradleCompile) {
            return PreprocessOutcome(CompileTaskResult.incrementalFailed(true, "Force fallback"), reconciled = false)
        }
        if (gitRefreshResult == GitFileChangesDetector.GitRefreshResult.FAILED) {
            return PreprocessOutcome(
                CompileTaskResult.incrementalFailed(true, "Git HEAD changed but file refresh failed"),
                reconciled = false,
            )
        }

        // Keep the full asynchronous scan for uncommitted changes and missed IDE callbacks.
        gitChangeChecker.checkUndetectedFilesAsync(deployFileManager.getUndeployedFiles())

        return when (val eligibility = evaluateIncrementalEligibility(options, uiHandler)) {
            LocalEligibility.Ready -> {
                PreprocessOutcome(finishAfterEmbeddedCheck(uiHandler), reconciled = false)
            }
            is LocalEligibility.ImmediateFallback -> {
                PreprocessOutcome(eligibility.result, reconciled = false)
            }
            is LocalEligibility.NeedsReconciliation -> {
                val result = when (reconcileBaselineIfNeeded(eligibility.reason, options, uiHandler)) {
                    BaselineReconciliationResult.RECOVERED -> finishAfterEmbeddedCheck(uiHandler)
                    BaselineReconciliationResult.CANCELED -> CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
                    BaselineReconciliationResult.NOT_RECOVERED -> eligibility.onNotRecovered()
                }
                PreprocessOutcome(result, reconciled = true)
            }
        }
    }

    /**
     * Pure local eligibility check for incremental compilation with zero backup/restore/dialog side effects.
     * Shared by [preprocessIncrementalCompile] and [isPrecheckSatisfiedAfterAutoRecovery].
     */
    private fun evaluateIncrementalEligibility(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        waitForProjectInfoRebuild: Boolean = true,
    ): LocalEligibility {
        val externalBuildSources = deployFileManager.getUncompiledFiles().filter {
            it.type == CompileFile.Type.ExternalBuildSource
        }
        val hasExternalBuildSources = externalBuildSources.isNotEmpty()
        if (hasExternalBuildSources && options.isRemoteCompile) {
            logger.info("External source changes require local build outputs, forcing remote Gradle full compile.")
            return LocalEligibility.ImmediateFallback(
                CompileTaskResult.incrementalFailed(true, "External build output is unavailable locally"),
            )
        }

        // Build target switch (APP <-> ANDROID_TEST) requires a full Gradle compile to produce correct APKs.
        if (deployHistoryManager.isBuildTargetChanged(options)) {
            val reason = "Build target changed to ${options.buildTarget}"
            return LocalEligibility.NeedsReconciliation(reason) {
                logger.info("$reason, forcing Gradle full compile.")
                CompileTaskResult.incrementalFailed(true, reason)
            }
        }

        val lastCompileCommand = deployHistoryManager.getFullBuildInfo()?.compileCommand
        if (lastCompileCommand != null && lastCompileCommand != options.compileCommand) {
            return LocalEligibility.NeedsReconciliation("Compile command changed") {
                logger.info("Compile command changed, forcing Gradle full compile. " +
                        "last=$lastCompileCommand current=${options.compileCommand}")
                CompileTaskResult.incrementalFailed(true, "Compile command changed")
            }
        }

        findExternalBuildFallbackReason(externalBuildSources)?.let { reason ->
            return if (externalBuildSources.all { it.file.exists() }) {
                LocalEligibility.NeedsReconciliation(reason) {
                    logger.info("$reason, forcing Gradle full compile.")
                    CompileTaskResult.incrementalFailed(true, reason)
                }
            } else {
                logger.info("$reason, forcing Gradle full compile.")
                LocalEligibility.ImmediateFallback(CompileTaskResult.incrementalFailed(true, reason))
            }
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
                return LocalEligibility.NeedsReconciliation(reason) {
                    logger.info("External source changes require a derivable Gradle command, forcing Gradle full compile.")
                    CompileTaskResult.incrementalFailed(true, reason)
                }
            }
        }

        getInitialFullCompileReason()?.let { reason ->
            return LocalEligibility.NeedsReconciliation(reason) {
                CompileTaskResult.incrementalFailed(true, reason)
            }
        }

        if (waitForProjectInfoRebuild &&
            gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo &&
            deployHistoryManager.getFullBuildInfo()?.compileCommand != null
        ) {
            logger.info("Waiting Gradle project info rebuild finish...")
            while (gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo) {
                Thread.sleep(200)
            }
        }

        if (!gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable) {
            return LocalEligibility.NeedsReconciliation(GRADLE_PROJECT_INFO_UNAVAILABLE) {
                logger.info("Gradle project info unavailable, forcing Gradle full compile.")
                CompileTaskResult.incrementalFailed(true, GRADLE_PROJECT_INFO_UNAVAILABLE)
            }
        }

        val targetDeployState = updateDeployState(uiHandler.targetDeviceSerial)
        checkDeviceFallback(targetDeployState)?.let {
            return LocalEligibility.ImmediateFallback(it)
        }
        if (deployHistoryManager.isLastFullCompileFailed) {
            return LocalEligibility.NeedsReconciliation("Last Gradle full compile failed") {
                val deployState = deployStateManager.updateDeployState()
                logger.info("Deploy state ${deployStateManager.deployState} not ready for incremental compile. Return.")
                CompileTaskResult.incrementalFailed(true, deployState.msg)
            }
        }
        if (!deployFileManager.isNoFileChanges()) {
            checkFilesRollback()
        }

        val currentUncompiled = deployFileManager.getUncompiledFiles()
        val tooManyChanges = TooManyChanges.evaluate(currentUncompiled)
        val hasFileChanges = !deployFileManager.isNoFileChanges()
        val changedBuildFiles = if (hasFileChanges) {
            currentUncompiled.filter { it.type == CompileFile.Type.BuildFile }
        } else {
            emptyList()
        }
        val hasUnresolvedBuildFileChanges = changedBuildFiles.isNotEmpty() &&
            dependencyChangeManager.changeStatus != IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE

        if (tooManyChanges != null || hasUnresolvedBuildFileChanges) {
            val recoveryReason = if (tooManyChanges != null) {
                "Too many file changes"
            } else {
                "${changedBuildFiles.first().file.name} changed"
            }
            return LocalEligibility.NeedsReconciliation(recoveryReason) {
                resolveInteractiveFallback(options, uiHandler)
            }
        }

        // Clear any stale build-file flag from a previous run before evaluating deployState, matching
        // checkLibraryIncrementalCompile() when no unresolved build-file changes remain.
        deployStateManager.isBuildFileChanged = false
        deployStateManager.whatBuildFileChanged = ""

        val deployState = updateDeployState(uiHandler.targetDeviceSerial)
        logger.debug("Try incremental compile. Current state: $deployState")
        if (!deployState.isReadyIncCompile) {
            return if (deployState.ideDeployState.state == IdeDeployState.State.OK) {
                LocalEligibility.NeedsReconciliation(deployState.msg) {
                    logger.info("Deploy state $deployState not ready for incremental compile. Return.")
                    CompileTaskResult.incrementalFailed(true, deployState.msg)
                }
            } else {
                logger.info("Deploy state $deployState not ready for incremental compile. Return.")
                LocalEligibility.ImmediateFallback(CompileTaskResult.incrementalFailed(true, deployState.msg))
            }
        }

        return LocalEligibility.Ready
    }

    private fun resolveInteractiveFallback(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
    ): CompileTaskResult? {
        checkFilesFallback(deployFileManager.getUncompiledFiles(), uiHandler = uiHandler)?.let {
            return it
        }
        if (!deployFileManager.isNoFileChanges()) {
            checkLibraryIncrementalCompile(options, uiHandler)
            if (uiHandler.isCanceled) {
                return CompileTaskResult.incrementalCanceled(System.currentTimeMillis())
            }
        }
        val deployState = updateDeployState(uiHandler.targetDeviceSerial)
        logger.debug("Try incremental compile. Current state: $deployState")
        if (!deployState.isReadyIncCompile) {
            logger.info("Deploy state $deployState not ready for incremental compile. Return.")
            return CompileTaskResult.incrementalFailed(true, deployState.msg)
        }
        return finishAfterEmbeddedCheck(uiHandler)
    }

    private fun finishAfterEmbeddedCheck(uiHandler: CompileUiHandler): CompileTaskResult? {
        if (JuggSettings.isEmbeddedToApk) {
            val isStillNeedEmbedded = uiHandler.confirmEmbeddedToApk()
            if (isStillNeedEmbedded != ConfirmResult.POSITIVE) {
                JuggSettings.isEmbeddedToApk = false
            }
        }
        return null
    }

    /**
     * Single top-level baseline reconciliation coordinator executing deterministically:
     * - Phase A: Switch Backup (interactive IDE mode only, before any TooManyChanges / build-file prompts)
     * - Phase B: Silent Recovery Plan (ordered candidate fallback via `prepareAutoRecoveryPlan`, zero modal UI)
     * - Phase C: Execute Restore Plan (only shows modal progress once a compatible plan is ready)
     */
    private fun reconcileBaselineIfNeeded(
        originalReason: String,
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        allowRecovery: Boolean = true,
    ): BaselineReconciliationResult {
        val store = cacheSnapshotStore ?: return BaselineReconciliationResult.NOT_RECOVERED
        if (uiHandler.isForceGradleCompile || uiHandler.isGradleCacheRefreshRequested || uiHandler.isCanceled) {
            return BaselineReconciliationResult.NOT_RECOVERED
        }

        // Phase A: Switch Backup.
        if (!uiHandler.isRpcMode && !deployHistoryManager.isLastFullCompileFailed) {
            val incomingCandidateId = if (allowRecovery) {
                store.findAutoRecoveryCandidates(
                    options.buildTarget,
                    options.compileCommand,
                    filterByActiveBaseline = true,
                ).firstOrNull()?.id
            } else {
                null
            }
            maybeBackupBeforeBaselineSwitch(
                options = options,
                uiHandler = uiHandler,
                incomingCandidateId = incomingCandidateId,
                allowRecovery = allowRecovery,
            )
            if (uiHandler.isCanceled) {
                return BaselineReconciliationResult.CANCELED
            }
        }

        if (!allowRecovery) {
            return BaselineReconciliationResult.NOT_RECOVERED
        }

        // Phase B: Silent Recovery Plan (zero modal UI).
        val allowChangedBuildFiles =
            dependencyChangeManager.changeStatus == IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE
        val recoveryPlan = try {
            store.prepareAutoRecoveryPlan(
                buildTarget = options.buildTarget,
                compileCommand = options.compileCommand,
                allowChangedBuildFiles = allowChangedBuildFiles,
            )
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException || e is InterruptedException || uiHandler.isCanceled) {
                throw e
            }
            logger.warn("Cache recovery unavailable, retaining the original fallback decision", e)
            null
        } ?: return BaselineReconciliationResult.NOT_RECOVERED

        // Phase C: Execute Restore Plan (only now show modal progress UI).
        return recoveryPlan.use { plan ->
            // Isolate the candidate reload from any in-flight Git jobs scheduled for the previous baseline.
            gitChangeChecker.cancelAsyncCheck()
            gitFileChangesDetector.cancelPendingRefresh()

            val restoreProgressTitle = formatCacheProgressTitle(
                action = "Restoring Jugg cache",
                branchName = plan.candidate.branchName,
                buildVariant = plan.candidate.buildVariant,
            )
            val result = try {
                if (!uiHandler.isRpcMode) {
                    uiHandler.runWithCacheProgress(restoreProgressTitle) { progress ->
                        store.executeAutoRecoveryPlan(plan, progress) {
                            isPrecheckSatisfiedAfterAutoRecovery(options, uiHandler)
                        }
                    }
                } else {
                    store.executeAutoRecoveryPlan(plan) {
                        isPrecheckSatisfiedAfterAutoRecovery(options, uiHandler)
                    }
                }
            } catch (_: java.util.concurrent.CancellationException) {
                logger.info("Compilation cache restore was canceled by user.")
                uiHandler.cancel()
                return BaselineReconciliationResult.CANCELED
            } catch (e: Exception) {
                if (e is CacheRollbackException || e is InterruptedException || uiHandler.isCanceled) {
                    throw e
                }
                logger.warn("Cache recovery unavailable, retaining the original fallback decision", e)
                return BaselineReconciliationResult.NOT_RECOVERED
            }

            if (uiHandler.isCanceled) {
                return BaselineReconciliationResult.CANCELED
            }
            gitChangeChecker.checkUndetectedFilesAsync(deployFileManager.getUndeployedFiles())
            if (result.isRecovered) {
                val pendingCount = deployFileManager.getUndeployedFiles().size
                logger.info("Auto-recovered cache snapshot ${result.snapshotId} before Gradle fallback " +
                        "(originalReason=$originalReason, pendingFiles=$pendingCount, cost=${result.costMs}ms).")
                BaselineReconciliationResult.RECOVERED
            } else {
                logger.info("Auto-recovery from snapshot ${plan.candidate.id} did not resolve fallback " +
                        "(originalReason=$originalReason, detail=${result.failureReason}, cost=${result.costMs}ms); keeping original fallback decision.")
                BaselineReconciliationResult.NOT_RECOVERED
            }
        }
    }

    /**
     * Evaluates and optionally saves the active baseline before a branch or compile-command switch.
     */
    private fun maybeBackupBeforeBaselineSwitch(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
        incomingCandidateId: String?,
        allowRecovery: Boolean,
    ) {
        val store = cacheSnapshotStore ?: return
        if (uiHandler.isForceGradleCompile || uiHandler.isGradleCacheRefreshRequested || uiHandler.isCanceled) {
            return
        }
        if (JuggSettings.cacheBackupOnCompileCommandChange == JuggSettings.CACHE_BACKUP_NEVER) {
            return
        }

        var currentIncomingId = incomingCandidateId
        var activePolicy: String
        var eligible: SwitchBackupAssessment.Eligible

        while (true) {
            activePolicy = JuggSettings.cacheBackupOnCompileCommandChange
            if (activePolicy == JuggSettings.CACHE_BACKUP_NEVER) {
                return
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
                    return
                }
                is SwitchBackupAssessment.AlreadyBackedUp -> {
                    if (assessment.isCompileCommandChanged) {
                        logger.debug("Skipping compile-command switch cache backup; active baseline already matches ${assessment.snapshotId}.")
                    } else {
                        logger.debug("Skipping branch switch cache backup; active baseline already matches ${assessment.snapshotId}.")
                    }
                    return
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
                        return
                    }
                    break
                }
                JuggSettings.CACHE_BACKUP_ASK -> {
                    when (uiHandler.confirmBackupOnCompileCommandChange(eligible.promptInfo)) {
                        CacheSwitchBackupConfirmResult.BACKUP -> break
                        CacheSwitchBackupConfirmResult.SKIP -> return
                        CacheSwitchBackupConfirmResult.CANCEL -> {
                            uiHandler.cancel()
                            return
                        }
                        CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE -> {
                            if (uiHandler.isCanceled) {
                                return
                            }
                            currentIncomingId = if (allowRecovery) {
                                store.findAutoRecoveryCandidates(
                                    options.buildTarget,
                                    options.compileCommand,
                                    filterByActiveBaseline = true,
                                ).firstOrNull()?.id
                            } else {
                                null
                            }
                            continue
                        }
                    }
                }
                else -> return
            }
        }
        if (uiHandler.isCanceled) {
            return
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
            return
        } catch (e: Exception) {
            logger.warn("Compilation cache backup failed before baseline switch; continuing.", e)
            uiHandler.notifyByBalloon("Cache backup failed: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        if (uiHandler.isCanceled) {
            return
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
    }

    private fun isPrecheckSatisfiedAfterAutoRecovery(
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
    ): Boolean {
        if (uiHandler.isCanceled) return false
        if (evaluateIncrementalEligibility(options, uiHandler, waitForProjectInfoRebuild = false) != LocalEligibility.Ready) {
            return false
        }
        val uncompiled = deployFileManager.getUncompiledFiles()
        if (uncompiled.any { it.type == CompileFile.Type.BuildFile } &&
            dependencyChangeManager.changeStatus != IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE
        ) {
            return false
        }
        return true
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
