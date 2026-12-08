package com.sickworm.intellij.jugg.compiler.ui

import com.sickworm.intellij.jugg.deploy.api.AndroidVersion
import com.sickworm.intellij.jugg.deploy.api.IDevice

/**
 * TargetDeviceInfo summarizes a resolved Android target device for MCP/CLI responses.
 */
data class TargetDeviceInfo(
    val serial: String,
    val name: String,
    val api: Int,
) {
    fun toPublicMap(): Map<String, Any> = mapOf(
        "serial" to serial,
        "name" to name,
        "api" to api,
    )
}

fun IDevice.toTargetDeviceInfo(fallbackSerial: String = ""): TargetDeviceInfo {
    val safeSerial = runCatching { serialNumber as String? }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackSerial
    val safeName = runCatching { name as String? }.getOrNull()?.takeIf { it.isNotBlank() } ?: safeSerial
    val safeApi = runCatching { (version as AndroidVersion?)?.apiLevel }.getOrNull() ?: 0
    return TargetDeviceInfo(
        serial = safeSerial,
        name = safeName,
        api = safeApi,
    )
}

/**
 * RunResult carries compile/deploy outcome flags and one explicit cancel flag.
 */
data class RunResult(
    val isGradleCompile: Boolean,
    val isCompileSuccess: Boolean,
    val isDeploySuccess: Boolean,
    val isCancel: Boolean,
    val isNeedResetHasRun: Boolean = false,
    /** Compiler error lines from a failed Gradle build; empty on success or incremental compile. */
    val errorLog: List<String> = emptyList(),
    /** Human-readable reason when deployment failed; null when N/A or success. */
    val failedReason: String? = null,
    /** Actual file inputs used to build the final compile/deploy message. */
    val compiledFiles: List<String> = emptyList(),
    val deployedFiles: List<String> = emptyList(),
    /** Actual target devices deployed in this run; empty when deployment did not start or was skipped. */
    val targetDevices: List<TargetDeviceInfo> = emptyList(),
) {
    /**
     * Returns true if the overall run invocation succeeded, considering whether deployment was skipped.
     *
     * For Gradle compile: only isCompileSuccess matters.
     * For incremental compile with skip deploy: only isCompileSuccess matters.
     * For incremental compile with deploy: both isCompileSuccess and isDeploySuccess must be true.
     */
    fun isInvocationSuccess(isSkipDeploy: Boolean): Boolean {
        return when {
            isGradleCompile -> isCompileSuccess
            isSkipDeploy -> isCompileSuccess
            else -> isDeploySuccess
        }
    }

    companion object {
        val FAILED = RunResult(isGradleCompile = false, isCompileSuccess = false, isCancel = false, isDeploySuccess = false)
    }
}
