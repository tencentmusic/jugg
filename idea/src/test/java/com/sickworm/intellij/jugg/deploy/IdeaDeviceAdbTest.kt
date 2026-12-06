package com.sickworm.intellij.jugg.deploy

import com.android.ddmlib.Client
import com.android.ddmlib.ClientData
import com.android.ddmlib.IDevice as StudioDevice
import com.android.ddmlib.IShellOutputReceiver
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.deploy.IdeaDeviceAdb.Companion.splitIgnoringQuotes
import com.sickworm.intellij.jugg.deploy.api.IRuntimeDevice
import com.sickworm.intellij.jugg.deploy.run.utils.AdbTransientOffline
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdeaDeviceAdbTest {

    @Test
    fun `adb command rejected device offline is transient offline`() {
        val exception = IOException("com.android.ddmlib.AdbCommandRejectedException: device offline")

        assertTrue(AdbTransientOffline.isOffline(exception))
    }

    @Test
    fun `adb cli device offline output is transient offline`() {
        assertTrue(AdbTransientOffline.isOfflineMessage("adb: device offline"))
    }

    @Test
    fun `deployer invalid tag zero is transient offline`() {
        val reason = "com.android.tools.idea.protobuf.InvalidProtocolBufferException: Protocol message contained an invalid tag (zero)."

        assertTrue(AdbTransientOffline.isOfflineMessage(reason))
    }

    @Test
    fun `overlay mismatch is not transient offline`() {
        val reason = "The target app on the device is in a state unknown to Studio"

        assertFalse(AdbTransientOffline.isOfflineMessage(reason))
    }

    @Test
    fun `wait until ready succeeds after probe recovers`() {
        var probeCount = 0

        val result = AdbTransientOffline.waitUntilReady(maxWaitMillis = 10, pollIntervalMillis = 1) {
            probeCount++
            probeCount == 2
        }

        assertTrue(result)
    }

    @Test
    fun `wait until ready fails when probe never recovers`() {
        val result = AdbTransientOffline.waitUntilReady(maxWaitMillis = 0, pollIntervalMillis = 1) {
            false
        }

        assertFalse(result)
    }

    @Test
    fun `operation interrupted is expected streaming stop`() {
        val exception = IOException("Operation interrupted", InterruptedException())

        assertTrue(isExpectedStreamingStop(exception) { false })
    }

    @Test
    fun `interrupted io is expected streaming stop`() {
        val exception = InterruptedIOException("interrupted")

        assertTrue(isExpectedStreamingStop(exception) { false })
    }

    @Test
    fun `canceled streaming exception is expected stop`() {
        val exception = IOException("receiver closed")

        assertTrue(isExpectedStreamingStop(exception) { true })
    }

    @Test
    fun `regular streaming exception remains unexpected`() {
        val exception = IOException("device offline")

        assertFalse(isExpectedStreamingStop(exception) { false })
    }

    @Test
    fun `adb cli fallback times out instead of blocking forever`() {
        val adbScript = Files.createTempFile("jugg-fake-adb", ".sh").toFile()
        adbScript.writeText("#!/bin/sh\nsleep 5\n")
        adbScript.setExecutable(true)

        assertFailsWith<IOException> {
            AdbCliShellExecutor.exec(
                adbBin = adbScript.absolutePath,
                serial = "emulator-5554",
                cmd = "am force-stop com.example.myapplication",
                timeoutMillis = 10,
            )
        }
    }

    @Test
    fun `getPids returns all matching multiprocess ddmlib client pids without running pidof`() {
        val mainClient = mockClient(packageName = "com.example.app", processName = "com.example.app", pid = 101)
        val remoteClient = mockClient(packageName = "com.example.app", processName = "com.example.app:remote", pid = 102)
        val otherClient = mockClient(packageName = "com.other.app", processName = "com.other.app", pid = 203)
        val rawDevice = mock<StudioDevice>()
        whenever(rawDevice.serialNumber).thenReturn("emulator-5554")
        whenever(rawDevice.supportsFeature(StudioDevice.Feature.REAL_PKG_NAME)).thenReturn(true)
        whenever(rawDevice.clients).thenReturn(arrayOf(mainClient, remoteClient, otherClient))
        doAnswer { invocation ->
            val cmd = invocation.getArgument<String>(0)
            val receiver = invocation.getArgument<IShellOutputReceiver>(1)
            if (cmd == "pidof com.example.app") {
                val bytes = "101\n".toByteArray()
                receiver.addOutput(bytes, 0, bytes.size)
                receiver.flush()
            }
            null
        }.whenever(rawDevice).executeShellCommand(
            any<String>(),
            any<IShellOutputReceiver>(),
            any<Long>(),
            any<TimeUnit>(),
            anyOrNull<InputStream>(),
        )

        val adb = createIdeaDeviceAdb(rawDevice)

        assertEquals(listOf(101, 102), adb.getPids("com.example.app"))
        verify(rawDevice, never()).executeShellCommand(
            any<String>(),
            any<IShellOutputReceiver>(),
            any<Long>(),
            any<TimeUnit>(),
            anyOrNull<InputStream>(),
        )
    }

    @Test
    fun `getPids throws IllegalStateException when device does not support REAL_PKG_NAME`() {
        val rawDevice = mock<StudioDevice>()
        whenever(rawDevice.serialNumber).thenReturn("legacy-device")
        whenever(rawDevice.supportsFeature(StudioDevice.Feature.REAL_PKG_NAME)).thenReturn(false)

        val adb = createIdeaDeviceAdb(rawDevice)

        assertFailsWith<IllegalStateException> {
            adb.getPids("com.example.app")
        }
        verify(rawDevice, never()).executeShellCommand(
            any<String>(),
            any<IShellOutputReceiver>(),
            any<Long>(),
            any<TimeUnit>(),
            anyOrNull<InputStream>(),
        )
    }

    @Test
    fun `splitIgnoringQuotes keeps single-quoted script intact after escaped single quote`() {
        assertEquals(
            listOf("run-as", "com.example.myapplication", "mkdir abc && ls abc"),
            """run-as com.example.myapplication "mkdir abc && ls abc"""".splitIgnoringQuotes(),
        )
        assertEquals(
            listOf("sh", "-c", "'echo '\\''hello world'\\'''"),
            "sh -c 'echo '\\''hello world'\\'''".splitIgnoringQuotes(),
        )
    }

    @Test
    fun `splitIgnoringQuotes resets escape state after non-quote character`() {
        assertEquals(
            listOf("cmd", "\\a", "b c"),
            """cmd \a "b c"""".splitIgnoringQuotes(),
        )
    }

    @Test
    fun `splitIgnoringQuotes handles double backslash and escaped quotes`() {
        assertEquals(
            listOf("cmd", "\"\\\\\"", "b c"),
            """cmd "\\" "b c"""".splitIgnoringQuotes(),
        )
        assertEquals(
            listOf("cmd", """hello \"world\" end"""),
            """cmd "hello \"world\" end"""".splitIgnoringQuotes(),
        )
    }

    @Test
    fun `execAdbShellCmdStreaming preserves multi-byte utf-8 characters split across chunks`() {
        val line1 = "中文测试😀第一行"
        val line2 = "🚀第二行\t内容"
        val line3 = "最后一行🎉无换行"
        val fullBytes = "$line1\r\n$line2\r\n$line3".toByteArray(Charsets.UTF_8)

        val rawDevice = mock<StudioDevice>()
        doAnswer { invocation ->
            val receiver = invocation.getArgument<IShellOutputReceiver>(1)
            // Deliver small odd-sized slices with non-zero offsets to split 3-byte CJK, 4-byte emoji, and CRLF across chunks.
            var pos = 0
            val chunkSizes = intArrayOf(2, 3, 2, 1, 4, 2, 5, 1, 3, 2)
            var step = 0
            while (pos < fullBytes.size) {
                val len = minOf(chunkSizes[step % chunkSizes.size], fullBytes.size - pos)
                val padded = ByteArray(len + 4)
                System.arraycopy(fullBytes, pos, padded, 2, len)
                receiver.addOutput(padded, 2, len)
                pos += len
                step++
            }
            receiver.flush()
            null
        }.whenever(rawDevice).executeShellCommand(
            any<String>(),
            any<IShellOutputReceiver>(),
            any<Long>(),
            any<TimeUnit>(),
        )

        val adb = createIdeaDeviceAdb(rawDevice)
        val lines = mutableListOf<String>()
        val exitCode = adb.execAdbShellCmdStreaming(
            cmd = "echo utf8",
            lineConsumer = { lines.add(it) },
            cancelSignal = { false },
        )

        assertEquals(0, exitCode)
        assertEquals(listOf(line1, line2, line3), lines)
        assertTrue(lines.none { it.contains('\uFFFD') })
    }

    private fun createIdeaDeviceAdb(rawDevice: StudioDevice): IdeaDeviceAdb {
        val juggDevice = mock<IRuntimeDevice>()
        whenever(juggDevice.runtimeDevice).thenReturn(rawDevice)
        return IdeaDeviceAdb(juggDevice, mock<Logger>())
    }

    private fun mockClient(packageName: String, processName: String, pid: Int): Client {
        val clientData = mock<ClientData>()
        whenever(clientData.packageName).thenReturn(packageName)
        whenever(clientData.clientDescription).thenReturn(processName)
        whenever(clientData.pid).thenReturn(pid)
        val client = mock<Client>()
        whenever(client.clientData).thenReturn(clientData)
        return client
    }
}
