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
}
