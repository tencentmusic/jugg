package com.sickworm.intellij.jugg.project.change

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.kotlin.mock
import java.io.IOException

class IdeaFileChangeMonitorTest {

    private val logger = mock<Logger>()

    @Test
    fun `flushPendingVfsUpdates prefers flushPendingUpdatesOrNotify when available`() {
        val fs = NotifyAndPlainManagingFs()

        flushPendingVfsUpdates(fs, logger)

        assertEquals(1, fs.notifyCalls)
        assertEquals(0, fs.plainCalls)
    }

    @Test
    fun `flushPendingVfsUpdates falls back to flushPendingUpdates`() {
        val fs = PlainOnlyManagingFs()

        flushPendingVfsUpdates(fs, logger)

        assertEquals(1, fs.plainCalls)
    }

    @Test
    fun `flushPendingVfsUpdates is a no-op on older ManagingFS implementations`() {
        val legacyFs = Any()

        flushPendingVfsUpdates(legacyFs, logger)
    }

    @Test
    fun `flushPendingVfsUpdates contains io failures locally and rethrows cancellation`() {
        val ioFailingFs = IoFailingManagingFs()

        flushPendingVfsUpdates(ioFailingFs, logger)
        assertEquals(1, ioFailingFs.calls)

        val canceledFs = CanceledManagingFs()

        try {
            flushPendingVfsUpdates(canceledFs, logger)
            fail("Expected ProcessCanceledException to be rethrown")
        } catch (_: ProcessCanceledException) {
            assertTrue(true)
        }
    }

    class NotifyAndPlainManagingFs {
        var notifyCalls = 0
        var plainCalls = 0

        @Suppress("unused")
        fun flushPendingUpdatesOrNotify() {
            notifyCalls++
        }

        @Suppress("unused")
        fun flushPendingUpdates() {
            plainCalls++
        }
    }

    class PlainOnlyManagingFs {
        var plainCalls = 0

        @Suppress("unused")
        fun flushPendingUpdates() {
            plainCalls++
        }
    }

    class IoFailingManagingFs {
        var calls = 0

        @Suppress("unused")
        fun flushPendingUpdates() {
            calls++
            throw IOException("disk full")
        }
    }

    class CanceledManagingFs {
        @Suppress("unused")
        fun flushPendingUpdatesOrNotify() {
            throw ProcessCanceledException()
        }
    }
}
