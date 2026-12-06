package com.sickworm.intellij.jugg.deploy

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.deploy.data.ParsedDex
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.File

class CompatDeployHelperTest {

    @Test
    fun `all ASUS devices automatically use compat deploy`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val data = deployDataFor("com.example.app")

            mapOf<String?, Boolean>(
                null to false,
                "samsung" to false,
                "asus" to true,
                " ASUS " to true,
            ).forEach { (manufacturer, expected) ->
                assertEquals(manufacturer, expected, helper.isEnableCompatDeploy(FakeDevice(manufacturer), data))
            }
        }
    }

    @Test
    fun `clearing last recorded application removes device record instead of enabling force compat`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("xiaomi")
            val appA = deployDataFor("com.example.a")
            val appB = deployDataFor("com.example.b")

            helper.recordCompatDeviceRecord(device, listOf("com.example.a"))
            assertFalse(helper.isForceCompatDevice(device))
            assertTrue(helper.isEnableCompatDeploy(device, appA))
            assertFalse(helper.isEnableCompatDeploy(device, appB))

            helper.clearCompatDeviceRecord(device, listOf("com.example.a"))

            assertFalse(helper.isForceCompatDevice(device))
            assertFalse(helper.isEnableCompatDeploy(device, appA))
            assertFalse(helper.isEnableCompatDeploy(device, appB))
        }
    }

    @Test
    fun `clearing one of two recorded applications keeps the remaining application`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("xiaomi")
            val appA = deployDataFor("com.example.a")
            val appB = deployDataFor("com.example.b")

            helper.recordCompatDeviceRecord(device, listOf("com.example.a", "com.example.b"))
            helper.clearCompatDeviceRecord(device, listOf("com.example.a"))

            assertFalse(helper.isForceCompatDevice(device))
            assertFalse(helper.isEnableCompatDeploy(device, appA))
            assertTrue(helper.isEnableCompatDeploy(device, appB))
        }
    }

    @Test
    fun `clearing with empty applications list is a no-op`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("xiaomi")
            val appA = deployDataFor("com.example.a")

            helper.recordCompatDeviceRecord(device, listOf("com.example.a"))
            val beforeJson = JuggSettings.deviceCompatRecordJson

            helper.clearCompatDeviceRecord(device, emptyList())

            assertEquals(beforeJson, JuggSettings.deviceCompatRecordJson)
            assertFalse(helper.isForceCompatDevice(device))
            assertTrue(helper.isEnableCompatDeploy(device, appA))

            // Also verify empty list does not clear whole-device force compat
            helper.recordCompatDeviceRecord(device, null)
            val beforeForceJson = JuggSettings.deviceCompatRecordJson
            helper.clearCompatDeviceRecord(device, emptyList())

            assertEquals(beforeForceJson, JuggSettings.deviceCompatRecordJson)
            assertTrue(helper.isForceCompatDevice(device))
            assertTrue(helper.isEnableCompatDeploy(device, appA))
        }
    }

    @Test
    fun `clearing specific application preserves whole-device force compat record`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("samsung")
            val appA = deployDataFor("com.example.a")
            val appB = deployDataFor("com.example.b")

            helper.recordCompatDeviceRecord(device, null)
            assertTrue(helper.isForceCompatDevice(device))

            helper.clearCompatDeviceRecord(device, listOf("com.example.a"))

            assertTrue(helper.isForceCompatDevice(device))
            assertTrue(helper.isEnableCompatDeploy(device, appA))
            assertTrue(helper.isEnableCompatDeploy(device, appB))
        }
    }

    @Test
    fun `clearing with null applications removes whole-device force compat record`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("samsung")
            val appA = deployDataFor("com.example.a")

            helper.recordCompatDeviceRecord(device, null)
            assertTrue(helper.isForceCompatDevice(device))

            helper.clearCompatDeviceRecord(device, null)

            assertFalse(helper.isForceCompatDevice(device))
            assertFalse(helper.isEnableCompatDeploy(device, appA))
        }
    }

    @Test
    fun `clearing specific application when device has no record is a no-op`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val otherDevice = FakeDevice("xiaomi", displayName = "other")
            val unrecordedDevice = FakeDevice("samsung", displayName = "unrecorded")

            helper.recordCompatDeviceRecord(otherDevice, listOf("com.example.other"))
            val beforeJson = JuggSettings.deviceCompatRecordJson

            helper.clearCompatDeviceRecord(unrecordedDevice, listOf("com.example.a"))

            assertEquals(beforeJson, JuggSettings.deviceCompatRecordJson)
            assertFalse(helper.isForceCompatDevice(unrecordedDevice))
            assertTrue(helper.isEnableCompatDeploy(otherDevice, deployDataFor("com.example.other")))
        }
    }

    @Test
    fun `devices below API 30 and HarmonyOS devices automatically enable compat deploy`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val data = deployDataFor("com.example.app")

            assertTrue(helper.isEnableCompatDeploy(FakeDevice("google", api = 29), data))
            assertFalse(helper.isEnableCompatDeploy(FakeDevice("google", api = 30), data))
            assertTrue(helper.isEnableCompatDeploy(FakeDevice("huawei", harmonyVersion = "4.0.0"), data))
            assertFalse(helper.isEnableCompatDeploy(FakeDevice("huawei", harmonyVersion = "   "), data))
        }
    }

    @Test
    fun `application-scoped compat ignores other-targeting test APKs and merges without narrowing force compat`() {
        withCleanCompatRecords {
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("xiaomi")

            helper.recordCompatDeviceRecord(device, listOf("com.example.a"))
            helper.recordCompatDeviceRecord(device, listOf("com.example.a", "com.example.b"))

            assertTrue(helper.isEnableCompatDeploy(device, deployDataFor("com.example.a")))
            assertTrue(helper.isEnableCompatDeploy(device, deployDataFor("com.example.b")))
            assertFalse(helper.isEnableCompatDeploy(device, deployDataFor("com.example.c")))

            val otherTargetingTestOnly = deployDataFor("com.example.a", isOtherTargetingTestApk = true)
            assertFalse(helper.isEnableCompatDeploy(device, otherTargetingTestOnly))

            // Whole-device force compat must not be narrowed when recording an app-scoped entry.
            helper.recordCompatDeviceRecord(device, null)
            assertTrue(helper.isForceCompatDevice(device))
            helper.recordCompatDeviceRecord(device, listOf("com.example.a"))
            assertTrue(helper.isForceCompatDevice(device))
            assertTrue(helper.isEnableCompatDeploy(device, deployDataFor("com.example.c")))
        }
    }

    @Test
    fun `malformed persisted compat JSON falls back to empty records without throwing`() {
        withCleanCompatRecords {
            JuggSettings.deviceCompatRecordJson = "{not-valid-json"
            val helper = CompatDeployHelper(Mockito.mock(Logger::class.java))
            val device = FakeDevice("google")

            assertFalse(helper.isForceCompatDevice(device))
            assertFalse(helper.isEnableCompatDeploy(device, deployDataFor("com.example.app")))
        }
    }

    private fun withCleanCompatRecords(block: () -> Unit) {
        val oldRecordJson = JuggSettings.deviceCompatRecordJson
        JuggSettings.deviceCompatRecordJson = "[]"
        try {
            block()
        } finally {
            JuggSettings.deviceCompatRecordJson = oldRecordJson
        }
    }

    private fun deployDataFor(applicationId: String, isOtherTargetingTestApk: Boolean = false): JuggDeployData {
        val apkInfo = if (isOtherTargetingTestApk) {
            ApkInfo(
                files = listOf(ApkFileUnit(applicationId, "", true, File("$applicationId.apk"))),
                applicationId = applicationId,
                instrumentationTargetPackage = "com.example.other.target",
            )
        } else {
            ApkInfo(File("$applicationId.apk"), applicationId)
        }
        return JuggDeployData(
            apks = listOf(apkInfo),
            newClasses = emptyList(),
            hotFixModifiedClasses = emptyList(),
            hotReloadModifiedClasses = emptyList(),
            effectedClassNodes = emptyList(),
            overlays = emptyList(),
            parsedDex = ParsedDex.EMPTY,
            isFullRes = false,
            isWarmUp = false,
        )
    }

    private class FakeDevice(
        private val manufacturer: String?,
        override val displayName: String = "fake",
        override val api: Int = 35,
        private val harmonyVersion: String? = null,
    ) : IDeviceAdb {
        override val serial: String = "serial"
        override val isOnline: Boolean = true

        override fun execAdbShellCmd(cmd: String): String = ""
        override fun push(from: File, to: String): Boolean = true
        override fun pull(from: String, to: File): Boolean = true
        override fun getDefaultLaunchActivity(apkFile: File): String? = null
        override fun getArch(packageName: String): String = ""
        override fun getProperty(name: String): String? {
            return when (name) {
                "ro.product.manufacturer" -> manufacturer
                "hw_sc.build.platform.version" -> harmonyVersion
                else -> null
            }
        }
    }
}
