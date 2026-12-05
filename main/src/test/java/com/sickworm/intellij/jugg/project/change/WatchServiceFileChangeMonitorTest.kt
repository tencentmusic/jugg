package com.sickworm.intellij.jugg.project.change

import com.intellij.openapi.diagnostic.Logger
import org.apache.log4j.Level
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WatchServiceFileChangeMonitorTest {

    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `watch service should report create rename and delete`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val changedPaths = CopyOnWriteArraySet<String>()
        val deletedPaths = CopyOnWriteArraySet<String>()
        val monitor = WatchServiceFileChangeMonitor(root, Logger.getInstance("WatchServiceFileChangeMonitorTest"), 50L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                changedPaths += changedFiles.map { it.canonicalPath }
                deletedPaths += deletedFiles.map { it.canonicalPath }
            }
        })

        try {
            val original = File(sourceDir, "Original.kt")
            original.writeText("class Original")
            assertTrue(await(3_000) { original.canonicalPath in changedPaths })

            val renamed = File(sourceDir, "Renamed.kt")
            assertTrue(original.renameTo(renamed))
            assertTrue(await(3_000) {
                renamed.canonicalPath in changedPaths && original.canonicalPath in deletedPaths
            })

            assertTrue(renamed.delete())
            assertTrue(await(3_000) { renamed.canonicalPath in deletedPaths })
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `watch service should ignore generated directories`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val buildDir = File(root, "app/build/generated").apply { mkdirs() }
        val changedPaths = CopyOnWriteArraySet<String>()
        val monitor = WatchServiceFileChangeMonitor(root, Logger.getInstance("WatchServiceFileChangeMonitorTest"), 50L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                changedPaths += changedFiles.map { it.canonicalPath }
            }
        })

        try {
            val generated = File(buildDir, "Generated.kt")
            val source = File(sourceDir, "Source.kt")
            generated.writeText("class Generated")
            source.writeText("class Source")

            assertTrue(await(3_000) { source.canonicalPath in changedPaths })
            Thread.sleep(100L)
            assertFalse(generated.canonicalPath in changedPaths)
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `watch service should report files created inside newly created subdirectories`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val changedPaths = CopyOnWriteArraySet<String>()
        val monitor = WatchServiceFileChangeMonitor(root, Logger.getInstance("WatchServiceFileChangeMonitorTest"), 50L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                changedPaths += changedFiles.map { it.canonicalPath }
            }
        })

        try {
            val ignoredFile = File(sourceDir, "newpkg/build/Ignored.kt")
            assertTrue(ignoredFile.parentFile.mkdirs())
            ignoredFile.writeText("class Ignored")

            val nestedFile = File(sourceDir, "newpkg/subpkg/NewClass.kt")
            assertTrue(nestedFile.parentFile.mkdirs())
            nestedFile.writeText("class NewClass")

            val nestedReported = await(3_000) { nestedFile.canonicalPath in changedPaths }
            assertTrue(
                "Expected newly created nested file to be reported, got $changedPaths",
                nestedReported,
            )
            assertFalse(ignoredFile.canonicalPath in changedPaths)

            val followUpFile = File(sourceDir, "newpkg/subpkg/FollowUp.kt")
            followUpFile.writeText("class FollowUp")
            val followUpReported = await(3_000) { followUpFile.canonicalPath in changedPaths }
            assertTrue(
                "Expected follow-up file in newly watched subdirectory to be reported, got $changedPaths",
                followUpReported,
            )
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `watch service should keep watching parent directory when new subdirectory cannot be read`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val changedPaths = CopyOnWriteArraySet<String>()
        val logger = RecordingLogger()
        val monitor = WatchServiceFileChangeMonitor(root, logger, 50L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                changedPaths += changedFiles.map { it.canonicalPath }
            }
        })

        val unreadableDir = File(sourceDir, "unreadable_dir")
        try {
            val permissionsRevoked = try {
                Files.createDirectory(
                    unreadableDir.toPath(),
                    PosixFilePermissions.asFileAttribute(emptySet()),
                )
                !Files.isReadable(unreadableDir.toPath())
            } catch (_: UnsupportedOperationException) {
                false
            }
            assumeTrue("Requires POSIX unreadable directory support", permissionsRevoked)

            val unreadableProcessed = await(3_000) {
                unreadableDir.canonicalPath in changedPaths || logger.warnings.isNotEmpty()
            }
            assertTrue(
                "Expected WatchService to process unreadable directory event",
                unreadableProcessed,
            )

            val afterError = File(sourceDir, "AfterError.kt")
            afterError.writeText("class AfterError")
            val afterErrorReported = await(3_000) { afterError.canonicalPath in changedPaths }
            assertTrue(
                "Expected parent directory to remain watched after unreadable subdirectory, warnings=${logger.warnings}",
                afterErrorReported,
            )
            assertTrue("Expected no warning for unreadable subdirectory, got ${logger.warnings}", logger.warnings.isEmpty())
        } finally {
            if (unreadableDir.exists()) {
                runCatching {
                    Files.setPosixFilePermissions(
                        unreadableDir.toPath(),
                        setOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE,
                        ),
                    )
                }
            }
            monitor.close()
        }
    }

    @Test
    fun `watch service should close cleanly while processing active events without rejected execution`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val logger = RecordingLogger()
        val closedFromCallback = CountDownLatch(1)
        val monitor = WatchServiceFileChangeMonitor(root, logger, 0L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                if (closedFromCallback.count > 0) {
                    monitor.close()
                    closedFromCallback.countDown()
                }
            }
        })

        try {
            repeat(500) { index ->
                File(sourceDir, "File_$index.kt").writeText("class File_$index")
            }

            assertTrue(
                "Expected initial file change callback to trigger close",
                closedFromCallback.await(5, TimeUnit.SECONDS),
            )
            Thread.sleep(300L)
            assertTrue(
                "Expected clean close without warnings or RejectedExecutionException, got ${logger.warnings}",
                logger.warnings.isEmpty(),
            )
        } finally {
            monitor.close()
        }
    }

    private fun await(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(20L)
        }
        return condition()
    }

    private class RecordingLogger : Logger() {
        val warnings = CopyOnWriteArrayList<Pair<String?, Throwable?>>()

        override fun isDebugEnabled(): Boolean = true

        override fun debug(message: String?) = Unit

        override fun debug(t: Throwable?) = Unit

        override fun debug(message: String?, t: Throwable?) = Unit

        override fun info(message: String?) = Unit

        override fun info(message: String?, t: Throwable?) = Unit

        override fun warn(message: String?, t: Throwable?) {
            warnings += message to t
        }

        override fun error(message: String?, t: Throwable?, vararg details: String) = Unit

        override fun setLevel(level: Level) = Unit
    }
}
