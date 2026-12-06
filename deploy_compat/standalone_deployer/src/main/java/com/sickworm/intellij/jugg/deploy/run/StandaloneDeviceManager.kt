package com.sickworm.intellij.jugg.deploy.run

import com.android.ddmlib.AndroidDebugBridge
import com.android.ddmlib.CollectingOutputReceiver
import com.android.ddmlib.IShellOutputReceiver
import com.android.tools.deployer.common.AdbClient
import com.android.utils.StdLogger
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.api.IDevice
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** Provides the standalone ddmlib device boundary used by the shared deploy lifecycle. */
class StandaloneDeviceManager(adbFile: File) : AutoCloseable {
    private val converter = StandaloneDeployApiConverter()
    private val bridgeConnection = acquireBridge(adbFile)
    private val bridge = bridgeConnection.first
    val adbExecutablePath: String get() = bridgeConnection.second
    private var closed = false

    fun devices(): List<IDevice> = bridge.devices.map(converter::toJuggDevice)

    fun findDevice(serial: String): IDevice? = bridge.devices.firstOrNull { it.serialNumber == serial }
        ?.let(converter::toJuggDevice)

    fun deviceOperations(device: IDevice): StandaloneDeviceOperations =
        StandaloneDeviceOperations(converter.toStudioDevice(device))

    override fun close() {
        if (closed) return
        closed = true
        releaseBridge()
    }

    class StandaloneDeviceOperations internal constructor(private val device: com.android.ddmlib.IDevice) {
        private val adbClient = AdbClient(device, StdLogger(StdLogger.Level.ERROR))
        val displayName: String
            get() = listOfNotNull(device.getProperty("ro.product.manufacturer"), device.getProperty("ro.product.model"))
                .joinToString(" ").ifBlank { device.name }
        val api: Int get() = device.version.apiLevel
        val serial: String get() = device.serialNumber
        val isOnline: Boolean get() = device.isOnline

        fun shell(cmd: String): String {
            val receiver = CollectingOutputReceiver()
            device.executeShellCommand(cmd, receiver, 30, TimeUnit.SECONDS)
            return receiver.output.trim()
        }

        fun shellScript(cmd: String): String {
            val escaped = cmd.replace("'", "'\\''")
            return shell("sh -c '$escaped'")
        }

        fun shellStreaming(cmd: String, lineConsumer: (String) -> Unit, cancelSignal: () -> Boolean) {
            val receiver = object : IShellOutputReceiver {
                private val buffer = ByteArrayOutputStream()

                override fun addOutput(data: ByteArray, offset: Int, length: Int) {
                    val end = offset + length
                    var lineStart = offset
                    for (index in offset until end) {
                        if (data[index] != '\n'.code.toByte()) continue
                        buffer.write(data, lineStart, index - lineStart)
                        emitLine()
                        lineStart = index + 1
                    }
                    buffer.write(data, lineStart, end - lineStart)
                }

                override fun flush() {
                    if (buffer.size() > 0) emitLine()
                }

                private fun emitLine() {
                    lineConsumer(buffer.toString(StandardCharsets.UTF_8).trimEnd('\r'))
                    buffer.reset()
                }

                override fun isCancelled(): Boolean = cancelSignal()
            }
            device.executeShellCommand(cmd, receiver, 1, TimeUnit.HOURS)
        }

        fun push(from: File, to: String) {
            device.pushFile(from.path, to)
        }

        fun pull(from: String, to: File) {
            to.parentFile?.mkdirs()
            device.pullFile(from, to.path)
        }

        fun deployArch(packageName: String): Deploy.Arch {
            return runCatching {
                Deploy.Arch.valueOf(adbClient.getArch(adbClient.getPids(packageName)).name)
            }.getOrDefault(Deploy.Arch.ARCH_UNKNOWN)
        }

        fun getProperty(name: String): String? = device.getProperty(name)
    }

    companion object {
        private var connection: Pair<AndroidDebugBridge, String>? = null
        private var referenceCount = 0

        @Synchronized
        private fun acquireBridge(adbFile: File): Pair<AndroidDebugBridge, String> {
            AndroidDebugBridge.initIfNeeded(false)
            val createdHere = connection == null
            val current = connection ?: adbFile.absolutePath.let { path ->
                val bridge = checkNotNull(AndroidDebugBridge.createBridge(path, false)) {
                    "Could not start ADB bridge using $path."
                }
                bridge to path
            }
            try {
                val bridge = current.first
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!bridge.hasInitialDeviceList() && System.nanoTime() - deadline < 0) Thread.sleep(50)
                check(bridge.hasInitialDeviceList()) { "ADB initial device list did not become ready within 10 seconds." }
            } catch (failure: Throwable) {
                if (createdHere) {
                    // Use terminate() instead of disconnectBridge() to avoid invoking global `adb kill-server`
                    // without a timeout while still stopping DeviceMonitor/MonitorThread and resetting ddmlib state.
                    runCatching { AndroidDebugBridge.terminate() }
                        .exceptionOrNull()
                        ?.let(failure::addSuppressed)
                }
                // Restore interrupt status after cleanup so terminate() joins ddmlib threads without an early interrupt.
                if (failure is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                throw failure
            }
            if (createdHere) {
                connection = current
            }
            referenceCount++
            return current
        }

        @Synchronized
        private fun releaseBridge() {
            referenceCount--
            if (referenceCount > 0) return
            connection = null
            referenceCount = 0
            AndroidDebugBridge.disconnectBridge()
            AndroidDebugBridge.terminate()
        }
    }
}
