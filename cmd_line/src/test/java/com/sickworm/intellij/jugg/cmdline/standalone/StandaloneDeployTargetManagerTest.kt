package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.DeviceSelectionResolver
import com.sickworm.intellij.jugg.ai.mcp.DeviceSelectionResult
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.actions.GetStatusMcpToolAction
import com.sickworm.intellij.jugg.ai.mcp.actions.RestartAppMcpToolAction
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.GradleCompileExecutionResult
import com.sickworm.intellij.jugg.compiler.IIncrementalCompileFallbackChecker
import com.sickworm.intellij.jugg.compiler.RemoteSshInfoResult
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.api.AndroidVersion
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.run.IDeployHost
import com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneDeployTargetManagerTest {

    @Test
    fun `default selection returns all online devices`() {
        assumeTrue(System.getenv("ANDROID_SERIAL").isNullOrBlank())
        val first = device("device-1")
        val second = device("device-2")
        val deviceManager = Mockito.mock(StandaloneDeviceManager::class.java)
        Mockito.`when`(deviceManager.devices()).thenReturn(listOf(second, first))
        val manager = StandaloneDeployTargetManager(
            deviceManagerProvider = { deviceManager },
            environmentProvider = { Mockito.mock(IDeployHost::class.java) },
            logger = Logger.getInstance("StandaloneDeployTargetManagerTest"),
        )

        assertEquals(listOf(first, second), manager.getSelectedDevices())
    }

    @Test
    fun `error logs include every target device`() {
        assumeTrue(System.getenv("ANDROID_SERIAL").isNullOrBlank())
        val first = device("device-1")
        val second = device("device-2")
        val deviceManager = Mockito.mock(StandaloneDeviceManager::class.java)
        Mockito.`when`(deviceManager.devices()).thenReturn(listOf(first, second))
        val host = Mockito.mock(IDeployHost::class.java)
        val logger = Logger.getInstance("StandaloneDeployTargetManagerTest")
        val firstAdb = adb("first log")
        val secondAdb = adb("second log")
        Mockito.`when`(host.createDeviceAdb(first, logger))
            .thenReturn(firstAdb)
        Mockito.`when`(host.createDeviceAdb(second, logger))
            .thenReturn(secondAdb)
        val manager = StandaloneDeployTargetManager(
            deviceManagerProvider = { deviceManager },
            environmentProvider = { host },
            logger = logger,
        )

        val logs = manager.dumpErrorLogs()

        assertTrue(logs.contains("Devices: [device-1, device-2]"))
        assertTrue(logs.contains("first log"))
        assertTrue(logs.contains("second log"))
    }

    @Test
    fun `offline ANDROID_SERIAL returns empty selection without throwing and allows explicit serial`() {
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            StandaloneDeployTargetManagerTest::class.java.name,
        ).apply {
            environment()["ANDROID_SERIAL"] = "offline-serial"
            redirectErrorStream(true)
        }.start()

        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Child process timed out:\n$output")
        assertEquals(0, process.exitValue(), "Child process failed:\n$output")
        assertTrue(output.contains("OFFLINE_ANDROID_SERIAL_OK"), "Unexpected child output:\n$output")
    }

    private fun device(serial: String): IDevice = createDevice(serial)

    private fun adb(log: String): IDeviceAdb = createAdb(log)

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val onlineOther = createDevice("online-other")
            val deviceManager = Mockito.mock(StandaloneDeviceManager::class.java)
            Mockito.`when`(deviceManager.devices()).thenReturn(listOf(onlineOther))

            val logger = Logger.getInstance("StandaloneDeployTargetManagerTest.Child")
            val apkFile = File("/tmp/app.apk")
            val onlineAdb = createAdb("other log")
            Mockito.`when`(onlineAdb.getPids("com.example.app")).thenReturn(listOf(1234))
            Mockito.`when`(onlineAdb.getDefaultLaunchActivity(apkFile)).thenReturn("com.example.app/.MainActivity")
            val host = Mockito.mock(IDeployHost::class.java)
            Mockito.`when`(host.createDeviceAdb(onlineOther, logger)).thenReturn(onlineAdb)

            val manager = StandaloneDeployTargetManager(
                deviceManagerProvider = { deviceManager },
                environmentProvider = { host },
                logger = logger,
            ).apply {
                setApks(
                    listOf(
                        ApkInfo(
                            files = listOf(ApkFileUnit("com.example.app", "", true, apkFile)),
                            applicationId = "com.example.app",
                        ),
                    ),
                )
            }

            assertEquals(emptyList(), manager.getSelectedDevices())
            assertFalse(manager.hasDevice)
            assertEquals(listOf(onlineOther), manager.getTargetDevices("online-other"))

            val defaultSelection = DeviceSelectionResolver().resolve(manager)
            assertTrue(defaultSelection is DeviceSelectionResult.NoDevice, "Expected NoDevice, got $defaultSelection")
            assertTrue(defaultSelection.messageDetail.contains("offline-serial"))

            val explicitSelection = DeviceSelectionResolver().resolve(manager, "online-other")
            assertTrue(explicitSelection is DeviceSelectionResult.Selected, "Expected Selected, got $explicitSelection")
            assertEquals(onlineOther, explicitSelection.device)

            val historyManager = Mockito.mock(IDeployHistoryManager::class.java)
            Mockito.`when`(historyManager.hasBeenFullCompiled).thenReturn(true)
            val stateManager = DeployStateManager(
                deployTargetManager = manager,
                deployHistoryManager = historyManager,
                hostDeployStateResolver = StandaloneHostDeployStateResolver({ host }, logger),
                logger = logger,
            )
            val defaultDeployState = stateManager.updateDeployState()
            assertTrue(defaultDeployState.isReadyIncCompile, "Expected compile to remain available, got $defaultDeployState")

            val runtime = createRuntime(manager, stateManager, logger)
            val statusNoSerial = GetStatusMcpToolAction().execute(mapOf("projectDir" to "/tmp/test"), runtime)
            assertEquals(McpToolStatus.OK, statusNoSerial.status)
            @Suppress("UNCHECKED_CAST")
            val statusNoSerialData = statusNoSerial.data as Map<String, Any>
            assertEquals(false, statusNoSerialData["hasDevice"])
            assertTrue((statusNoSerialData["stateMessage"] as String).contains("offline-serial"))

            val statusExplicit = GetStatusMcpToolAction().execute(
                mapOf("projectDir" to "/tmp/test", "serial" to "online-other"),
                runtime,
            )
            assertEquals(McpToolStatus.OK, statusExplicit.status)
            @Suppress("UNCHECKED_CAST")
            val statusExplicitData = statusExplicit.data as Map<String, Any>
            assertEquals(true, statusExplicitData["hasDevice"])

            val restartNoSerial = RestartAppMcpToolAction().execute(mapOf("projectDir" to "/tmp/test"), runtime)
            assertEquals(McpToolStatus.ERROR, restartNoSerial.status)
            assertEquals(McpErrorCode.NO_DEVICE, restartNoSerial.errorCode)
            assertTrue(restartNoSerial.message.contains("offline-serial"))

            val restartExplicit = RestartAppMcpToolAction().execute(
                mapOf("projectDir" to "/tmp/test", "serial" to "online-other"),
                runtime,
            )
            assertEquals(McpToolStatus.OK, restartExplicit.status)

            val logs = manager.dumpErrorLogs()
            assertTrue(logs.contains("Devices: []"))

            println("OFFLINE_ANDROID_SERIAL_OK")
        }

        private fun createDevice(serial: String): IDevice {
            return Mockito.mock(IDevice::class.java).also {
                Mockito.`when`(it.serialNumber).thenReturn(serial)
                Mockito.`when`(it.name).thenReturn(serial)
                Mockito.`when`(it.isOnline).thenReturn(true)
                Mockito.`when`(it.version).thenReturn(AndroidVersion(34))
            }
        }

        private fun createAdb(log: String): IDeviceAdb {
            return Mockito.mock(IDeviceAdb::class.java).also {
                Mockito.`when`(it.isOnline).thenReturn(true)
                Mockito.`when`(it.serial).thenReturn("online-other")
                Mockito.`when`(it.execAdbShellCmd("logcat -t100000")).thenReturn(log)
                Mockito.`when`(it.execAdbShellCmd("am start -S -n com.example.app/com.example.app/.MainActivity"))
                    .thenReturn("Starting: Intent")
            }
        }

        private fun createRuntime(
            targetManager: IDeployTargetManager,
            stateManager: IDeployStateManager,
            logger: Logger,
        ): IMcpRuntime {
            val runner = Mockito.mock(IJuggConfigurationRunner::class.java)
            val deployFileManager = Mockito.mock(DeployFileManager::class.java)
            Mockito.`when`(deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
            return object : IMcpRuntime {
                override val logger: Logger = logger
                override val projectDir: String = "/tmp/test"
                override val compileLatestLogPath: String = "/tmp/test/compile_latest.log"
                override val deployTargetManager: IDeployTargetManager = targetManager
                override val deployStateManager: IDeployStateManager = stateManager
                override val deployFileManager: DeployFileManager = deployFileManager
                override val forceGradleCompileHelper: ForceGradleCompileHelper = object : ForceGradleCompileHelper() {
                    override fun executeGradleCompile(autoConfirm: Boolean, useCleanAndReinstall: Boolean) = Unit
                    override fun executeGradleCompileBlocking(
                        autoConfirm: Boolean,
                        useCleanAndReinstall: Boolean,
                    ): GradleCompileExecutionResult = throw UnsupportedOperationException()
                    override fun resolveExecutionType(): String = "local"
                    override fun requestRemoteSshInfo(requestedBy: String, reason: String): RemoteSshInfoResult =
                        throw UnsupportedOperationException()
                }
                override val juggConfigurationRunner: IJuggConfigurationRunner = runner
                override val incrementalCompileFallbackChecker: IIncrementalCompileFallbackChecker? = null
                override fun refreshChangedFilesForStatus() = Unit
                override fun <T> withProjectStateLocked(action: () -> T): T = action()
                override fun <T : Any> tryWithProjectStateLocked(action: () -> T): T = action()
                override fun isAppReadyDeploy(): Boolean = stateManager.updateDeployState().isReadyDeploy
            }
        }
    }
}
