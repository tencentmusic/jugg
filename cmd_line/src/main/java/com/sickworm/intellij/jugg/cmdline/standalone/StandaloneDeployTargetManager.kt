package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.deploy.AdbCmdHelper
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.run.IDeployHost
import com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager

/** Resolves online adb devices and performs app lifecycle operations for standalone runs. */
class StandaloneDeployTargetManager(
    private val deviceManagerProvider: () -> StandaloneDeviceManager,
    private val environmentProvider: () -> IDeployHost,
    private val logger: Logger,
) : IDeployTargetManager {
    private var apks = emptyList<ApkInfo>()

    @Synchronized
    override fun setApks(apks: List<ApkInfo>) {
        this.apks = apks
    }

    @Synchronized
    override fun getApks(): List<ApkInfo> = apks

    override fun getSelectedDevices(): List<IDevice> {
        val connectedDevices = getConnectedDevices()
        val selectedSerial = configuredSelectedSerial() ?: return connectedDevices
        val selected = connectedDevices.firstOrNull { it.serialNumber == selectedSerial }
        if (selected == null) {
            logger.debug("Selected device $selectedSerial is not online.")
            return emptyList()
        }
        return listOf(selected)
    }

    override fun getSelectedDeviceUnavailableReason(): String? {
        val selectedSerial = configuredSelectedSerial() ?: return null
        val isOnline = getConnectedDevices().any { it.serialNumber == selectedSerial }
        return if (isOnline) null else "Selected device $selectedSerial is not online."
    }

    private fun configuredSelectedSerial(): String? {
        return System.getenv("ANDROID_SERIAL")?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun getConnectedDevices(): List<IDevice> {
        return runCatching { deviceManagerProvider().devices().filter(IDevice::isOnline).sortedBy(IDevice::serialNumber) }
            .onFailure { logger.debug("Read standalone devices failed", it) }
            .getOrDefault(emptyList())
    }

    override fun createDeviceAdb(device: IDevice) = environmentProvider().createDeviceAdb(device, logger)

    override fun startApp(device: IDevice): Boolean = runLifecycle(device) { helper ->
        helper.startDefaultApp(getPackageName(), getApks(), isRestart = false)
    }

    override fun restartApp(device: IDevice): Boolean = runLifecycle(device) { helper ->
        helper.startDefaultApp(getPackageName(), getApks())
    }

    override fun stopApp(device: IDevice): Boolean = runLifecycle(device) { it.stopApp(getPackageName()) }

    override fun isAppForeground(device: IDevice): Boolean = adb(device).isAppForeground(getPackageName())

    override fun isAppInstalled(device: IDevice): Boolean = adb(device).isAppInstalled(getPackageName())

    override fun getPackageName(): String = getApks().firstOrNull()?.applicationId
        ?: throw IllegalStateException("APK applicationId is unavailable")

    override fun dumpErrorLogs(): String = dumpErrorLogs(null)

    override fun dumpErrorLogs(serial: String?): String {
        return buildString {
            appendLine("[Dump error logs start]")
            val devices = getTargetDevices(serial)
            appendLine("Devices: ${devices.map { it.name }}")
            devices.forEach { device ->
                appendLine("[Dump Device: ${device.name} start]")
                appendLine(runCatching { adb(device).dumpErrorLog() }.getOrElse { "Dump error logs failed: ${it.message}" })
                appendLine("[Dump Device: ${device.name} end]")
            }
            appendLine("[Dump error logs end]")
        }
    }

    private fun runLifecycle(device: IDevice, action: (AdbCmdHelper) -> Unit): Boolean {
        return runCatching { action(adb(device)); true }
            .onFailure { logger.warn("Standalone app lifecycle operation failed", it) }
            .getOrDefault(false)
    }

    private fun adb(device: IDevice): AdbCmdHelper {
        return AdbCmdHelper(createDeviceAdb(device), logger)
    }
}
