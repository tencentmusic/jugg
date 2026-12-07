package com.sickworm.intellij.jugg.cmdline.standalone

import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DaemonIdleTimerTest {

    @Test
    fun `external request refreshes idle deadline`() {
        val activity = StandaloneDaemonActivity()
        val timer = DaemonIdleTimer(activity, idleTimeoutMillis = 100, recheckMillis = 10) {}

        timer.recordExternalActivity(nowMillis = 50)

        assertFalse(timer.shouldExit(nowMillis = 149))
        assertTrue(timer.shouldExit(nowMillis = 150))
        timer.close()
    }

    @Test
    fun `active work postpones exit until next idle check`() {
        val activity = StandaloneDaemonActivity()
        val timer = DaemonIdleTimer(activity, idleTimeoutMillis = 100, recheckMillis = 10) {}
        timer.recordExternalActivity(nowMillis = 0)
        activity.beginJob()

        assertFalse(timer.shouldExit(nowMillis = 100))

        activity.endJob()
        assertTrue(timer.shouldExit(nowMillis = 110))
        timer.close()
    }

    @Test
    fun `project writes and update downloads also postpone exit`() {
        val activity = StandaloneDaemonActivity()
        val timer = DaemonIdleTimer(activity, idleTimeoutMillis = 100, recheckMillis = 10) {}
        timer.recordExternalActivity(nowMillis = 0)
        activity.beginProjectWrite()
        activity.beginUpdateDownload()

        assertFalse(timer.shouldExit(nowMillis = 100))

        activity.endProjectWrite()
        activity.endUpdateDownload()
        assertTrue(timer.shouldExit(nowMillis = 110))
        timer.close()
    }

    @Test
    fun `closing timer from idle callback does not self-interrupt callback thread`() {
        val activity = StandaloneDaemonActivity()
        val callbackFinished = CountDownLatch(1)
        val interruptedAfterClose = AtomicBoolean(true)
        val sleepInterrupted = AtomicBoolean(false)
        val invocations = AtomicInteger(0)
        lateinit var timer: DaemonIdleTimer
        timer = DaemonIdleTimer(activity, idleTimeoutMillis = 20, recheckMillis = 10) {
            invocations.incrementAndGet()
            timer.close()
            interruptedAfterClose.set(Thread.currentThread().isInterrupted)
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                sleepInterrupted.set(true)
            } finally {
                callbackFinished.countDown()
            }
        }

        try {
            timer.start()
            assertTrue(callbackFinished.await(2, TimeUnit.SECONDS))
            assertFalse(interruptedAfterClose.get(), "timer.close() on the idle callback thread must not self-interrupt")
            assertFalse(sleepInterrupted.get(), "interruptible shutdown cleanup after timer.close() must not be interrupted")
            Thread.sleep(50)
            assertEquals(1, invocations.get())
        } finally {
            timer.close()
        }
    }

    @Test
    fun `external close stops scheduled idle checks`() {
        val activity = StandaloneDaemonActivity()
        val invocations = AtomicInteger(0)
        val timer = DaemonIdleTimer(activity, idleTimeoutMillis = 20, recheckMillis = 50) {
            invocations.incrementAndGet()
        }

        timer.start()
        timer.close()
        Thread.sleep(100)

        assertEquals(0, invocations.get())
    }

    @Test
    fun `idle timeout and recheck resolution honors property over env and validates positive values`() {
        assertEquals(4 * 60 * 60 * 1000L, resolveIdleTimeoutMillis(propertyValue = null, envValue = null))
        assertEquals(3_000L, resolveIdleTimeoutMillis(propertyValue = "3000", envValue = "9000"))
        assertEquals(9_000L, resolveIdleTimeoutMillis(propertyValue = "", envValue = "9000"))
        assertEquals(750L, resolveIdleRecheckMillis(idleTimeoutMillis = 3_000L, propertyValue = null, envValue = null))
        assertEquals(60_000L, resolveIdleRecheckMillis(idleTimeoutMillis = 4 * 60 * 60 * 1000L, propertyValue = null, envValue = null))
        assertEquals(60_000L, resolveIdleRecheckMillis(idleTimeoutMillis = 300_000L, propertyValue = null, envValue = null))
        assertEquals(1L, resolveIdleRecheckMillis(idleTimeoutMillis = 3L, propertyValue = null, envValue = null))
        assertEquals(1L, resolveIdleRecheckMillis(idleTimeoutMillis = 1L, propertyValue = null, envValue = null))
        assertEquals(250L, resolveIdleRecheckMillis(idleTimeoutMillis = 3_000L, propertyValue = "250", envValue = "500"))
        assertEquals(500L, resolveIdleRecheckMillis(idleTimeoutMillis = 3_000L, propertyValue = null, envValue = "500"))
        assertFailsWith<IllegalArgumentException> { resolveIdleTimeoutMillis(propertyValue = "0", envValue = null) }
        assertFailsWith<IllegalArgumentException> { resolveIdleTimeoutMillis(propertyValue = null, envValue = "-10") }
        assertFailsWith<IllegalArgumentException> { resolveIdleRecheckMillis(idleTimeoutMillis = 3_000L, propertyValue = "abc", envValue = null) }
    }
}
