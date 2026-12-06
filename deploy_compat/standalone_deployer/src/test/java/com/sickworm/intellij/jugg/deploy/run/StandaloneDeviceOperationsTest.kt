package com.sickworm.intellij.jugg.deploy.run

import com.android.ddmlib.AndroidDebugBridge
import com.android.ddmlib.IDevice
import com.android.ddmlib.IShellOutputReceiver
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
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

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.times(1))
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(2))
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

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.times(1))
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

            adbBridge.verify({ AndroidDebugBridge.disconnectBridge() }, Mockito.times(1))
            adbBridge.verify({ AndroidDebugBridge.terminate() }, Mockito.times(1))
        }
    }
}
