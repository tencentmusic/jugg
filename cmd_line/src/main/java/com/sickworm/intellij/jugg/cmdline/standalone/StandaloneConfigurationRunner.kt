package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.RunLogCollector
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileTaskResult
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.GradleCompileExecutionResult
import com.sickworm.intellij.jugg.compiler.RemoteCommandExecutionResult
import com.sickworm.intellij.jugg.compiler.RemoteCommandTargetResolution
import com.sickworm.intellij.jugg.gradle.compile.RemoteCommandExecutor
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.compiler.ui.TargetDeviceInfo
import com.sickworm.intellij.jugg.compiler.ui.toTargetDeviceInfo
import com.sickworm.intellij.jugg.deploy.LastChangedDeploySnapshot
import com.sickworm.intellij.jugg.deploy.LastChangedDeployRegistry
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestResultModel
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.run.DeployOptions
import com.sickworm.intellij.jugg.deploy.run.DeployProgress
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.ide.logic.JuggRunInvocationResult
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.LastCompileProjectRegistry
import com.sickworm.intellij.jugg.project.runtime.toCompileOptions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Executes one standalone compile/deploy chain and cancels the previous run when replaced. */
internal class StandaloneConfigurationRunner(
    private val services: StandaloneProjectServices,
    private val activity: StandaloneDaemonActivity,
) : IJuggConfigurationRunner {
    private val runLock = Any()
    private var hasAttemptedDeploy = false
    private val currentRequest = AtomicReference<AtomicBoolean?>()
    @Volatile private var currentHandler: StandaloneCompileUiHandler? = null
    @Volatile private var compiling = false
    private val forceReinstall = AtomicBoolean()

    override val isCompiling: Boolean get() = compiling
    override val currentIndicatorText: String get() = currentHandler?.indicatorText.orEmpty()

    override fun runTask(
        options: JuggGradleCompileOptions, compileUiHandler: CompileUiHandler, executor: Executor?,
        runProfile: RunProfile?, androidTestRunSpec: AndroidTestRunSpec?,
    ): ExecutionResult = throw UnsupportedOperationException("Standalone execution is available through MCP commands")

    override fun forceReInstallNextTime() {
        forceReinstall.set(true)
    }

    override fun runFirstConfiguration(
        isRpcMode: Boolean, isSkipDeploy: Boolean, isAlwaysRestartApp: Boolean,
    ): JuggRunInvocationResult = runFirstConfigurationWithSpec(
        isRpcMode, isSkipDeploy, isAlwaysRestartApp, null, null, null,
    )

    override fun runFirstConfigurationWithSpec(
        isRpcMode: Boolean,
        isSkipDeploy: Boolean,
        isAlwaysRestartApp: Boolean,
        androidTestRunSpec: AndroidTestRunSpec?,
        buildTargetOverride: BuildTarget?,
        targetDeviceSerial: String?,
    ): JuggRunInvocationResult {
        return execute(
            isRpcMode, isSkipDeploy, isAlwaysRestartApp, androidTestRunSpec, buildTargetOverride,
            targetDeviceSerial, false,
        )
    }

    override fun runCleanReinstall(targetDeviceSerial: String?): JuggRunInvocationResult {
        return execute(true, false, true, null, null, targetDeviceSerial, false, isCleanReinstall = true)
    }

    fun executeGradleBuild(targetDeviceSerial: String?, isCleanReinstall: Boolean): JuggRunInvocationResult {
        return execute(true, false, false, null, null, targetDeviceSerial, true, isCleanReinstall)
    }

    private fun execute(
        isRpcMode: Boolean,
        isSkipDeploy: Boolean,
        isAlwaysRestartApp: Boolean,
        androidTestRunSpec: AndroidTestRunSpec?,
        buildTargetOverride: BuildTarget?,
        targetDeviceSerial: String?,
        forceGradle: Boolean,
        isCleanReinstall: Boolean = false,
    ): JuggRunInvocationResult {
        val canceled = AtomicBoolean()
        currentRequest.getAndSet(canceled)?.set(true)
        currentHandler?.let {
            it.processHandler.isCanceledByNextTask = true
            it.cancel()
        }
        synchronized(runLock) {
            if (canceled.get()) return canceledResult(isSkipDeploy)
            synchronized(ForceGradleCompileHelper) {
                if (ForceGradleCompileHelper.isCleanAndReinstallNextTime) {
                    ForceGradleCompileHelper.isCleanAndReinstallNextTime = false
                    forceReInstallNextTime()
                }
            }
            val cleanReinstall = !isSkipDeploy && forceReinstall.getAndSet(false)
            return executeLocked(RunRequest(
                isRpcMode, isSkipDeploy, isAlwaysRestartApp, androidTestRunSpec, buildTargetOverride,
                targetDeviceSerial, forceGradle, isCleanReinstall || cleanReinstall,
            ), canceled)
        }
    }

    private fun executeLocked(request: RunRequest, canceled: AtomicBoolean): JuggRunInvocationResult {
        activity.beginJob()
        compiling = true
        return try {
            services.runProjectWriteLocked("Run Jugg") { runChain(request, canceled) }
        } catch (e: Throwable) {
            services.logger.warn("Standalone compile/deploy failed", e)
            JuggRunInvocationResult(false, detail = e.stackTraceToString(), errorMessage = e.message ?: "Standalone run failed")
        } finally {
            currentHandler = null
            currentRequest.compareAndSet(canceled, null)
            compiling = false
            activity.endJob()
        }
    }

    private fun runChain(request: RunRequest, canceled: AtomicBoolean): JuggRunInvocationResult {
        if (canceled.get()) return canceledResult(request.isSkipDeploy)
        val initialization = services.initializeProject()
        if (!initialization.isSuccess) return JuggRunInvocationResult(false, errorMessage = initialization.message)
        if (canceled.get()) return canceledResult(request.isSkipDeploy)
        val configuration = services.configurationStore.loadCurrent()
            ?: return JuggRunInvocationResult(false, errorMessage = "Standalone run configuration was not initialized.")
        val baseOptions = configuration.toCompileOptions(services.pathManager)
        val options = request.buildTargetOverride?.let { baseOptions.copy(buildTarget = it) } ?: baseOptions
        val handler = StandaloneCompileUiHandler(
            options, request.isSkipDeploy, request.isAlwaysRestartApp, request.isRpcMode,
            request.targetDeviceSerial, request.forceGradle, services.logger,
        )
        currentHandler = handler
        if (canceled.get()) handler.cancel()
        val logCollector = RunLogCollector()
        var isListeningProjectLog = false
        try {
            JuggLogger.listenProjectLog(services.logKey, logCollector)
            isListeningProjectLog = true
        } catch (_: IllegalAccessException) {
            // Project logger may be unregistered during shutdown or in isolated tests.
        }
        initialization.migrationSummary?.takeIf { it.isNotBlank() }?.let { summary ->
            services.logger.info(summary)
        }
        var invocation: JuggRunInvocationResult? = null
        try {
            services.onBuildStarted(LastCompileProjectRegistry.INSTANCE.detectSwitch(options.projectRootPath))
            invocation = runCompileAndDeploy(options, handler, request, logCollector)
            return invocation
        } finally {
            if (isListeningProjectLog) {
                try {
                    JuggLogger.stopListenProjectLog(services.logKey, logCollector)
                } catch (_: IllegalAccessException) {
                    // Project unregistration already disposes its dispatcher and all listeners.
                }
            }
            LastCompileProjectRegistry.INSTANCE.record(options.projectRootPath)
            services.onBuildFinished(invocation?.runResult, handler)
        }
    }

    private fun runCompileAndDeploy(
        options: JuggGradleCompileOptions,
        handler: StandaloneCompileUiHandler,
        request: RunRequest,
        logCollector: RunLogCollector,
    ): JuggRunInvocationResult {
        hasAttemptedDeploy = false
        val previousDeploy = LastChangedDeployRegistry.INSTANCE.get(options.projectRootPath)
        var compileResult: CompileTaskResult? = null
        var lastTargetDevices: List<TargetDeviceInfo> = emptyList()
        var unexpectedFailure = false
        val invocation = try {
            services.refreshCustomConfig()
            services.refreshChangedFiles()
            var allowFallback = true
            var attemptResult: JuggRunInvocationResult
            while (true) {
                // Clear previous attempt state so a fallback failure never reuses an earlier compile result.
                compileResult = null
                lastTargetDevices = emptyList()
                val startTime = System.currentTimeMillis()
                val compiled = try {
                    if (options.isRemoteCompile) {
                        services.compilerHelper.beginRemoteBuildSession()
                    }
                    val result = services.compilerHelper.compile(
                        options, handler, isAndroidTestRun = request.androidTestRunSpec != null,
                    ).also { compileResult = it }
                    if (result.isSuccess && result.isGradleCompile) {
                        services.initAfterFullBuild(startTime, options)
                    }
                    result
                } finally {
                    if (options.isRemoteCompile) {
                        services.compilerHelper.endRemoteBuildSession()
                    }
                }
                if (!compiled.isSuccess) {
                    attemptResult = compileFailure(compiled, handler, request.isSkipDeploy, logCollector)
                    break
                }
                if (request.isSkipDeploy) {
                    attemptResult = result(RunResult(compiled.isGradleCompile, true, false, handler.isCanceled,
                        isNeedResetHasRun = true), true, logCollector)
                    break
                }
                val deployOutcome = deploy(
                    options, compiled, handler, request.androidTestRunSpec, request.isCleanReinstall,
                    allowFallback, logCollector,
                    onTargetDevicesResolved = { lastTargetDevices = it },
                )
                if (deployOutcome == null) {
                    allowFallback = false
                    handler.isForceGradleCompile = true
                    continue
                }
                attemptResult = deployOutcome
                break
            }
            attemptResult
        } catch (e: Throwable) {
            unexpectedFailure = true
            services.logger.warn("Standalone compile/deploy failed", e)
            val failed = RunResult(
                compileResult?.isGradleCompile ?: handler.isForceGradleCompile,
                compileResult?.isSuccess == true, false, handler.isCanceled,
                errorLog = compileResult?.errorLog.orEmpty(), failedReason = e.message ?: e.javaClass.name,
                targetDevices = lastTargetDevices,
            )
            result(failed, request.isSkipDeploy, logCollector).copy(isSuccess = false, detail = e.stackTraceToString())
        }
        val finalInvocation = invocation.copy(runResult = invocation.runResult?.let {
            withCompileDetails(it, compileResult, options.projectRootPath, previousDeploy)
        })
        finalInvocation.runResult?.let { reportRunFailure(it, unexpectedFailure || hasAttemptedDeploy) }
        return finalInvocation
    }

    private fun reportRunFailure(result: RunResult, isEligible: Boolean) {
        try {
            services.reportRunFailure(result, isEligible)
        } catch (e: Exception) {
            services.logger.debug("Auto upload failure logs preparation failed", e)
        }
    }

    private fun withCompileDetails(
        result: RunResult, compileResult: CompileTaskResult?, projectRootPath: String,
        previousDeploy: LastChangedDeploySnapshot?,
    ): RunResult = result.copy(
        compiledFiles = compileResult?.incrementalCompileResult?.successFiles.orEmpty().map {
            it.get().file.relativeToOrSelf(services.projectDir).invariantSeparatorsPath
        }.distinct(),
        deployedFiles = if (result.isDeploySuccess) {
            LastChangedDeployRegistry.INSTANCE.get(projectRootPath)
                ?.takeIf { it !== previousDeploy }?.files.orEmpty().map {
                    it.relativeToOrSelf(services.projectDir).invariantSeparatorsPath
                }
        } else emptyList(),
    )

    private fun canceledResult(isSkipDeploy: Boolean): JuggRunInvocationResult {
        return result(RunResult(false, false, false, true, failedReason = "Canceled by next task."), isSkipDeploy)
    }

    private fun compileFailure(
        compileResult: CompileTaskResult,
        handler: StandaloneCompileUiHandler,
        isSkipDeploy: Boolean,
        logCollector: RunLogCollector,
    ): JuggRunInvocationResult {
        val runResult = RunResult(
            compileResult.isGradleCompile, false, false, handler.isCanceled,
            errorLog = compileResult.errorLog, failedReason = compileResult.failedReason,
        )
        return result(runResult, isSkipDeploy, logCollector)
    }

    private fun deploy(
        options: JuggGradleCompileOptions,
        compileResult: CompileTaskResult,
        handler: StandaloneCompileUiHandler,
        androidTestRunSpec: AndroidTestRunSpec?,
        isCleanReinstall: Boolean,
        allowFallback: Boolean,
        logCollector: RunLogCollector,
        onTargetDevicesResolved: (List<TargetDeviceInfo>) -> Unit,
    ): JuggRunInvocationResult? {
        val devices = services.deployTargetManager.getTargetDevices(handler.targetDeviceSerial)
        if (devices.isEmpty()) {
            val deployAction = if (compileResult.isGradleCompile) "installing" else "deploying"
            val failedReason = handler.targetDeviceSerial?.let {
                "Device $it is not connected. Stop $deployAction."
            } ?: services.deployTargetManager.getSelectedDeviceUnavailableReason()
                ?: "No device found. Stop $deployAction."
            services.logger.warn(failedReason)
            val runResult = RunResult(
                compileResult.isGradleCompile, true, false, handler.isCanceled,
                isNeedResetHasRun = compileResult.isGradleCompile,
                failedReason = failedReason,
            )
            return result(runResult, false, logCollector)
        }
        val targetDeviceInfos = devices.map { it.toTargetDeviceInfo() }
        onTargetDevicesResolved(targetDeviceInfos)
        hasAttemptedDeploy = true
        val androidTestResultModel = if (androidTestRunSpec != null) AndroidTestResultModel() else null
        val deployResults = devices.mapIndexed { index, device ->
            services.deployerHelper.deploy(DeployOptions(
                device = device, isLastDevice = index == devices.lastIndex, isMultipleDevices = devices.size > 1,
                processHandler = handler.processHandler, progress = DeployProgress(handler::updateIndicatorText),
                isInstall = compileResult.isGradleCompile, compileUiHandler = handler,
                customApkInstallScript = options.customApkInstallScript.takeIf {
                    options.enableCustomApkInstallScript
                }.orEmpty(),
                customApkSignScript = options.customApkSignScript.takeIf {
                    options.enableCustomApkSignScript
                }.orEmpty(),
                androidTestRunSpec = androidTestRunSpec,
                androidTestResultModel = androidTestResultModel,
                isCleanReinstall = isCleanReinstall,
            ))
        }
        val allSuccess = deployResults.all { it.isSuccess }
        if (!allSuccess) {
            val isErrorCanFallback = deployResults.all { it.isCanFallback }
            services.logger.debug("Not all device is deploying success. isErrorCanFallback $isErrorCanFallback, " +
                    "isAutoFallbackToGradleWhenDeployError: ${JuggSettings.isAutoFallbackToGradleWhenDeployError}")
            val isCanFallback = allowFallback && !compileResult.isGradleCompile && !handler.isCanceled &&
                isErrorCanFallback && JuggSettings.isAutoFallbackToGradleWhenDeployError
            if (isCanFallback) {
                services.logger.warn("Deploy failed. Going to restart with fallback gradle compile.")
                return null
            }
        }
        val failedReason = deployResults.filterNot { it.isSuccess }
            .joinToString("; ") { it.failedReason ?: "deploy failed" }.ifBlank { null }
        val isNeedResetHasRun = !allSuccess && deployResults.any { it.deployType == JuggDeployData.DeployType.INSTALL }
        val runResult = RunResult(
            compileResult.isGradleCompile, true, allSuccess, handler.isCanceled,
            isNeedResetHasRun = isNeedResetHasRun,
            failedReason = failedReason,
            targetDevices = targetDeviceInfos,
        )
        return result(runResult, false, logCollector)
    }

    private fun result(
        runResult: RunResult,
        isSkipDeploy: Boolean,
        logCollector: RunLogCollector? = null,
    ): JuggRunInvocationResult {
        val collectedLogs = logCollector?.getAllLogs().orEmpty()
        val detail = collectedLogs.ifBlank {
            (runResult.errorLog + listOfNotNull(runResult.failedReason)).joinToString("\n")
        }
        return JuggRunInvocationResult(
            isSuccess = runResult.isInvocationSuccess(isSkipDeploy),
            runResult = runResult,
            detail = detail,
            errorMessage = runResult.failedReason,
        )
    }

    private data class RunRequest(
        val isRpcMode: Boolean,
        val isSkipDeploy: Boolean,
        val isAlwaysRestartApp: Boolean,
        val androidTestRunSpec: AndroidTestRunSpec?,
        val buildTargetOverride: BuildTarget?,
        val targetDeviceSerial: String?,
        val forceGradle: Boolean,
        val isCleanReinstall: Boolean,
    )
}

/** Exposes standalone Gradle builds through the shared MCP job protocol. */
internal class StandaloneForceGradleCompileHelper(
    private val runner: StandaloneConfigurationRunner,
    private val configurationStore: CliRunConfigurationStore,
    private val logger: Logger = JuggLogger.getGlobalLogger("StandaloneRemoteCommand"),
) : ForceGradleCompileHelper() {
    private val remoteCommandExecutor = RemoteCommandExecutor(logger)
    override fun executeGradleCompile(autoConfirm: Boolean, useCleanAndReinstall: Boolean) {
        executeGradleCompileBlocking(autoConfirm, useCleanAndReinstall)
    }

    override fun executeGradleCompileBlocking(
        autoConfirm: Boolean, useCleanAndReinstall: Boolean,
    ): GradleCompileExecutionResult {
        return executeGradleCompileBlockingForDevice(autoConfirm, useCleanAndReinstall, null)
    }

    override fun executeGradleCompileBlockingForDevice(
        autoConfirm: Boolean, useCleanAndReinstall: Boolean, targetDeviceSerial: String?,
    ): GradleCompileExecutionResult {
        val invocation = runner.executeGradleBuild(targetDeviceSerial, useCleanAndReinstall)
        val runResult = invocation.runResult
        val isCompileSuccess = runResult?.isCompileSuccess == true
        val isDeploySuccess = runResult?.isDeploySuccess == true
        return GradleCompileExecutionResult(
            status = when {
                runResult?.isCancel == true -> "canceled"
                invocation.isSuccess -> "success"
                else -> "failed"
            },
            message = invocation.errorMessage ?: if (invocation.isSuccess) "Gradle build finished successfully." else "Gradle build failed.",
            isCompileSuccess = isCompileSuccess,
            isDeploySuccess = isDeploySuccess,
            detail = invocation.detail,
            targetDevices = runResult?.targetDevices.orEmpty(),
        )
    }

    override fun resolveExecutionType(): String {
        return if (configurationStore.loadCurrent()?.isRemoteCompile == true) "remote" else "local"
    }

    override fun resolveRemoteCommandTarget(): RemoteCommandTargetResolution {
        val configuration = configurationStore.loadCurrent()
            ?: return RemoteCommandTargetResolution(
                available = false,
                errorMessage = "Jugg run configuration not found",
            )
        val options = try {
            configuration.toCompileOptions(configurationStore.pathManager)
        } catch (e: Exception) {
            logger.warn("Failed to resolve standalone remote command configuration", e)
            val safeReason = RemoteCommandExecutor.redactSecret(
                e.message ?: "failed to resolve remote configuration",
                configuration.remoteSshPassword,
            )
            return RemoteCommandTargetResolution(
                available = false,
                errorMessage = safeReason,
            )
        }
        return remoteCommandExecutor.resolveTarget(options)
    }

    override fun executeRemoteCommand(
        command: String,
        timeoutSeconds: Int,
    ): RemoteCommandExecutionResult {
        val configuration = configurationStore.loadCurrent()
            ?: return RemoteCommandExecutionResult(
                exitCode = -1,
                timedOut = false,
                target = "",
                remoteProjectPath = "",
                errorMessage = "Jugg run configuration not found",
            )
        val options = try {
            configuration.toCompileOptions(configurationStore.pathManager)
        } catch (e: Exception) {
            logger.warn("Failed to prepare standalone remote command configuration", e)
            val safeReason = RemoteCommandExecutor.redactSecret(
                e.message ?: "failed to prepare remote configuration",
                configuration.remoteSshPassword,
            )
            return RemoteCommandExecutionResult(
                exitCode = -1,
                timedOut = false,
                target = "",
                remoteProjectPath = "",
                errorMessage = safeReason,
            )
        }
        return remoteCommandExecutor.execute(options, command, timeoutSeconds)
    }
}
