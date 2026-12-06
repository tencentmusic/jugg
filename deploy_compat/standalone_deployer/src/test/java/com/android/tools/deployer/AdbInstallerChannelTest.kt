package com.android.tools.deployer

import com.android.ddmlib.IDevice
import com.android.ddmlib.SimpleConnectedSocket
import com.android.tools.deploy.proto.Deploy
import com.android.tools.deployer.common.AdbClient
import com.android.tools.deployer.common.DeployMetric
import com.android.utils.NullLogger
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdbInstallerChannelTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `writeRequest closes channel when socket write times out`() {
        val socket = FakeSimpleConnectedSocket(writeByteLimits = intArrayOf(4, 0))
        val channel = AdbInstallerChannel(socket, NullLogger())

        assertFailsWith<TimeoutException> {
            channel.writeRequest(createRequest(1000L), 5_000L)
        }

        assertTrue(channel.isClosed)
        assertFalse(socket.isOpen)
        assertTrue(socket.writtenBytes().isNotEmpty())
    }

    @Test
    fun `writeRequest closes channel when write deadline has already expired`() {
        val socket = FakeSimpleConnectedSocket()
        val channel = AdbInstallerChannel(socket, NullLogger())

        assertFailsWith<TimeoutException> {
            channel.writeRequest(createRequest(1000L), 0L)
        }

        assertTrue(channel.isClosed)
        assertFalse(socket.isOpen)
    }

    @Test
    fun `sendInstallerRequest resets cached daemon channel on write timeout so next call opens fresh socket`() {
        val serial = "serial-write-timeout"
        val timedOutSocket = FakeSimpleConnectedSocket(writeByteLimits = intArrayOf(4, 0))
        val healthySocket = FakeSimpleConnectedSocket(
            readChunks = listOf(frameResponse(createOkResponse(1001L))),
        )
        val device = mockDevice(serial, listOf(timedOutSocket, healthySocket))
        val logger = NullLogger()
        val adbClient = AdbClient(device, logger)
        val installer = AdbInstaller(
            createInstallersFolder().absolutePath,
            adbClient,
            mutableListOf<DeployMetric>(),
            logger,
            AdbInstaller.Mode.DAEMON,
        )

        try {
            Mockito.mockStatic(AdbInstallerChannelManager::class.java, Mockito.CALLS_REAL_METHODS).use { manager ->
                val timeoutError = assertFailsWith<IOException> {
                    installer.sendInstallerRequest(createRequest(1000L), 5_000L)
                }
                assertTrue(timeoutError.message.orEmpty().contains("timed out"))
                assertFalse(timedOutSocket.isOpen)
                manager.verify { AdbInstallerChannelManager.reset(adbClient, logger) }
            }

            val writeCallsBeforeRetry = timedOutSocket.writeCalls
            val retryResponse = installer.sendInstallerRequest(createRequest(1001L), 5_000L)

            assertEquals(Deploy.InstallerResponse.Status.OK, retryResponse.status)
            assertEquals(1001L, retryResponse.id)
            assertEquals(writeCallsBeforeRetry, timedOutSocket.writeCalls)
            assertTrue(healthySocket.writtenBytes().copyOfRange(0, MAGIC_NUMBER.size).contentEquals(MAGIC_NUMBER))
            Mockito.verify(device, Mockito.times(2)).rawExec2(any(), any())
        } finally {
            AdbInstallerChannelManager.reset(adbClient, logger)
        }
    }

    @Test
    fun `readResponse closes channel and returns null on mid-payload EOF instead of throwing IllegalStateException`() {
        val truncatedPayload = byteArrayOf(0x08, 0x01, 0x12, 0x7f)
        val socket = FakeSimpleConnectedSocket(
            readChunks = listOf(
                MAGIC_NUMBER,
                intLittleEndian(16),
                truncatedPayload,
            ),
        )
        val channel = AdbInstallerChannel(socket, NullLogger())

        val response = channel.readResponse(5_000L)

        assertNull(response)
        assertTrue(channel.isClosed)
        assertFalse(socket.isOpen)
    }

    @Test
    fun `readResponse closes channel and returns null on mid-size-header EOF`() {
        val socket = FakeSimpleConnectedSocket(
            readChunks = listOf(
                MAGIC_NUMBER,
                byteArrayOf(0x00, 0x00),
            ),
        )
        val channel = AdbInstallerChannel(socket, NullLogger())

        val response = channel.readResponse(5_000L)

        assertNull(response)
        assertTrue(channel.isClosed)
        assertFalse(socket.isOpen)
    }

    @Test
    fun `sendInstallerRequest resets channel and retries cleanly after mid-payload EOF`() {
        val serial = "serial-mid-payload-eof"
        val eofSocket = FakeSimpleConnectedSocket(
            readChunks = listOf(
                MAGIC_NUMBER,
                intLittleEndian(16),
                byteArrayOf(0x08, 0x01, 0x12, 0x7f),
            ),
        )
        val healthySocket = FakeSimpleConnectedSocket(
            readChunks = listOf(frameResponse(createOkResponse(1000L))),
        )
        val device = mockDevice(serial, listOf(eofSocket, healthySocket))
        val logger = NullLogger()
        val adbClient = AdbClient(device, logger)
        val installer = AdbInstaller(
            createInstallersFolder().absolutePath,
            adbClient,
            mutableListOf<DeployMetric>(),
            logger,
            AdbInstaller.Mode.DAEMON,
        )

        try {
            val response = installer.sendInstallerRequest(createRequest(1000L), 5_000L)

            assertEquals(Deploy.InstallerResponse.Status.OK, response.status)
            assertEquals(1000L, response.id)
            assertFalse(eofSocket.isOpen)
            assertTrue(healthySocket.isOpen)
            Mockito.verify(device, Mockito.times(2)).rawExec2(any(), any())
            Mockito.verify(device, Mockito.times(1)).pushFile(any(), any())
        } finally {
            AdbInstallerChannelManager.reset(adbClient, logger)
        }
    }

    @Test
    fun `readResponse succeeds on chunked payload when stream ends right after final byte`() {
        val expected = createOkResponse(1000L)
        val framed = frameResponse(expected)
        val chunks = framed.toList().chunked(3) { it.toByteArray() }
        val socket = FakeSimpleConnectedSocket(readChunks = chunks)
        val channel = AdbInstallerChannel(socket, NullLogger())

        val response = channel.readResponse(5_000L)

        assertNotNull(response)
        assertEquals(Deploy.InstallerResponse.Status.OK, response.status)
        assertEquals(1000L, response.id)
        assertFalse(channel.isClosed)
        assertTrue(socket.isOpen)
    }

    private fun createInstallersFolder(): File {
        val root = temporaryFolder.newFolder()
        val abiDir = File(root, "arm64-v8a").apply { mkdirs() }
        File(abiDir, AdbInstaller.INSTALLER_BINARY_NAME).writeBytes(byteArrayOf(1, 2, 3, 4))
        return root
    }

    private fun mockDevice(serial: String, sockets: List<SimpleConnectedSocket>): IDevice {
        val device = mock<IDevice>()
        whenever(device.serialNumber).thenReturn(serial)
        whenever(device.name).thenReturn("TestDevice-$serial")
        whenever(device.abis).thenReturn(listOf("arm64-v8a"))
        var nextSocketIndex = 0
        whenever(device.rawExec2(any(), any())).thenAnswer {
            val index = nextSocketIndex
            if (index >= sockets.size) {
                throw AssertionError("Unexpected rawExec2 call #${index + 1}")
            }
            nextSocketIndex++
            sockets[index]
        }
        return device
    }

    private fun createRequest(id: Long): Deploy.InstallerRequest {
        return Deploy.InstallerRequest.newBuilder()
            .setCommandName("dump")
            .setId(id)
            .setVersion(Version.hash())
            .build()
    }

    private fun createOkResponse(id: Long): Deploy.InstallerResponse {
        return Deploy.InstallerResponse.newBuilder()
            .setId(id)
            .setStatus(Deploy.InstallerResponse.Status.OK)
            .build()
    }

    private fun frameResponse(response: Deploy.InstallerResponse): ByteArray {
        val payload = response.toByteArray()
        return ByteBuffer.allocate(MAGIC_NUMBER.size + 4 + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC_NUMBER)
            .putInt(payload.size)
            .put(payload)
            .array()
    }

    private fun intLittleEndian(value: Int): ByteArray {
        return ByteBuffer.allocate(4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(value)
            .array()
    }

    private class FakeSimpleConnectedSocket(
        readChunks: List<ByteArray> = emptyList(),
        private val writeByteLimits: IntArray? = null,
    ) : SimpleConnectedSocket {
        private val chunks = ArrayDeque(readChunks)
        private var currentChunk: ByteArray? = null
        private var currentOffset = 0
        private val written = ByteArrayOutputStream()
        private var open = true

        var writeCalls: Int = 0
            private set

        override fun read(dst: ByteBuffer, timeoutMs: Long): Int {
            if (!open) {
                throw IOException("Socket closed")
            }
            while (currentChunk == null || currentOffset >= currentChunk!!.size) {
                if (chunks.isEmpty()) {
                    return -1
                }
                currentChunk = chunks.removeFirst()
                currentOffset = 0
            }
            val chunk = currentChunk!!
            val toCopy = minOf(dst.remaining(), chunk.size - currentOffset)
            dst.put(chunk, currentOffset, toCopy)
            currentOffset += toCopy
            return toCopy
        }

        override fun write(src: ByteBuffer, timeoutMs: Long): Int {
            if (!open) {
                throw IOException("Socket closed")
            }
            val callIndex = writeCalls++
            val limit = writeByteLimits?.getOrElse(callIndex) { Int.MAX_VALUE } ?: Int.MAX_VALUE
            val toWrite = minOf(src.remaining(), limit)
            if (toWrite == 0) {
                return 0
            }
            val bytes = ByteArray(toWrite)
            src.get(bytes)
            written.write(bytes)
            return toWrite
        }

        override fun isOpen(): Boolean = open

        override fun close() {
            open = false
        }

        fun writtenBytes(): ByteArray = written.toByteArray()
    }

    private companion object {
        val MAGIC_NUMBER = byteArrayOf(-84, -91, -84, -91, -84, -91, -84, -91)
    }
}
