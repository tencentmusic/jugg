package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File

class ActivityStackMcpToolActionTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        McpAppReadyGuard.resetForTest()
    }

    @After
    fun tearDown() {
        McpAppReadyGuard.resetForTest()
    }

    @Test
    fun `topActivity precedence prefers topResumedActivity over mResumedActivity and filters same task with deduplication`() {
        val dumpsys = """
            Task{aaa #123 visible=true}
              * Hist #1: ActivityRecord{111 u0 com.example.app/.DetailActivity t123}
              * Hist #0: ActivityRecord{222 u0 com.example.app/.MainActivity t123}
              * Hist #0: ActivityRecord{333 u0 com.example.app/.MainActivity t123}
            Task{bbb #456 visible=false}
              * Hist #0: ActivityRecord{444 u0 com.other.app/.OtherActivity t456}
            mFocusedActivity: ActivityRecord{555 u0 com.other.app/.OtherActivity t456}
            mResumedActivity: ActivityRecord{666 u0 com.example.app/.MainActivity t123}
            topResumedActivity=ActivityRecord{777 u0 com.example.app/.DetailActivity t123}
        """.trimIndent()

        val projectDir = folder.newFolder("activity-stack-proj")
        val runtime = runtimeWithAdb(projectDir, FakeShellAdb { dumpsys })
        val result = ActivityStackMcpToolAction().execute(mapOf("projectDir" to projectDir.path), runtime)

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any>
        assertEquals("com.example.app/.DetailActivity", data["topActivity"])
        assertEquals(
            listOf("com.example.app/.DetailActivity", "com.example.app/.MainActivity"),
            data["activities"],
        )
        val dumpFile = File(data["dumpFile"] as String)
        assertTrue(dumpFile.isFile)
        assertEquals(dumpsys, dumpFile.readText())
        assertEquals(1, result.artifacts.size)
        assertEquals(dumpFile.absolutePath, result.artifacts.single().path)
    }

    @Test
    fun `topActivity falls back across mResumedActivity, mFocusedActivity, and first ActivityRecord`() {
        val projectDir = folder.newFolder("fallback-proj")

        val resumedOnly = """
            Task{aaa #10}
              * Hist #0: ActivityRecord{1 u0 com.example.app/.HomeActivity t10}
            mFocusedActivity: ActivityRecord{2 u0 com.example.app/.FocusActivity t10}
            mResumedActivity: ActivityRecord{3 u0 com.example.app/.ResumedActivity t10}
        """.trimIndent()
        val res1 = ActivityStackMcpToolAction().execute(
            mapOf("projectDir" to projectDir.path),
            runtimeWithAdb(projectDir, FakeShellAdb { resumedOnly }),
        )
        @Suppress("UNCHECKED_CAST")
        assertEquals("com.example.app/.ResumedActivity", (res1.data as Map<String, Any>)["topActivity"])

        val focusedOnly = """
            Task{aaa #10}
              * Hist #0: ActivityRecord{1 u0 com.example.app/.HomeActivity t10}
            mFocusedActivity: ActivityRecord{2 u0 com.example.app/.FocusActivity t10}
        """.trimIndent()
        val res2 = ActivityStackMcpToolAction().execute(
            mapOf("projectDir" to projectDir.path),
            runtimeWithAdb(projectDir, FakeShellAdb { focusedOnly }),
        )
        @Suppress("UNCHECKED_CAST")
        assertEquals("com.example.app/.FocusActivity", (res2.data as Map<String, Any>)["topActivity"])

        val recordOnly = """
            Task{aaa #20}
              * Hist #0: ActivityRecord{1 u0 com.example.app/.FirstActivity}
              * Hist #1: ActivityRecord{2 u0 com.example.app/.SecondActivity}
        """.trimIndent()
        val res3 = ActivityStackMcpToolAction().execute(
            mapOf("projectDir" to projectDir.path),
            runtimeWithAdb(projectDir, FakeShellAdb { recordOnly }),
        )
        @Suppress("UNCHECKED_CAST")
        val data3 = res3.data as Map<String, Any>
        assertEquals("com.example.app/.FirstActivity", data3["topActivity"])
        assertEquals(listOf("com.example.app/.FirstActivity", "com.example.app/.SecondActivity"), data3["activities"])
    }

    @Test
    fun `blank dumpsys output and adb exception return INTERNAL_ERROR`() {
        val projectDir = folder.newFolder("err-proj")

        val blankResult = ActivityStackMcpToolAction().execute(
            mapOf("projectDir" to projectDir.path),
            runtimeWithAdb(projectDir, FakeShellAdb { "   \n  " }),
        )
        assertEquals(McpToolStatus.ERROR, blankResult.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, blankResult.errorCode)
        assertTrue(blankResult.message.contains("empty dumpsys output"))

        val throwingResult = ActivityStackMcpToolAction().execute(
            mapOf("projectDir" to projectDir.path),
            runtimeWithAdb(projectDir, FakeShellAdb { throw IllegalStateException("adb disconnected") }),
        )
        assertEquals(McpToolStatus.ERROR, throwingResult.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, throwingResult.errorCode)
        assertTrue(throwingResult.message.contains("adb disconnected"))
    }

    private fun runtimeWithAdb(projectDirFile: File, adb: IDeviceAdb): TestMcpRuntime {
        val device = Mockito.mock(IDevice::class.java)
        Mockito.`when`(device.serialNumber).thenReturn(adb.serial)
        Mockito.`when`(device.isOnline).thenReturn(true)
        val targetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(targetManager.getSelectedDevices()).thenReturn(listOf(device))
        Mockito.`when`(targetManager.getConnectedDevices()).thenReturn(listOf(device))
        Mockito.`when`(targetManager.getTargetDevices(null)).thenReturn(listOf(device))
        Mockito.`when`(targetManager.getTargetDevices(adb.serial)).thenReturn(listOf(device))
        Mockito.`when`(targetManager.createDeviceAdb(device)).thenReturn(adb)
        return object : TestMcpRuntime() {
            override val projectDir: String = projectDirFile.absolutePath
            override val logger: Logger = Logger.getInstance("ActivityStackMcpToolActionTest")
            override val deployTargetManager: IDeployTargetManager = targetManager
            override val forceGradleCompileHelper: ForceGradleCompileHelper = FakeForceGradleCompileHelper()
            override val juggConfigurationRunner: IJuggConfigurationRunner = FakeJuggConfigurationRunner()
        }
    }

    private class FakeShellAdb(private val onShell: (String) -> String) : IDeviceAdb {
        override val displayName: String = "Pixel"
        override val api: Int = 34
        override val serial: String = "emulator-5554"
        override val isOnline: Boolean = true
        override fun execAdbShellCmd(cmd: String): String = onShell(cmd)
        override fun push(from: File, to: String): Boolean = true
        override fun pull(from: String, to: File): Boolean = true
        override fun getDefaultLaunchActivity(apkFile: File): String? = null
        override fun getArch(packageName: String): String = "ARCH_64_BIT"
        override fun getProperty(name: String): String? = null
    }
}
