package com.sickworm.intellij.jugg.deploy.run

import com.android.ddmlib.AndroidDebugBridge
import com.android.ddmlib.Client
import com.android.ddmlib.ClientData
import com.android.ddmlib.IDevice
import com.android.ddmlib.IShellOutputReceiver
import com.sickworm.intellij.jugg.deploy.api.Deploy
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneDeviceOperationsTest {
    @Test
    fun `streamed log lines retain UTF-8 characters split between ADB chunks`() {
        val device = mock<IDevice>()
        doAnswer {
            val receiver = it.getArgument<IShellOutputReceiver>(1)
            val output = "\n日志就绪\r\nlast line".toByteArray()
            receiver.addOutput(output, 1, 2)
            receiver.addOutput(output, 3, output.size - 3)
            receiver.flush()
            null
        }.`when`(device).executeShellCommand(eq("logcat"), any(), eq(1L), eq(TimeUnit.HOURS))

        val lines = mutableListOf<String>()
        StandaloneDeviceManager.StandaloneDeviceOperations(device).shellStreaming("logcat", lines::add) { false }

        assertEquals(listOf("日志就绪", "last line"), lines)
    }

    @Test
    fun `shared adb executable comes from the SDK that successfully opened the bridge`() {
        val unavailableAdb = File("unavailable-sdk/platform-tools/adb")
        val effectiveAdb = File("working-sdk/platform-tools/adb")
        val bridge = mock<AndroidDebugBridge>()
        whenever(bridge.hasInitialDeviceList()).thenReturn(true)

        Mockito.mockStatic(AndroidDebugBridge::class.java).use { adbBridge ->
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(effectiveAdb.absolutePath, false) }
                .thenReturn(bridge)
            assertFailsWith<IllegalStateException> { StandaloneDeviceManager(unavailableAdb) }

            StandaloneDeviceManager(effectiveAdb).use { first ->
                StandaloneDeviceManager(unavailableAdb).use { second ->
                    assertEquals(effectiveAdb.absolutePath, first.adbExecutablePath)
                    assertEquals(first.adbExecutablePath, second.adbExecutablePath)
                }
            }
        }
    }

    @Test
    fun `interrupted initial device list wait cleans up failed bridge and lets next SDK connect`() {
        val failingAdb = File("failing-sdk/platform-tools/adb")
        val workingAdb = File("working-sdk/platform-tools/adb")
        val unreadyBridge = mock<AndroidDebugBridge>()
        val readyBridge = mock<AndroidDebugBridge>()
        whenever(unreadyBridge.hasInitialDeviceList()).thenReturn(false)
        whenever(readyBridge.hasInitialDeviceList()).thenReturn(true)

        var interruptedDuringTerminate: Boolean? = null

        Mockito.mockStatic(AndroidDebugBridge::class.java).use { adbBridge ->
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(failingAdb.absolutePath, false) }
                .thenReturn(unreadyBridge)
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(workingAdb.absolutePath, false) }
                .thenReturn(readyBridge)
            adbBridge.`when`<Unit> { AndroidDebugBridge.terminate() }.thenAnswer {
                if (interruptedDuringTerminate == null) {
                    interruptedDuringTerminate = Thread.currentThread().isInterrupted
                }
            }

            try {
                Thread.currentThread().interrupt()
                assertFailsWith<InterruptedException> { StandaloneDeviceManager(failingAdb) }
                assertTrue(Thread.interrupted(), "Expected thread interrupt status to be restored")
            } finally {
                Thread.interrupted()
            }

            assertEquals(false, interruptedDuringTerminate)
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(1))

            StandaloneDeviceManager(workingAdb).use { manager ->
                assertEquals(workingAdb.absolutePath, manager.adbExecutablePath)
            }

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(2))
        }
    }

    @Test
    fun `closing last standalone device manager terminates ddmlib without disconnecting global adb bridge`() {
        val workingAdb = File("working-sdk/platform-tools/adb")
        val bridge = mock<AndroidDebugBridge>()
        whenever(bridge.hasInitialDeviceList()).thenReturn(true)

        Mockito.mockStatic(AndroidDebugBridge::class.java).use { adbBridge ->
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(workingAdb.absolutePath, false) }
                .thenReturn(bridge)

            val first = StandaloneDeviceManager(workingAdb)
            val second = StandaloneDeviceManager(workingAdb)

            second.close()
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())

            first.close()
            first.close()
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(1))
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())
        }
    }

    @Test
    fun `readiness failure cleans up failed bridge instead of poisoning subsequent SDK`() {
        val failingAdb = File("failing-sdk/platform-tools/adb")
        val workingAdb = File("working-sdk/platform-tools/adb")
        val failingBridge = mock<AndroidDebugBridge>()
        val readyBridge = mock<AndroidDebugBridge>()
        whenever(failingBridge.hasInitialDeviceList()).thenThrow(IllegalStateException("ADB bridge failed"))
        whenever(readyBridge.hasInitialDeviceList()).thenReturn(true)

        Mockito.mockStatic(AndroidDebugBridge::class.java).use { adbBridge ->
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(failingAdb.absolutePath, false) }
                .thenReturn(failingBridge)
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(workingAdb.absolutePath, false) }
                .thenReturn(readyBridge)

            assertFailsWith<IllegalStateException> { StandaloneDeviceManager(failingAdb) }
            assertFalse(Thread.currentThread().isInterrupted)

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(1))

            StandaloneDeviceManager(workingAdb).use { manager ->
                assertEquals(workingAdb.absolutePath, manager.adbExecutablePath)
            }

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(2))
        }
    }

    @Test
    fun `interrupted wait on an already shared bridge does not terminate active bridge`() {
        val workingAdb = File("working-sdk/platform-tools/adb")
        val otherAdb = File("other-sdk/platform-tools/adb")
        var ready = true
        val sharedBridge = mock<AndroidDebugBridge>()
        whenever(sharedBridge.hasInitialDeviceList()).thenAnswer { ready }

        Mockito.mockStatic(AndroidDebugBridge::class.java).use { adbBridge ->
            adbBridge.`when`<AndroidDebugBridge?> { AndroidDebugBridge.createBridge(workingAdb.absolutePath, false) }
                .thenReturn(sharedBridge)

            StandaloneDeviceManager(workingAdb).use { first ->
                ready = false
                try {
                    Thread.currentThread().interrupt()
                    assertFailsWith<InterruptedException> { StandaloneDeviceManager(otherAdb) }
                    assertTrue(Thread.interrupted(), "Expected thread interrupt status to be restored")
                } finally {
                    Thread.interrupted()
                }

                adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
                adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.never())
                assertEquals(workingAdb.absolutePath, first.adbExecutablePath)
            }

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.disconnectBridge(any(), any()) }, Mockito.never())
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(1))
        }
    }

    @Test
    fun `deployArch resolves 32-bit and 64-bit primaryCpuAbi from dumpsys package when ddmlib clients are empty`() {
        val cases = listOf(
            "armeabi-v7a" to Deploy.Arch.ARCH_32_BIT,
            "armeabi" to Deploy.Arch.ARCH_32_BIT,
            "x86" to Deploy.Arch.ARCH_32_BIT,
            "arm64-v8a" to Deploy.Arch.ARCH_64_BIT,
            "x86_64" to Deploy.Arch.ARCH_64_BIT,
            "riscv64" to Deploy.Arch.ARCH_64_BIT,
        )

        cases.forEach { (primaryAbi, expectedArch) ->
            val packageName = "com.example.app"
            val device = mockDeviceWithPackageDump(
                packageName = packageName,
                dumpOutput = """
                    Packages:
                      Package [$packageName] (123456):
                        primaryCpuAbi=$primaryAbi
                        secondaryCpuAbi=null
                """.trimIndent(),
                abis = listOf("arm64-v8a", "armeabi-v7a"),
            )

            val actual = StandaloneDeviceManager.StandaloneDeviceOperations(device).deployArch(packageName)

            assertEquals(expectedArch, actual, "Unexpected arch for primaryCpuAbi=$primaryAbi")
        }
    }

    @Test
    fun `deployArch uses device primary ABI when installed package reports primaryCpuAbi=null`() {
        val packageName = "com.example.purejava"
        val dumpOutput = """
            Packages:
              Package [$packageName] (123456):
                primaryCpuAbi=null
                secondaryCpuAbi=null
        """.trimIndent()

        val device32 = mockDeviceWithPackageDump(
            packageName = packageName,
            dumpOutput = dumpOutput,
            abis = listOf("armeabi-v7a", "armeabi"),
        )
        assertEquals(
            Deploy.Arch.ARCH_32_BIT,
            StandaloneDeviceManager.StandaloneDeviceOperations(device32).deployArch(packageName),
        )

        val deviceX86 = mockDeviceWithPackageDump(
            packageName = packageName,
            dumpOutput = dumpOutput,
            abis = listOf("x86"),
        )
        assertEquals(
            Deploy.Arch.ARCH_32_BIT,
            StandaloneDeviceManager.StandaloneDeviceOperations(deviceX86).deployArch(packageName),
        )

        val device64 = mockDeviceWithPackageDump(
            packageName = packageName,
            dumpOutput = dumpOutput,
            abis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertEquals(
            Deploy.Arch.ARCH_64_BIT,
            StandaloneDeviceManager.StandaloneDeviceOperations(device64).deployArch(packageName),
        )

        val propertyFallbackDevice = mockDeviceWithPackageDump(
            packageName = packageName,
            dumpOutput = dumpOutput,
            abis = emptyList(),
            primaryAbiProperty = "armeabi-v7a",
        )
        assertEquals(
            Deploy.Arch.ARCH_32_BIT,
            StandaloneDeviceManager.StandaloneDeviceOperations(propertyFallbackDevice).deployArch(packageName),
        )
    }

    @Test
    fun `deployArch returns ARCH_UNKNOWN when package is missing, blank, or dumpsys fails`() {
        val missingPackageDevice = mockDeviceWithPackageDump(
            packageName = "com.example.missing",
            dumpOutput = "Unable to find package: com.example.missing",
            abis = listOf("arm64-v8a"),
        )
        assertEquals(
            Deploy.Arch.ARCH_UNKNOWN,
            StandaloneDeviceManager.StandaloneDeviceOperations(missingPackageDevice).deployArch("com.example.missing"),
        )

        val failingShellDevice = mock<IDevice>()
        whenever(failingShellDevice.supportsFeature(IDevice.Feature.REAL_PKG_NAME)).thenReturn(true)
        whenever(failingShellDevice.clients).thenReturn(emptyArray())
        whenever(failingShellDevice.abis).thenReturn(listOf("arm64-v8a"))
        doThrow(IOException("device offline")).`when`(failingShellDevice)
            .executeShellCommand(eq("dumpsys package com.example.app"), any(), eq(30L), eq(TimeUnit.SECONDS))
        assertEquals(
            Deploy.Arch.ARCH_UNKNOWN,
            StandaloneDeviceManager.StandaloneDeviceOperations(failingShellDevice).deployArch("com.example.app"),
        )

        val blankPackageDevice = mock<IDevice>()
        assertEquals(
            Deploy.Arch.ARCH_UNKNOWN,
            StandaloneDeviceManager.StandaloneDeviceOperations(blankPackageDevice).deployArch("   "),
        )
        verify(blankPackageDevice, never()).executeShellCommand(any(), any(), any(), any())
    }

    @Test
    fun `deployArch uses running ddmlib client fast path without running dumpsys when clients are populated`() {
        val packageName = "com.example.running"
        val device = mock<IDevice>()
        val client = mock<Client>()
        val clientData = mock<ClientData>()
        whenever(clientData.packageName).thenReturn(packageName)
        whenever(clientData.pid).thenReturn(4242)
        whenever(clientData.abi).thenReturn("32-bit (armeabi-v7a)")
        whenever(client.clientData).thenReturn(clientData)
        whenever(device.supportsFeature(IDevice.Feature.REAL_PKG_NAME)).thenReturn(true)
        whenever(device.clients).thenReturn(arrayOf(client))

        val actual = StandaloneDeviceManager.StandaloneDeviceOperations(device).deployArch(packageName)

        assertEquals(Deploy.Arch.ARCH_32_BIT, actual)
        verify(device, never()).executeShellCommand(any(), any(), any(), any())
    }

    private fun mockDeviceWithPackageDump(
        packageName: String,
        dumpOutput: String,
        abis: List<String>,
        primaryAbiProperty: String? = null,
    ): IDevice {
        val device = mock<IDevice>()
        whenever(device.supportsFeature(IDevice.Feature.REAL_PKG_NAME)).thenReturn(true)
        whenever(device.clients).thenReturn(emptyArray())
        whenever(device.abis).thenReturn(abis)
        whenever(device.getProperty("ro.product.cpu.abi")).thenReturn(primaryAbiProperty)
        doAnswer {
            val receiver = it.getArgument<IShellOutputReceiver>(1)
            val bytes = dumpOutput.toByteArray()
            receiver.addOutput(bytes, 0, bytes.size)
            receiver.flush()
            null
        }.`when`(device).executeShellCommand(eq("dumpsys package $packageName"), any(), eq(30L), eq(TimeUnit.SECONDS))
        return device
    }
}
