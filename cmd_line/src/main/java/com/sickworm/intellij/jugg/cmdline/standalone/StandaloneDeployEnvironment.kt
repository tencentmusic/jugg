package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkReader
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.SliceDeployHelper
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.run.IDeployDebugger
import com.sickworm.intellij.jugg.deploy.run.IDeployHost
import com.sickworm.intellij.jugg.deploy.run.IApplyChangesExecutor
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.run.JuggDeployRunTaskRequest
import com.sickworm.intellij.jugg.deploy.run.LaunchResult
import com.sickworm.intellij.jugg.deploy.run.NoDeployDebugger
import com.sickworm.intellij.jugg.deploy.run.StandaloneApplyChangesExecutor
import com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerResources
import com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import java.io.File

/** Connects shared deployment to standalone logging and ddmlib devices. */
class StandaloneDeployEnvironment(
    private val deviceManager: StandaloneDeviceManager, private val logger: Logger,
    private val adbExecutablePath: String,
    override val applyChangesExecutor: IApplyChangesExecutor = StandaloneApplyChangesExecutor(),
) : IDeployHost {
    override val isDirectOverlayEnabled: Boolean get() = JuggSettings.isEnableDirectOverlayDeploy
    private val installersRoot = StandaloneDeployerResources.prepare().directory.resolve("installer").path

    override fun installersRoot(): String = installersRoot
    override fun createDeployDebugger(applyChangesExecutor: IApplyChangesExecutor): IDeployDebugger = NoDeployDebugger
    override fun createDeviceAdb(device: IDevice, logger: Logger): IDeviceAdb {
        return StandaloneDeviceAdb(deviceManager.deviceOperations(device), logger, adbExecutablePath)
    }

    override fun onDeployMessage(message: String, uiHandler: CompileUiHandler) {
        uiHandler.onDeployUiMessage(message)
        logger.info(message)
    }

    override fun notify(message: String) = logger.info(message)
    override fun clearAppData(device: IDevice, packageName: String, logger: Logger) {
        val adb = createDeviceAdb(device, logger)
        val output = adb.execAdbShellCmd("pm clear $packageName")
        checkPackageCommand(adb, "clear app data", packageName, output, logger)
    }

    // The standalone runtime bundles the Quail 1 deployer, which does not have the pre-Meerkat Android 15 relaunch issue.
    override fun hasRelaunchActivityIssues(adb: IDeviceAdb, logger: Logger): Boolean = false
    override fun launchAndroidTest(
        request: JuggDeployRunTaskRequest, data: JuggDeployData, launchResult: LaunchResult,
    ): LaunchResult? = null
    override fun onDeployTimeout(device: IDevice, logger: Logger) = SliceDeployHelper(logger).onTimeout(createDeviceAdb(device, logger))
    override fun uninstall(device: IDevice, packageName: String, logger: Logger) {
        val adb = createDeviceAdb(device, logger)
        val output = adb.execAdbShellCmd("pm uninstall $packageName")
        checkPackageCommand(adb, "uninstall", packageName, output, logger)
    }

    private fun checkPackageCommand(
        adb: IDeviceAdb,
        action: String,
        packageName: String,
        output: String,
        logger: Logger,
    ) {
        if (output.lineSequence().any { it.trim() == "Success" }) return
        if (isPossibleAbsentPackageFailure(output) && adb.execAdbShellCmd("pm path $packageName").isBlank()) {
            logger.debug("Skip standalone $action because $packageName is not installed: $output")
            return
        }
        throw IllegalStateException(
            "Standalone $action failed for $packageName: ${output.ifBlank { "empty adb response" }}",
        )
    }

    private fun isPossibleAbsentPackageFailure(output: String): Boolean {
        val trimmed = output.trim()
        if (trimmed.isEmpty()) return false
        return trimmed == "Failed" ||
            trimmed.contains("DELETE_FAILED_INTERNAL_ERROR", ignoreCase = true) ||
            trimmed.contains("not installed", ignoreCase = true) ||
            trimmed.contains("Unknown package", ignoreCase = true)
    }

    private class StandaloneDeviceAdb(
        private val operations: StandaloneDeviceManager.StandaloneDeviceOperations,
        private val logger: Logger,
        override val adbExecutablePath: String,
    ) : IDeviceAdb {
        override val displayName: String get() = operations.displayName
        override val api: Int get() = operations.api
        override val serial: String get() = operations.serial
        override val isOnline: Boolean get() = operations.isOnline
        override fun execAdbShellCmd(cmd: String): String = operations.shell(cmd)
        override fun execAdbShellScript(cmd: String): String = operations.shellScript(cmd)

        override fun execAdbShellCmdStreaming(
            cmd: String, lineConsumer: (String) -> Unit, cancelSignal: () -> Boolean,
        ): Int {
            return try {
                operations.shellStreaming(cmd, lineConsumer, cancelSignal)
                0
            } catch (e: Exception) {
                logger.warn("adb streaming failed: $cmd", e)
                -1
            }
        }

        override fun push(from: File, to: String): Boolean = runCatching {
            operations.push(from, to)
            true
        }.onFailure { logger.warn("adb push failed, from: $from, to: $to", it) }.getOrDefault(false)

        override fun pull(from: String, to: File): Boolean = runCatching {
            operations.pull(from, to)
            true
        }.onFailure { logger.warn("adb pull failed, from: $from, to: $to", it) }.getOrDefault(false)

        override fun getDefaultLaunchActivity(apkFile: File): String? = ApkReader(apkFile, logger).getDefaultActivity()
        override fun getArch(packageName: String): String = operations.deployArch(packageName).name
        override fun getDeployArch(packageName: String): Deploy.Arch = operations.deployArch(packageName)
        override fun getProperty(name: String): String? = operations.getProperty(name)
    }
}
