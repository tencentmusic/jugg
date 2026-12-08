package com.sickworm.intellij.jugg.compiler

import com.sickworm.intellij.jugg.compiler.ui.TargetDeviceInfo

/**
 * Triggers one-shot Gradle fallback compile and optional clean-reinstall flow.
 */
abstract class ForceGradleCompileHelper {

    companion object {
        var isForceGradleCompileNextTime = false
        var isCleanAndReinstallNextTime = false
        var isGradleCacheRefreshNextTime = false
    }

    abstract fun executeGradleCompile(autoConfirm: Boolean = false, useCleanAndReinstall: Boolean = false)

    abstract fun executeGradleCompileBlocking(
        autoConfirm: Boolean = true,
        useCleanAndReinstall: Boolean = false,
    ): GradleCompileExecutionResult

    /** Executes the Gradle fallback for one request-scoped device when the Host supports deployment. */
    open fun executeGradleCompileBlockingForDevice(
        autoConfirm: Boolean = true,
        useCleanAndReinstall: Boolean = false,
        targetDeviceSerial: String?,
    ): GradleCompileExecutionResult {
        return executeGradleCompileBlocking(autoConfirm, useCleanAndReinstall)
    }

    abstract fun resolveExecutionType(): String

    open fun resolveRemoteCommandTarget(): RemoteCommandTargetResolution {
        return RemoteCommandTargetResolution(
            available = false,
            errorMessage = "current run configuration is not remote compile",
        )
    }

    open fun executeRemoteCommand(
        command: String,
        timeoutSeconds: Int,
    ): RemoteCommandExecutionResult {
        return RemoteCommandExecutionResult(
            exitCode = -1,
            timedOut = false,
            target = "",
            remoteProjectPath = "",
            errorMessage = "remote command execution is not supported",
        )
    }
}

data class GradleCompileExecutionResult(
    val status: String,
    val message: String,
    val isCompileSuccess: Boolean,
    val isDeploySuccess: Boolean,
    val detail: String = "",
    val targetDevices: List<TargetDeviceInfo> = emptyList(),
)

data class RemoteCommandTargetResolution(
    val available: Boolean,
    val target: String? = null,
    val remoteProjectPath: String? = null,
    val errorMessage: String? = null,
)

data class RemoteCommandExecutionResult(
    val exitCode: Int,
    val timedOut: Boolean,
    val target: String,
    val remoteProjectPath: String,
    val output: String = "",
    val errorMessage: String? = null,
)
