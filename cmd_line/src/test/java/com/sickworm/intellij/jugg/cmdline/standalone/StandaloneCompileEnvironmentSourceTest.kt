package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.viewhierarchy.ViewHierarchyClient
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StandaloneCompileEnvironmentSourceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val logger = Logger.getInstance("StandaloneCompileEnvironmentSourceTest")

    @Test
    fun `android sdk and adb fall back to project local properties`() {
        val projectDir = temporary.newFolder()
        val adb = createAdb(projectDir.resolve("android-sdk"))
        projectDir.resolve("local.properties").writeText("sdk.dir=${adb.parentFile.parentFile.invariantSeparatorsPath}\n")

        val source = StandaloneCompileEnvironmentSource(projectDir, emptyMap())
        assertEquals(adb.parentFile.parentFile.canonicalFile, source.getAndroidHome(logger))
        assertEquals(adb.canonicalFile, source.resolveAdb(logger))
    }

    @Test
    fun `adb prefers android home then android sdk root then local properties`() {
        val projectDir = temporary.newFolder()
        val localAdb = createAdb(projectDir.resolve("local-sdk"))
        val homeAdb = createAdb(projectDir.resolve("home-sdk"))
        val rootAdb = createAdb(projectDir.resolve("root-sdk"))
        projectDir.resolve("local.properties").writeText("sdk.dir=${localAdb.parentFile.parentFile.invariantSeparatorsPath}\n")
        val environment = mapOf(
            "ANDROID_HOME" to homeAdb.parentFile.parentFile.path,
            "ANDROID_SDK_ROOT" to rootAdb.parentFile.parentFile.path,
        )

        assertEquals(homeAdb, StandaloneCompileEnvironmentSource(projectDir, environment).resolveAdb(logger))
        assertEquals(rootAdb, StandaloneCompileEnvironmentSource(projectDir, environment + ("ANDROID_HOME" to ""))
            .resolveAdb(logger))
    }

    @Test
    fun `view hierarchy forwards through the project sdk adb`() {
        assumeTrue(File("/bin/sh").isFile)
        val projectDir = temporary.newFolder()
        val adb = createAdb(projectDir.resolve("android-sdk"))
        adb.writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > \"\$(dirname \"\$0\")/forward-args\"\nexit 1\n")
        assertTrue(adb.setExecutable(true))
        projectDir.resolve("local.properties").writeText("sdk.dir=${adb.parentFile.parentFile.invariantSeparatorsPath}\n")
        val source = StandaloneCompileEnvironmentSource(projectDir, emptyMap())
        val device = Mockito.mock(IDeviceAdb::class.java)
        Mockito.`when`(device.serial).thenReturn("test-device")
        Mockito.`when`(device.execAdbShellScript(Mockito.anyString())).thenReturn("")
        Mockito.`when`(device.adbExecutablePath).thenReturn(source.resolveAdb(logger).absolutePath)

        assertNull(ViewHierarchyClient(device, "com.example.app").dumpLayout())
        val arguments = adb.resolveSibling("forward-args").readLines()
        assertEquals(listOf("-s", "test-device", "forward"), arguments.take(3))
        assertTrue(arguments[3].startsWith("tcp:"))
        assertEquals("localabstract:jugg_vh", arguments[4])
    }

    private fun createAdb(sdkDir: File): File = sdkDir.resolve("platform-tools/adb").apply {
        parentFile.mkdirs()
        createNewFile()
    }
}
