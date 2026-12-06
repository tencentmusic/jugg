package com.sickworm.intellij.jugg.logger

import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoggerPrintStreamTest {

    @Test
    fun `preserves multi-byte UTF-8 characters split across byte array writes`() {
        val records = mutableListOf<LogRecord>()
        val stream = LoggerPrintStream(recordingLogger(records))
        val text = "中文路径/测试🚀完成"
        val bytes = "$text\r\n".toByteArray(StandardCharsets.UTF_8)

        // Split mid-codepoint inside both the first 3-byte CJK character and the 4-byte emoji.
        stream.write(bytes, 0, 2)
        stream.write(bytes, 2, 19)
        stream.write(bytes, 21, bytes.size - 21)

        assertEquals(listOf(text), records.map { it.message })
        assertEquals(listOf(Level.INFO), records.map { it.level })
    }

    @Test
    fun `preserves multi-byte UTF-8 characters written byte by byte`() {
        val records = mutableListOf<LogRecord>()
        val stream = LoggerPrintStream(recordingLogger(records))
        val firstLine = "中文日志🔥"
        val secondLine = "尾部刷新✅"

        for (byte in "$firstLine\n".toByteArray(StandardCharsets.UTF_8)) {
            stream.write(byte.toInt() and 0xFF)
        }
        for (byte in secondLine.toByteArray(StandardCharsets.UTF_8)) {
            stream.write(byte.toInt())
        }
        stream.flush()

        assertEquals(listOf(firstLine, secondLine), records.map { it.message })
    }

    @Test
    fun `handles concurrent writes flushes and println calls without exceptions or corrupted lines`() {
        val records = Collections.synchronizedList(mutableListOf<LogRecord>())
        val stream = LoggerPrintStream(recordingLogger(records))
        val workerCount = 8
        val linesPerWorker = 300
        val startGate = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<Throwable>()
        val expectedLines = mutableSetOf<String>()

        val threads = (0 until workerCount).map { worker ->
            val lines = (0 until linesPerWorker).map { index -> "worker-$worker-line-$index-中文" }
            expectedLines.addAll(lines)
            Thread({
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    lines.forEachIndexed { index, line ->
                        when ((worker + index) % 3) {
                            0 -> {
                                val bytes = "$line\n".toByteArray(StandardCharsets.UTF_8)
                                stream.write(bytes, 0, bytes.size)
                            }
                            1 -> {
                                stream.println(line)
                            }
                            else -> {
                                val bytes = "$line\n".toByteArray(StandardCharsets.UTF_8)
                                stream.write(bytes, 0, bytes.size)
                                stream.flush()
                            }
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }, "logger-print-stream-worker-$worker")
        }

        threads.forEach { it.start() }
        startGate.countDown()
        threads.forEach { it.join(15_000) }
        stream.flush()

        assertTrue(threads.none { it.isAlive }, "Worker threads did not finish in time")
        assertTrue(errors.isEmpty(), "Unexpected concurrent write exceptions: $errors")

        val actualMessages = synchronized(records) { records.map { it.message } }
        assertEquals(expectedLines.size, actualMessages.size, "Expected every line to be published once without loss or splitting")
        assertEquals(expectedLines, actualMessages.toSet())
    }

    @Test
    fun `bounds throttled ADB failure tracking for distinct messages`() {
        val records = mutableListOf<LogRecord>()
        val stream = LoggerPrintStream(recordingLogger(records))
        val firstMessage = "DeviceMonitor error #0"
        val lastMessage = "DeviceMonitor error #1000"

        stream.println(firstMessage)
        // Immediate duplicate should be suppressed while key #0 is retained.
        stream.println(firstMessage)
        assertEquals(1, records.count { it.message == firstMessage })

        for (index in 1..1000) {
            stream.println("DeviceMonitor error #$index")
        }

        // After 1000 distinct throttled keys, key #0 must have been evicted from both timestamp and suppression tracking.
        stream.println(firstMessage)
        val firstMessageRecords = records.filter { it.message.startsWith(firstMessage) }
        assertEquals(
            listOf(firstMessage, firstMessage),
            firstMessageRecords.map { it.message },
            "Evicted throttled key should publish cleanly without retaining unbounded suppression state",
        )

        // Most recent key must still be actively throttled within the window.
        val countBeforeDuplicate = records.size
        stream.println(lastMessage)
        assertEquals(countBeforeDuplicate, records.size, "Recent throttled key should still be suppressed")
    }

    @Test
    fun `logs ADB recovery when normal output follows tracking failure`() {
        val records = mutableListOf<LogRecord>()
        val stream = LoggerPrintStream(recordingLogger(records))

        stream.println("DeviceMonitor: Tracking request failed")
        stream.println("daemon ready")

        assertEquals(
            listOf(
                Level.WARNING to "DeviceMonitor: Tracking request failed",
                Level.INFO to "ADB connection recovered",
                Level.INFO to "daemon ready",
            ),
            records.map { it.level to it.message },
        )
    }

    private fun recordingLogger(records: MutableList<LogRecord>): Logger {
        return Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            level = Level.ALL
            addHandler(object : Handler() {
                override fun publish(record: LogRecord?) {
                    if (record != null) {
                        records.add(record)
                    }
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
    }
}
