package com.sickworm.intellij.jugg.logger

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/** Converts process output into bounded Jugg file-log records. */
class LoggerPrintStream(private val logger: Logger) : PrintStream(
    NOOP_OUTPUT_STREAM,
    false,
    StandardCharsets.UTF_8,
) {
    private var lineBuffer = ByteArrayOutputStream()
    private val throttledMessages = LinkedHashMap<String, ThrottleState>()
    private var adbFailureActive = false

    @Synchronized
    override fun write(byteArray: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > byteArray.size - length) {
            throw IndexOutOfBoundsException("offset=$offset, length=$length, size=${byteArray.size}")
        }
        var segmentStart = offset
        val end = offset + length
        for (index in offset until end) {
            if (byteArray[index] == NEWLINE_BYTE) {
                if (index > segmentStart) {
                    lineBuffer.write(byteArray, segmentStart, index - segmentStart)
                }
                flushLine(trimCarriageReturn = true)
                segmentStart = index + 1
            }
        }
        if (segmentStart < end) {
            lineBuffer.write(byteArray, segmentStart, end - segmentStart)
        }
    }

    @Synchronized
    override fun write(value: Int) {
        val byte = value and 0xFF
        if (byte == NEWLINE_INT) {
            flushLine(trimCarriageReturn = true)
        } else {
            lineBuffer.write(byte)
        }
    }

    @Synchronized
    override fun flush() {
        flushLine(trimCarriageReturn = false)
    }

    @Synchronized
    override fun close() {
        flush()
    }

    private fun flushLine(trimCarriageReturn: Boolean) {
        if (lineBuffer.size() == 0) return
        val rawLine = lineBuffer.toString(StandardCharsets.UTF_8)
        if (lineBuffer.size() > MAX_RETAINED_LINE_BUFFER_BYTES) {
            lineBuffer = ByteArrayOutputStream()
        } else {
            lineBuffer.reset()
        }
        val message = if (trimCarriageReturn) rawLine.trimEnd('\r') else rawLine
        publish(message)
    }

    private fun publish(message: String) {
        if (message.isEmpty()) return
        val isAdbTrackingFailure = message.contains("DeviceMonitor") ||
            message.contains("Tracking request failed") || message.contains("connection reset")
        if (!isAdbTrackingFailure) {
            if (adbFailureActive) {
                logger.log(Level.INFO, "ADB connection recovered")
                adbFailureActive = false
            }
            logger.log(Level.INFO, message)
            return
        }
        adbFailureActive = true
        val now = System.nanoTime()
        val existing = throttledMessages[message]
        if (existing == null || now - existing.lastPublishedAtNanos >= ADB_THROTTLE_WINDOW_NANOS) {
            val count = existing?.suppressedCount ?: 0
            val suffix = if (count == 0) "" else " (suppressed $count repeats)"
            logger.log(Level.WARNING, message + suffix)
            throttledMessages.remove(message)
            throttledMessages[message] = ThrottleState(now)
            pruneThrottledMessages(now)
        } else {
            existing.suppressedCount++
        }
    }

    private fun pruneThrottledMessages(now: Long) {
        val iterator = throttledMessages.entries.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next().value
            val elapsed = now - state.lastPublishedAtNanos
            val overCapacity = throttledMessages.size > MAX_THROTTLED_MESSAGES
            val expiredWithoutRepeats = elapsed >= ADB_THROTTLE_WINDOW_NANOS && state.suppressedCount == 0
            val staleSuppressed = elapsed >= STALE_SUPPRESSED_WINDOW_NANOS
            if (overCapacity || expiredWithoutRepeats || staleSuppressed) {
                iterator.remove()
            } else if (elapsed < ADB_THROTTLE_WINDOW_NANOS) {
                // Entries are ordered by lastPublishedAtNanos ascending, so later entries are not expired.
                break
            }
        }
    }

    private class ThrottleState(
        val lastPublishedAtNanos: Long,
        var suppressedCount: Int = 0,
    )

    companion object {
        private const val NEWLINE_INT = '\n'.code
        private const val NEWLINE_BYTE = '\n'.code.toByte()
        private const val MAX_RETAINED_LINE_BUFFER_BYTES = 64 * 1024
        private const val MAX_THROTTLED_MESSAGES = 256
        private val ADB_THROTTLE_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(5)
        private val STALE_SUPPRESSED_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(60)
        private val NOOP_OUTPUT_STREAM = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(byteArray: ByteArray, offset: Int, length: Int) = Unit
        }
    }
}
