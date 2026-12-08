package com.sickworm.intellij.jugg.compiler

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.run.ExportIncrementalApkHelper
import com.sickworm.intellij.jugg.ide.JuggConfigurationType
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.ide.logic.findJuggRunConfiguration
import com.sickworm.intellij.jugg.ide.ui.CommonConfirmDialog
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.gradle.compile.RemoteCommandExecutor
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.logic.toCompileOptions
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class IdeaForceGradleCompileHelper(
    private val project: Project,
    private val juggConfigurationRunner: IJuggConfigurationRunner,
    private val deployFileManager: DeployFileManager,
    private val taskRunnerManager: TaskRunnerManager,
    private val compileContextManager: CompileContextManager,
    private val logger: Logger,
    private val userActions: JuggControlPanelController? = null,
    private val pathManager: JuggPathManager? = null,
    private val deployHistoryManager: IDeployHistoryManager? = null,
) : ForceGradleCompileHelper() {

    private val remoteCommandExecutor = RemoteCommandExecutor(logger)

    override fun executeGradleCompile(
        autoConfirm: Boolean,
        useCleanAndReinstall: Boolean,
    ) {
        isGradleCacheRefreshNextTime = false
        val currentConfiguration = RunManager.getInstance(project).selectedConfiguration
        val isJuggConfiguration = currentConfiguration?.configuration is JuggRunConfiguration
        logger.debug(
            "executeGradleCompile selected: $currentConfiguration, " +
                "isJuggConfiguration:$isJuggConfiguration, autoConfirm:$autoConfirm, useCleanAndReinstall:$useCleanAndReinstall"
        )

        if (autoConfirm) {
            if (useCleanAndReinstall) {
                isCleanAndReinstallNextTime = true
                if (isJuggConfiguration) {
                    tryRunFirstConfiguration(juggConfigurationRunner, logger)
                } else if (currentConfiguration != null) {
                    ProgramRunnerUtil.executeConfiguration(currentConfiguration, DefaultRunExecutor.getRunExecutorInstance())
                } else {
                    tryRunFirstConfiguration(juggConfigurationRunner, logger)
                }
            } else {
                isForceGradleCompileNextTime = true
                if (isJuggConfiguration && currentConfiguration != null) {
                    ProgramRunnerUtil.executeConfiguration(currentConfiguration, DefaultRunExecutor.getRunExecutorInstance())
                } else {
                    tryRunFirstConfiguration(juggConfigurationRunner, logger)
                }
            }
            return
        }

        var content = "Jugg is going to compile the project using gradle. Continue?"
        if (!isJuggConfiguration) {
            val currentRunConfigurationList = RunManager.getInstance(project)
                .getConfigurationSettingsList(JuggConfigurationType::class.java)
            @Suppress("UNCHECKED_CAST")
            val runConfiguration = (currentRunConfigurationList.firstOrNull()?.configuration
                    as? RunConfigurationBase<JuggRunConfigurationOptions>)
            if (runConfiguration == null) {
                CommonConfirmDialog.showAndGetResult(
                    "Run failed", "No Jugg configuration found",
                    okButtonText = "Close"
                )
                userActions?.recordUserAction("closed", "Run failed")
                return
            }
            content = "<html>Jugg is going to compile the project using gradle. Continue? <br>(will run ${runConfiguration.name})</html>"
        }
        var isGradleCacheRefreshRequested = false
        val confirmResult = CommonConfirmDialog.showAndGetOrCancel(
            "Confirm fallback",
            content,
            okButtonText = "Yes",
            negativeButtonText = "No",
            leftButtonText = "Just clean reinstall APK",
            linkActions = listOf(
                CommonConfirmDialog.CustomLinkAction("Export incremental APK") {
                    ExportIncrementalApkHelper(project, taskRunnerManager, deployFileManager, logger)
                        .exportIncrementalApk(it, compileContextManager.compileContext)
                }
            ),
            checkBoxText = "Clean Gradle cache on fallback",
            checkBoxSelectionAction = { isGradleCacheRefreshRequested = it },
        )
        recordFallbackConfirm(confirmResult)
        when (confirmResult) {
            ConfirmResult.POSITIVE -> {
                ForceGradleCompileHelper.isForceGradleCompileNextTime = true
                ForceGradleCompileHelper.isGradleCacheRefreshNextTime = isGradleCacheRefreshRequested
                if (isJuggConfiguration) {
                    ProgramRunnerUtil.executeConfiguration(currentConfiguration!!, DefaultRunExecutor.getRunExecutorInstance())
                } else {
                    tryRunFirstConfiguration(juggConfigurationRunner, logger)
                }
            }
            ConfirmResult.LEFT -> {
                ForceGradleCompileHelper.isCleanAndReinstallNextTime = true
                if (isJuggConfiguration) {
                    ProgramRunnerUtil.executeConfiguration(currentConfiguration!!, DefaultRunExecutor.getRunExecutorInstance())
                } else {
                    tryRunFirstConfiguration(juggConfigurationRunner, logger)
                }
            }
            else -> {
                // no-op
            }
        }
    }

    override fun executeGradleCompileBlocking(
        autoConfirm: Boolean,
        useCleanAndReinstall: Boolean,
    ): GradleCompileExecutionResult {
        return executeGradleCompileBlockingForDevice(autoConfirm, useCleanAndReinstall, null)
    }

    override fun executeGradleCompileBlockingForDevice(
        autoConfirm: Boolean,
        useCleanAndReinstall: Boolean,
        targetDeviceSerial: String?,
    ): GradleCompileExecutionResult {
        ForceGradleCompileHelper.isGradleCacheRefreshNextTime = false
        if (!autoConfirm) {
            return GradleCompileExecutionResult(
                status = "failed",
                message = "executeGradleCompileBlocking requires autoConfirm=true.",
                isCompileSuccess = false,
                isDeploySuccess = false,
            )
        }
        if (useCleanAndReinstall) {
            ForceGradleCompileHelper.isCleanAndReinstallNextTime = true
        } else {
            ForceGradleCompileHelper.isForceGradleCompileNextTime = true
        }
        val result = if (targetDeviceSerial == null) {
            juggConfigurationRunner.runFirstConfiguration(isRpcMode = true)
        } else {
            juggConfigurationRunner.runFirstConfigurationWithSpec(
                isRpcMode = true,
                targetDeviceSerial = targetDeviceSerial,
            )
        }
        if (!result.isSuccess) {
            return GradleCompileExecutionResult(
                status = "failed",
                message = result.errorMessage ?: "run configuration failed",
                isCompileSuccess = false,
                isDeploySuccess = false,
                detail = result.detail,
            )
        }
        val runResult = result.runResult
        if (runResult == null) {
            return GradleCompileExecutionResult(
                status = "failed",
                message = "run result is empty.",
                isCompileSuccess = false,
                isDeploySuccess = false,
                detail = result.detail,
            )
        }
        return toExecutionResult(runResult, result.detail)
    }

    override fun resolveExecutionType(): String {
        val isRemote = readRunManagerSafely {
            resolveJuggRunConfigurationOptions()?.isRemoteCompile == true
        }
        return if (isRemote) "remote" else "local"
    }

    override fun resolveRemoteCommandTarget(): RemoteCommandTargetResolution {
        val snapshot = snapshotRemoteCompileOptions()
        if (snapshot.errorMessage != null) {
            return RemoteCommandTargetResolution(
                available = false,
                errorMessage = snapshot.errorMessage,
            )
        }
        return remoteCommandExecutor.resolveTarget(snapshot.options)
    }

    override fun executeRemoteCommand(
        command: String,
        timeoutSeconds: Int,
    ): RemoteCommandExecutionResult {
        val snapshot = snapshotRemoteCompileOptions()
        if (snapshot.errorMessage != null) {
            return RemoteCommandExecutionResult(
                exitCode = -1,
                timedOut = false,
                target = "",
                remoteProjectPath = "",
                errorMessage = snapshot.errorMessage,
            )
        }
        return remoteCommandExecutor.execute(snapshot.options, command, timeoutSeconds)
    }

    private data class RemoteCompileOptionsSnapshot(
        val options: JuggGradleCompileOptions? = null,
        val errorMessage: String? = null,
    )

    private fun snapshotRemoteCompileOptions(): RemoteCompileOptionsSnapshot {
        val fullBuildInfo = deployHistoryManager?.getFullBuildInfo()
        return readRunManagerSafely {
            val state = resolveJuggRunConfigurationOptions(fullBuildInfo)
                ?: return@readRunManagerSafely RemoteCompileOptionsSnapshot(
                    errorMessage = "Jugg run configuration not found",
                )
            if (!state.isRemoteCompile) {
                return@readRunManagerSafely RemoteCompileOptionsSnapshot(
                    errorMessage = "current run configuration is not remote compile",
                )
            }
            val effectivePathManager = pathManager
                ?: project.basePath?.let { JuggPathManager(File(it)) }
                ?: return@readRunManagerSafely RemoteCompileOptionsSnapshot(
                    errorMessage = "project path is unavailable",
                )
            try {
                RemoteCompileOptionsSnapshot(options = state.toCompileOptions(effectivePathManager))
            } catch (e: Exception) {
                logger.warn("Failed to prepare remote command configuration", e)
                val safeReason = RemoteCommandExecutor.redactSecret(
                    e.message ?: "failed to prepare remote configuration",
                    state.remoteSshPassword.orEmpty(),
                )
                RemoteCompileOptionsSnapshot(errorMessage = safeReason)
            }
        }
    }

    private fun tryRunFirstConfiguration(juggConfigurationRunner: IJuggConfigurationRunner, logger: Logger) {
        CoroutineScope(Dispatchers.IO).launch {
            val result = juggConfigurationRunner.runFirstConfiguration(isRpcMode = false)
            if (!result.isSuccess) {
                val errorMessage = result.errorMessage ?: "Unknown error"
                logger.debug("tryRunFirstConfiguration failed: $errorMessage")
            }
        }
    }

    private fun resolveJuggRunConfigurationOptions(
        fullBuildInfo: com.sickworm.intellij.jugg.deploy.FullBuildInfo? = deployHistoryManager?.getFullBuildInfo(),
    ): JuggRunConfigurationOptions? {
        val runManager = RunManager.getInstance(project)
        val selected = runManager.selectedConfiguration
        val candidates = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)
        val matched = findJuggRunConfiguration(
            selectedSettings = selected,
            candidateSettings = candidates,
            fullBuildInfo = fullBuildInfo,
            buildTargetOverride = null,
        )?.first?.configuration
        if (matched is JuggRunConfiguration) {
            return matched.state
        }
        @Suppress("UNCHECKED_CAST")
        val fallback = (candidates.firstOrNull()?.configuration as? RunConfigurationBase<JuggRunConfigurationOptions>)
        return fallback?.state
    }

    private fun <T> readRunManagerSafely(action: () -> T): T {
        val application = ApplicationManager.getApplication()
        if (application == null || application.isDispatchThread || application.isReadAccessAllowed) {
            return action()
        }
        return application.runReadAction(Computable { action() })
    }

    private fun toExecutionResult(runResult: RunResult, detail: String): GradleCompileExecutionResult {
        val isSuccess = runResult.isCompileSuccess && runResult.isDeploySuccess
        return if (isSuccess) {
            GradleCompileExecutionResult(
                status = "success",
                message = "Gradle compile finished successfully.",
                isCompileSuccess = runResult.isCompileSuccess,
                isDeploySuccess = runResult.isDeploySuccess,
                detail = detail,
                targetDevices = runResult.targetDevices,
            )
        } else {
            val status = if (runResult.isCancel) "canceled" else "failed"
            GradleCompileExecutionResult(
                status = status,
                message = resolveFailureMessage(status, detail),
                isCompileSuccess = runResult.isCompileSuccess,
                isDeploySuccess = runResult.isDeploySuccess,
                detail = detail,
                targetDevices = runResult.targetDevices,
            )
        }
    }

    private fun resolveFailureMessage(status: String, detail: String): String {
        return detail.lines()
            .map { it.trim() }
            .firstOrNull { it.startsWith("No device found.") }
            ?: "Gradle compile finished with status=$status."
    }

    private fun recordFallbackConfirm(result: ConfirmResult) {
        val detail = when (result) {
            ConfirmResult.POSITIVE -> "confirmed"
            ConfirmResult.LEFT -> "clean and reinstall"
            ConfirmResult.LINK_ACTION -> "export incremental apk"
            ConfirmResult.CANCEL, ConfirmResult.NEGATIVE -> "canceled"
            else -> result.name.lowercase()
        }
        val status = if (result == ConfirmResult.POSITIVE || result == ConfirmResult.LEFT) {
            JuggEvent.Status.SUCCEEDED
        } else {
            JuggEvent.Status.CANCELED
        }
        userActions?.recordUserAction(detail, "Confirm fallback", status)
    }

}
