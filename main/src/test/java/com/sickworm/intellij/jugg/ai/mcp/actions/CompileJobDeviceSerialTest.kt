package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.GradleCompileExecutionResult
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.compiler.ui.TargetDeviceInfo
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.ide.logic.JuggRunInvocationResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CompileJobDeviceSerialTest {

    private val emulatorDevice = TargetDeviceInfo(
        serial = "emulator-5554",
        name = "Pixel_6 [emulator-5554]",
        api = 35,
    )
    private val expectedEmulatorDevices = listOf(
        mapOf("serial" to "emulator-5554", "name" to "Pixel_6 [emulator-5554]", "api" to 35),
    )

    @Before
    fun setUp() {
        CompileJobManager.resetForTest()
    }

    @After
    fun tearDown() {
        CompileJobManager.resetForTest()
    }

    @Test
    fun testDeployForwardsSerialToRunnerAndReturnsTargetDevices() {
        var capturedSerial: String? = null
        val runner = object : FakeJuggConfigurationRunner() {
            override fun runFirstConfigurationWithSpec(
                isRpcMode: Boolean,
                isSkipDeploy: Boolean,
                isAlwaysRestartApp: Boolean,
                androidTestRunSpec: AndroidTestRunSpec?,
                buildTargetOverride: BuildTarget?,
                targetDeviceSerial: String?,
            ): JuggRunInvocationResult {
                capturedSerial = targetDeviceSerial
                return successfulInvocation(targetDevices = listOf(emulatorDevice))
            }
        }
        val runtime = runtime(runner, FakeForceGradleCompileHelper())

        val result = CompileAndDeployMcpToolAction().execute(
            mapOf("projectDir" to "/test-project", "serial" to "device-2"), runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        assertEquals("device-2", capturedSerial)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(expectedEmulatorDevices, data["targetDevices"])
    }

    @Test
    fun testCleanReinstallReturnsTargetDevices() {
        val runner = object : FakeJuggConfigurationRunner() {
            override fun runCleanReinstall(targetDeviceSerial: String?): JuggRunInvocationResult {
                return successfulInvocation(targetDevices = listOf(emulatorDevice))
            }
        }
        val runtime = runtime(runner, FakeForceGradleCompileHelper())

        val result = CleanReinstallApkMcpToolAction().execute(
            mapOf("projectDir" to "/test-project"), runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(expectedEmulatorDevices, data["targetDevices"])
    }

    @Test
    fun testCompileOnlyOmitsTargetDevices() {
        val runner = object : FakeJuggConfigurationRunner() {
            override fun runFirstConfigurationWithSpec(
                isRpcMode: Boolean,
                isSkipDeploy: Boolean,
                isAlwaysRestartApp: Boolean,
                androidTestRunSpec: AndroidTestRunSpec?,
                buildTargetOverride: BuildTarget?,
                targetDeviceSerial: String?,
            ): JuggRunInvocationResult {
                return successfulInvocation(targetDevices = listOf(emulatorDevice))
            }
        }
        val runtime = runtime(runner, FakeForceGradleCompileHelper())

        val result = CompileOnlyMcpToolAction().execute(
            mapOf("projectDir" to "/test-project"), runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertFalse(data.containsKey("targetDevices"))
    }

    @Test
    fun testGradleBuildForwardsSerialToHelperAndReturnsTargetDevices() {
        var capturedSerial: String? = null
        val helper = object : FakeForceGradleCompileHelper() {
            override fun executeGradleCompileBlockingForDevice(
                autoConfirm: Boolean,
                useCleanAndReinstall: Boolean,
                targetDeviceSerial: String?,
            ): GradleCompileExecutionResult {
                capturedSerial = targetDeviceSerial
                return GradleCompileExecutionResult(
                    status = "success",
                    message = "success",
                    isCompileSuccess = true,
                    isDeploySuccess = true,
                    targetDevices = listOf(emulatorDevice),
                )
            }
        }
        val runtime = runtime(FakeJuggConfigurationRunner(), helper)

        val result = ForceGradleCompileMcpToolAction().execute(
            mapOf("projectDir" to "/test-project", "serial" to "device-2"), runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        assertEquals("device-2", capturedSerial)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(expectedEmulatorDevices, data["targetDevices"])
    }

    @Test
    fun testGetCompileStatusReturnsTargetDevicesAfterAsyncCompletion() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 20L
        val release = CountDownLatch(1)
        val helper = object : FakeForceGradleCompileHelper() {
            override fun executeGradleCompileBlockingForDevice(
                autoConfirm: Boolean,
                useCleanAndReinstall: Boolean,
                targetDeviceSerial: String?,
            ): GradleCompileExecutionResult {
                release.await(5, TimeUnit.SECONDS)
                return GradleCompileExecutionResult(
                    status = "failed",
                    message = "deploy failed",
                    isCompileSuccess = true,
                    isDeploySuccess = false,
                    targetDevices = listOf(emulatorDevice),
                )
            }
        }
        val runtime = runtime(FakeJuggConfigurationRunner(), helper)

        val initial = ForceGradleCompileMcpToolAction().execute(
            mapOf("projectDir" to "/test-project"), runtime,
        )
        @Suppress("UNCHECKED_CAST")
        val initialData = initial.data as Map<String, Any?>
        assertEquals("running", initialData["status"])
        assertFalse(initialData.containsKey("targetDevices"))
        val jobId = initialData["jobId"] as String

        release.countDown()
        val polled = GetCompileStatusMcpToolAction().execute(
            mapOf("projectDir" to "/test-project", "jobId" to jobId, "waitTimeoutMs" to 2000),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, polled.status)
        @Suppress("UNCHECKED_CAST")
        val polledData = polled.data as Map<String, Any?>
        assertEquals("failed", polledData["status"])
        assertEquals(expectedEmulatorDevices, polledData["targetDevices"])
        assertTrue(
            GetCompileStatusMcpToolAction().definition.outputSchema
                ?.properties?.get("data")?.properties?.containsKey("targetDevices") == true,
        )
    }

    private fun runtime(
        runner: IJuggConfigurationRunner,
        helper: ForceGradleCompileHelper,
    ): com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime {
        return object : com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime() {
            override val logger: Logger = Logger.getInstance("CompileJobDeviceSerialTest")
            override val deployTargetManager: IDeployTargetManager
                get() = throw UnsupportedOperationException("not used")
            override val forceGradleCompileHelper: ForceGradleCompileHelper = helper
            override val juggConfigurationRunner: IJuggConfigurationRunner = runner
        }
    }

    private fun successfulInvocation(
        targetDevices: List<TargetDeviceInfo> = emptyList(),
    ): JuggRunInvocationResult {
        return JuggRunInvocationResult(
            isSuccess = true,
            runResult = RunResult(
                isGradleCompile = false,
                isCompileSuccess = true,
                isDeploySuccess = true,
                isCancel = false,
                targetDevices = targetDevices,
            ),
        )
    }
}
