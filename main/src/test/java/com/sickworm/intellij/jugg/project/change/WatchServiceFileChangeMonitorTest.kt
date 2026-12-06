package com.sickworm.intellij.jugg.project.change

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.createImmediateTestTaskRunnerManager
import com.sun.nio.file.ExtendedWatchEventModifier
import org.apache.log4j.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AccessMode
import java.nio.file.ClosedWatchServiceException
import java.nio.file.CopyOption
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
            assertTrue(await(REAL_WATCH_TIMEOUT_MS) { original.canonicalPath in changedPaths })

            val renamed = File(sourceDir, "Renamed.kt")
            assertTrue(original.renameTo(renamed))
            assertTrue(await(REAL_WATCH_TIMEOUT_MS) {
                renamed.canonicalPath in changedPaths && original.canonicalPath in deletedPaths
            })

            assertTrue(renamed.delete())
            assertTrue(await(REAL_WATCH_TIMEOUT_MS) { renamed.canonicalPath in deletedPaths })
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

            assertTrue(await(REAL_WATCH_TIMEOUT_MS) { source.canonicalPath in changedPaths })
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
        val fs = FaultInjectingFileSystem(supportFileTree = false)
        val monitor = WatchServiceFileChangeMonitor(fs.wrapFile(root), RecordingLogger(), 20L)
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

            fs.watchService.emit(sourceDir.toPath(), ENTRY_CREATE, "newpkg")

            val nestedReported = await(2_000) { nestedFile.canonicalPath in changedPaths }
            assertTrue(
                "Expected newly created nested file to be reported in directory-tree mode, got $changedPaths",
                nestedReported,
            )
            assertFalse(ignoredFile.canonicalPath in changedPaths)

            val followUpDir = File(sourceDir, "newpkg/subpkg")
            val followUpFile = File(followUpDir, "FollowUp.kt")
            followUpFile.writeText("class FollowUp")
            assertTrue(await(2_000) { fs.watchService.isRegistered(followUpDir.toPath()) })
            fs.watchService.emit(followUpDir.toPath(), ENTRY_CREATE, "FollowUp.kt")

            val followUpReported = await(2_000) { followUpFile.canonicalPath in changedPaths }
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
        val unreadableDir = File(sourceDir, "unreadable_dir")
        val changedPaths = CopyOnWriteArraySet<String>()
        val logger = RecordingLogger()
        val fs = FaultInjectingFileSystem(
            supportFileTree = false,
            newDirectoryStreamErrorFor = mapOf(
                unreadableDir.toPath().toAbsolutePath().normalize() to AccessDeniedException(unreadableDir.path),
            ),
        )
        val monitor = WatchServiceFileChangeMonitor(fs.wrapFile(root), logger, 20L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                changedPaths += changedFiles.map { it.canonicalPath }
            }
        })

        try {
            assertTrue(unreadableDir.mkdirs())
            fs.watchService.emit(sourceDir.toPath(), ENTRY_CREATE, "unreadable_dir")

            val unreadableProcessed = await(2_000) {
                unreadableDir.canonicalPath in changedPaths || logger.warnings.isNotEmpty()
            }
            assertTrue(
                "Expected WatchService to process unreadable directory event",
                unreadableProcessed,
            )

            val afterError = File(sourceDir, "AfterError.kt")
            afterError.writeText("class AfterError")
            fs.watchService.emit(sourceDir.toPath(), ENTRY_CREATE, "AfterError.kt")
            val afterErrorReported = await(2_000) { afterError.canonicalPath in changedPaths }
            assertTrue(
                "Expected parent directory to remain watched after unreadable subdirectory, warnings=${logger.warnings}",
                afterErrorReported,
            )
            assertTrue("Expected no warning for unreadable subdirectory, got ${logger.warnings}", logger.warnings.isEmpty())
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `watch service should close cleanly while processing active events without rejected execution`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val logger = RecordingLogger()
        val closedFromCallback = CountDownLatch(1)
        val fs = FaultInjectingFileSystem(supportFileTree = false)
        val monitor = WatchServiceFileChangeMonitor(fs.wrapFile(root), logger, 0L)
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
                fs.watchService.emit(sourceDir.toPath(), ENTRY_MODIFY, "File_$index.kt")
            }

            assertTrue(
                "Expected initial file change callback to trigger close",
                closedFromCallback.await(2, TimeUnit.SECONDS),
            )
            Thread.sleep(100L)
            assertTrue(
                "Expected clean close without warnings or RejectedExecutionException, got ${logger.warnings}",
                logger.warnings.isEmpty(),
            )
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `watch service startup should propagate non-transient register IOException and close watcher for git fallback`() {
        val root = temporaryFolder.newFolder("project")
        val failingDir = File(root, "app/src/main").apply { mkdirs() }
        val directFs = FaultInjectingFileSystem(
            registerErrorFor = mapOf(
                failingDir.toPath().toAbsolutePath().normalize() to IOException("Too many open files"),
            ),
        )
        val directMonitor = WatchServiceFileChangeMonitor(directFs.wrapFile(root), RecordingLogger(), 50L)

        try {
            directMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            fail("Expected startup to propagate EMFILE IOException instead of swallowing it")
        } catch (e: IOException) {
            assertEquals("Too many open files", e.message)
            assertWatchServiceClosed(directFs.capturedWatchService.get())
        } finally {
            directMonitor.close()
        }

        val fallbackFs = FaultInjectingFileSystem(
            registerErrorFor = mapOf(
                failingDir.toPath().toAbsolutePath().normalize() to IOException("User limit of inotify watches reached"),
            ),
        )
        val fallbackMonitor = WatchServiceFileChangeMonitor(fallbackFs.wrapFile(root), RecordingLogger(), 50L)
        val fileChangesHandler = mock<IFileChangesHandler>()
        val gitFileChangesDetector = mock<GitFileChangesDetector>()
        val sourceFile = File(failingDir, "Fallback.kt")
        val sourceChangedFile = ChangedFile(CompileFile.Type.Kotlin, sourceFile, failingDir, ModuleInfo.virtualModule)
        val callbacks = mutableListOf<FileChangeResult>()
        var gitListener: FileChangesListener? = null
        whenever(fileChangesHandler.filter(listOf(sourceFile))).thenReturn(listOf(sourceChangedFile))
        doAnswer {
            gitListener = it.getArgument(0)
            null
        }.whenever(gitFileChangesDetector).startListen(any())
        doAnswer {
            gitListener?.onFileChanges(listOf(sourceFile), emptyList())
            null
        }.whenever(gitFileChangesDetector).updateChangedFiles()

        val manager = FileChangeManager(
            fileChangesHandler,
            mock<DeployFileManager>(),
            mock<IDependencyChangeManager>(),
            gitFileChangesDetector,
            mock<IDeployStateManager>(),
            createImmediateTestTaskRunnerManager(),
            RecordingLogger(),
        )
        try {
            manager.start(fallbackMonitor, callbacks::add)
            assertWatchServiceClosed(fallbackFs.capturedWatchService.get())
            assertEquals(listOf(FileChangeResult(listOf(sourceChangedFile))), callbacks)
        } finally {
            fallbackMonitor.close()
        }
    }

    @Test
    fun `watch service startup should propagate non-transient directory scan and iterator IOException`() {
        val root = temporaryFolder.newFolder("project")
        val scanFailDir = File(root, "app/src/scan_fail").apply { mkdirs() }
        val scanFs = FaultInjectingFileSystem(
            newDirectoryStreamErrorFor = mapOf(
                scanFailDir.toPath().toAbsolutePath().normalize() to IOException("Too many open files"),
            ),
        )
        val scanMonitor = WatchServiceFileChangeMonitor(scanFs.wrapFile(root), RecordingLogger(), 50L)
        try {
            scanMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            fail("Expected startup to propagate directory scan EMFILE IOException")
        } catch (e: IOException) {
            assertEquals("Too many open files", e.message)
            assertWatchServiceClosed(scanFs.capturedWatchService.get())
        } finally {
            scanMonitor.close()
        }

        val iterateFs = FaultInjectingFileSystem(
            directoryIteratorErrorFor = mapOf(
                scanFailDir.toPath().toAbsolutePath().normalize() to IOException("Too many open files"),
            ),
        )
        val iterateMonitor = WatchServiceFileChangeMonitor(iterateFs.wrapFile(root), RecordingLogger(), 50L)
        try {
            iterateMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            fail("Expected startup to propagate non-transient DirectoryIteratorException cause")
        } catch (e: IOException) {
            assertEquals("Too many open files", e.message)
            assertWatchServiceClosed(iterateFs.capturedWatchService.get())
        } finally {
            iterateMonitor.close()
        }

        val missingDir = File(root, "app/src/missing_dir").apply { mkdirs() }
        val deniedDir = File(root, "app/src/denied_dir").apply { mkdirs() }
        val notDir = File(root, "app/src/not_dir").apply { mkdirs() }
        val iterDeniedDir = File(root, "app/src/iter_denied_dir").apply { mkdirs() }
        val skippableLogger = RecordingLogger()
        val skippableFs = FaultInjectingFileSystem(
            registerErrorFor = mapOf(
                missingDir.toPath().toAbsolutePath().normalize() to NoSuchFileException(missingDir.path),
                deniedDir.toPath().toAbsolutePath().normalize() to AccessDeniedException(deniedDir.path),
                notDir.toPath().toAbsolutePath().normalize() to NotDirectoryException(notDir.path),
            ),
            directoryIteratorErrorFor = mapOf(
                iterDeniedDir.toPath().toAbsolutePath().normalize() to AccessDeniedException(iterDeniedDir.path),
            ),
        )
        val skippableMonitor = WatchServiceFileChangeMonitor(skippableFs.wrapFile(root), skippableLogger, 50L)
        try {
            skippableMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            assertTrue(
                "Expected skippable subdirectory errors to stay debug-only, got ${skippableLogger.warnings}",
                skippableLogger.warnings.isEmpty(),
            )
        } finally {
            skippableMonitor.close()
        }
    }

    @Test
    fun `watch service should trigger overflow and keep watching parent when new subdirectory hits watch limit`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val watchLimitDir = File(sourceDir, "watch_limit_dir")
        val logger = RecordingLogger()
        val overflowCount = AtomicInteger()
        val changedPaths = CopyOnWriteArraySet<String>()
        val fs = FaultInjectingFileSystem(
            registerErrorFor = mapOf(
                watchLimitDir.toPath().toAbsolutePath().normalize() to
                    IOException("User limit of inotify watches reached"),
            ),
        )
        val monitor = WatchServiceFileChangeMonitor(fs.wrapFile(root), logger, 50L)
        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                changedPaths += changedFiles.map { it.canonicalPath }
            }

            override fun onOverflow() {
                overflowCount.incrementAndGet()
            }
        })

        try {
            assertTrue(watchLimitDir.mkdirs())
            File(watchLimitDir, "InsideLimitDir.kt").writeText("class InsideLimitDir")
            fs.watchService.emit(sourceDir.toPath(), ENTRY_CREATE, "watch_limit_dir")

            val overflowTriggered = await(2_000) { overflowCount.get() > 0 }
            assertTrue(
                "Expected runtime watch-limit IOException to trigger overflow reconcile, warnings=${logger.warnings}",
                overflowTriggered,
            )
            assertTrue(
                "Expected warning for runtime watch-limit IOException, got ${logger.warnings}",
                logger.warnings.any { (_, throwable) ->
                    throwable is IOException && throwable.message == "User limit of inotify watches reached"
                },
            )

            val afterLimit = File(sourceDir, "AfterLimit.kt")
            afterLimit.writeText("class AfterLimit")
            fs.watchService.emit(sourceDir.toPath(), ENTRY_CREATE, "AfterLimit.kt")
            val afterLimitReported = await(2_000) { afterLimit.canonicalPath in changedPaths }
            assertTrue(
                "Expected parent directory watch to stay active after runtime overflow, got $changedPaths",
                afterLimitReported,
            )
        } finally {
            monitor.close()
        }
    }

    @Test
    fun `watch service should negotiate high sensitivity modifier in native-recursive and directory-tree modes`() {
        val root = temporaryFolder.newFolder("project")
        File(root, "app/src/main").mkdirs()

        val nativeWithHighFs = FaultInjectingFileSystem(
            supportFileTree = true,
            supportHighSensitivity = true,
        )
        val nativeWithHighMonitor = WatchServiceFileChangeMonitor(nativeWithHighFs.wrapFile(root), RecordingLogger(), 20L)
        try {
            nativeWithHighMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            assertEquals(1, nativeWithHighFs.successfulRegistrations.size)
            val modifiers = nativeWithHighFs.successfulRegistrations.single().second
            assertTrue("Expected FILE_TREE modifier, got $modifiers", ExtendedWatchEventModifier.FILE_TREE in modifiers)
            assertTrue(
                "Expected HIGH sensitivity modifier in native-recursive mode, got $modifiers",
                modifiers.any { it.name() == "HIGH" },
            )
        } finally {
            nativeWithHighMonitor.close()
        }

        val nativeWithoutHighFs = FaultInjectingFileSystem(
            supportFileTree = true,
            supportHighSensitivity = false,
        )
        val nativeWithoutHighMonitor = WatchServiceFileChangeMonitor(nativeWithoutHighFs.wrapFile(root), RecordingLogger(), 20L)
        try {
            nativeWithoutHighMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            assertEquals(
                "Expected native-recursive mode to keep single root watch key when HIGH sensitivity is unsupported",
                1,
                nativeWithoutHighFs.successfulRegistrations.size,
            )
            assertEquals(listOf(ExtendedWatchEventModifier.FILE_TREE), nativeWithoutHighFs.successfulRegistrations.single().second)
        } finally {
            nativeWithoutHighMonitor.close()
        }

        val treeWithHighFs = FaultInjectingFileSystem(
            supportFileTree = false,
            supportHighSensitivity = true,
        )
        val treeWithHighMonitor = WatchServiceFileChangeMonitor(treeWithHighFs.wrapFile(root), RecordingLogger(), 20L)
        try {
            treeWithHighMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            assertTrue(treeWithHighFs.successfulRegistrations.size >= 4)
            assertTrue(
                "Expected HIGH sensitivity modifier on every directory-tree registration, got ${treeWithHighFs.successfulRegistrations}",
                treeWithHighFs.successfulRegistrations.all { (_, mods) -> mods.any { it.name() == "HIGH" } },
            )
        } finally {
            treeWithHighMonitor.close()
        }

        val treeWithoutHighFs = FaultInjectingFileSystem(
            supportFileTree = false,
            supportHighSensitivity = false,
        )
        val treeWithoutHighMonitor = WatchServiceFileChangeMonitor(treeWithoutHighFs.wrapFile(root), RecordingLogger(), 20L)
        try {
            treeWithoutHighMonitor.startListen(object : FileChangesListener {
                override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) = Unit
            })
            assertTrue(treeWithoutHighFs.successfulRegistrations.size >= 4)
            assertTrue(
                "Expected fallback without HIGH sensitivity modifier, got ${treeWithoutHighFs.successfulRegistrations}",
                treeWithoutHighFs.successfulRegistrations.all { (_, mods) -> mods.isEmpty() },
            )
            val highRetryAttempts = treeWithoutHighFs.attemptedRegistrations.count { (_, mods) ->
                ExtendedWatchEventModifier.FILE_TREE !in mods && mods.any { it.name() == "HIGH" }
            }
            assertEquals(
                "Expected directory-tree mode to stop retrying unsupported HIGH modifier after first rejection",
                1,
                highRetryAttempts,
            )
        } finally {
            treeWithoutHighMonitor.close()
        }
    }

    @Test
    fun `watch service flushPendingChanges should emit debounced events immediately without duplicating`() {
        val root = temporaryFolder.newFolder("project")
        val sourceDir = File(root, "app/src/main").apply { mkdirs() }
        val changedFile = File(sourceDir, "Flushed.kt").apply { writeText("class Flushed") }
        val changedPaths = CopyOnWriteArrayList<String>()
        val callbackCount = AtomicInteger()
        val fs = FaultInjectingFileSystem(supportFileTree = false)
        val monitor = WatchServiceFileChangeMonitor(fs.wrapFile(root), RecordingLogger(), 5_000L)

        // Calling before startListen must be a safe no-op.
        monitor.flushPendingChanges()

        monitor.startListen(object : FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                callbackCount.incrementAndGet()
                changedPaths += changedFiles.map { it.canonicalPath }
            }
        })

        try {
            val resetsBefore = fs.watchService.totalResets
            fs.watchService.emit(sourceDir.toPath(), ENTRY_MODIFY, changedFile.name)
            assertTrue(
                "Expected watch thread to consume event before flushing",
                await(2_000) { fs.watchService.totalResets > resetsBefore },
            )
            assertEquals("Expected event to remain buffered inside long debounce window", 0, callbackCount.get())

            monitor.flushPendingChanges()
            assertEquals(1, callbackCount.get())
            assertEquals(listOf(changedFile.canonicalPath), changedPaths.toList())

            monitor.flushPendingChanges()
            assertEquals("Expected subsequent flush with empty buffer not to duplicate callback", 1, callbackCount.get())
        } finally {
            monitor.close()
        }

        // Calling after close must be a safe no-op.
        monitor.flushPendingChanges()
        assertEquals(1, callbackCount.get())
    }

    private fun assertWatchServiceClosed(watchService: WatchService?) {
        assertNotNull("Expected WatchService to have been used for root registration before failure", watchService)
        try {
            watchService!!.poll()
            fail("Expected WatchService to be closed after startup failure")
        } catch (_: ClosedWatchServiceException) {
            // Expected: WatchService was closed and released its file descriptors.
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

    private class FaultInjectingFileSystem(
        private val registerErrorFor: Map<Path, IOException> = emptyMap(),
        private val newDirectoryStreamErrorFor: Map<Path, IOException> = emptyMap(),
        private val directoryIteratorErrorFor: Map<Path, IOException> = emptyMap(),
        private val supportFileTree: Boolean = false,
        private val supportHighSensitivity: Boolean = true,
    ) : FileSystem() {
        private val delegate: FileSystem = FileSystems.getDefault()
        private val defaultProvider: FileSystemProvider = delegate.provider()
        private val providerImpl = Provider()
        val watchService = InMemoryWatchService()
        val capturedWatchService = AtomicReference<WatchService?>()
        val attemptedRegistrations = CopyOnWriteArrayList<Pair<Path, List<WatchEvent.Modifier>>>()
        val successfulRegistrations = CopyOnWriteArrayList<Pair<Path, List<WatchEvent.Modifier>>>()

        fun wrapFile(file: File): File = object : File(file.path) {
            override fun toPath(): Path = wrap(delegate.getPath(file.path))
        }

        fun wrap(path: Path): Path = if (path is WrappedPath) path else WrappedPath(path)

        private fun unwrap(path: Path): Path = if (path is WrappedPath) path.delegate else path

        override fun provider(): FileSystemProvider = providerImpl
        override fun close() = Unit
        override fun isOpen(): Boolean = delegate.isOpen
        override fun isReadOnly(): Boolean = delegate.isReadOnly
        override fun getSeparator(): String = delegate.separator
        override fun getRootDirectories(): MutableIterable<Path> =
            delegate.rootDirectories.map(::wrap).toMutableList()
        override fun getFileStores(): MutableIterable<FileStore> = delegate.fileStores
        override fun supportedFileAttributeViews(): MutableSet<String> = delegate.supportedFileAttributeViews()
        override fun getPath(first: String, vararg more: String): Path = wrap(delegate.getPath(first, *more))
        override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = delegate.getPathMatcher(syntaxAndPattern)
        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = delegate.userPrincipalLookupService
        override fun newWatchService(): WatchService = watchService

        private inner class WrappedPath(val delegate: Path) : Path {
            override fun getFileSystem(): FileSystem = this@FaultInjectingFileSystem
            override fun isAbsolute(): Boolean = delegate.isAbsolute
            override fun getRoot(): Path? = delegate.root?.let(::wrap)
            override fun getFileName(): Path? = delegate.fileName?.let(::wrap)
            override fun getParent(): Path? = delegate.parent?.let(::wrap)
            override fun getNameCount(): Int = delegate.nameCount
            override fun getName(index: Int): Path = wrap(delegate.getName(index))
            override fun subpath(beginIndex: Int, endIndex: Int): Path = wrap(delegate.subpath(beginIndex, endIndex))
            override fun startsWith(other: Path): Boolean = delegate.startsWith(unwrap(other))
            override fun endsWith(other: Path): Boolean = delegate.endsWith(unwrap(other))
            override fun normalize(): Path = wrap(delegate.normalize())
            override fun resolve(other: Path): Path = wrap(delegate.resolve(unwrap(other)))
            override fun relativize(other: Path): Path = wrap(delegate.relativize(unwrap(other)))
            override fun toUri(): URI = delegate.toUri()
            override fun toAbsolutePath(): Path = wrap(delegate.toAbsolutePath())
            override fun toRealPath(vararg options: LinkOption): Path = wrap(delegate.toRealPath(*options))
            override fun toFile(): File = delegate.toFile()

            override fun register(
                watcher: WatchService,
                events: Array<out WatchEvent.Kind<*>>,
                vararg modifiers: WatchEvent.Modifier,
            ): WatchKey {
                val normalized = delegate.toAbsolutePath().normalize()
                val modifierList = modifiers.toList()
                attemptedRegistrations += normalized to modifierList
                if (!supportFileTree && ExtendedWatchEventModifier.FILE_TREE in modifierList) {
                    throw UnsupportedOperationException("FILE_TREE disabled in test")
                }
                if (!supportHighSensitivity && modifierList.any { it.name() == "HIGH" }) {
                    throw UnsupportedOperationException("HIGH sensitivity disabled in test")
                }
                capturedWatchService.compareAndSet(null, watcher)
                registerErrorFor[normalized]?.let { throw it }
                val key = if (watcher is InMemoryWatchService) {
                    watcher.register(this, normalized)
                } else {
                    delegate.register(watcher, events, *modifiers)
                }
                successfulRegistrations += normalized to modifierList
                return key
            }

            override fun compareTo(other: Path): Int = delegate.compareTo(unwrap(other))
            override fun equals(other: Any?): Boolean = other is WrappedPath && delegate == other.delegate
            override fun hashCode(): Int = delegate.hashCode()
            override fun toString(): String = delegate.toString()
        }

        private inner class Provider : FileSystemProvider() {
            override fun getScheme(): String = "fault-inject"
            override fun newFileSystem(uri: URI, env: MutableMap<String, *>): FileSystem =
                throw UnsupportedOperationException()
            override fun getFileSystem(uri: URI): FileSystem = throw UnsupportedOperationException()
            override fun getPath(uri: URI): Path = wrap(defaultProvider.getPath(uri))
            override fun newByteChannel(
                path: Path,
                options: MutableSet<out OpenOption>,
                vararg attrs: FileAttribute<*>,
            ): SeekableByteChannel = defaultProvider.newByteChannel(unwrap(path), options, *attrs)

            override fun newDirectoryStream(
                dir: Path,
                filter: DirectoryStream.Filter<in Path>,
            ): DirectoryStream<Path> {
                val normalized = unwrap(dir).toAbsolutePath().normalize()
                newDirectoryStreamErrorFor[normalized]?.let { throw it }
                directoryIteratorErrorFor[normalized]?.let { error ->
                    return object : DirectoryStream<Path> {
                        override fun iterator(): MutableIterator<Path> = object : MutableIterator<Path> {
                            override fun hasNext(): Boolean = true
                            override fun next(): Path = throw DirectoryIteratorException(error)
                            override fun remove() = throw UnsupportedOperationException()
                        }

                        override fun close() = Unit
                    }
                }
                val rawStream = defaultProvider.newDirectoryStream(normalized) { entry -> filter.accept(wrap(entry)) }
                return object : DirectoryStream<Path> {
                    override fun iterator(): MutableIterator<Path> {
                        val rawIterator = rawStream.iterator()
                        return object : MutableIterator<Path> {
                            override fun hasNext(): Boolean = rawIterator.hasNext()
                            override fun next(): Path = wrap(rawIterator.next())
                            override fun remove() = rawIterator.remove()
                        }
                    }

                    override fun close() = rawStream.close()
                }
            }

            override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) =
                defaultProvider.createDirectory(unwrap(dir), *attrs)
            override fun delete(path: Path) = defaultProvider.delete(unwrap(path))
            override fun copy(source: Path, target: Path, vararg options: CopyOption) =
                defaultProvider.copy(unwrap(source), unwrap(target), *options)
            override fun move(source: Path, target: Path, vararg options: CopyOption) =
                defaultProvider.move(unwrap(source), unwrap(target), *options)
            override fun isSameFile(path: Path, path2: Path): Boolean =
                defaultProvider.isSameFile(unwrap(path), unwrap(path2))
            override fun isHidden(path: Path): Boolean = defaultProvider.isHidden(unwrap(path))
            override fun getFileStore(path: Path): FileStore = defaultProvider.getFileStore(unwrap(path))
            override fun checkAccess(path: Path, vararg modes: AccessMode) =
                defaultProvider.checkAccess(unwrap(path), *modes)
            override fun <V : FileAttributeView?> getFileAttributeView(
                path: Path,
                type: Class<V>,
                vararg options: LinkOption,
            ): V = defaultProvider.getFileAttributeView(unwrap(path), type, *options)
            override fun <A : BasicFileAttributes?> readAttributes(
                path: Path,
                type: Class<A>,
                vararg options: LinkOption,
            ): A = defaultProvider.readAttributes(unwrap(path), type, *options)
            override fun readAttributes(
                path: Path,
                attributes: String,
                vararg options: LinkOption,
            ): MutableMap<String, Any> = defaultProvider.readAttributes(unwrap(path), attributes, *options)
            override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) =
                defaultProvider.setAttribute(unwrap(path), attribute, value, *options)
        }
    }

    private class InMemoryWatchService : WatchService {
        private val closed = AtomicBoolean(false)
        private val keysByDir = ConcurrentHashMap<Path, InMemoryWatchKey>()
        private val pendingKeys = LinkedBlockingQueue<InMemoryWatchKey>()
        private val closeSentinel = InMemoryWatchKey(FileSystems.getDefault().getPath(""), this)
        private val resetCounter = AtomicInteger()

        val totalResets: Int get() = resetCounter.get()

        internal fun onKeyReset() {
            resetCounter.incrementAndGet()
        }

        fun register(watchable: Path, normalizedDir: Path): WatchKey {
            if (closed.get()) throw ClosedWatchServiceException()
            return keysByDir.computeIfAbsent(normalizedDir) { InMemoryWatchKey(watchable, this) }
        }

        fun isRegistered(dir: Path): Boolean {
            val normalized = dir.toAbsolutePath().normalize()
            return keysByDir[normalized]?.isValid == true
        }

        fun emit(dir: Path, kind: WatchEvent.Kind<Path>, relativePath: String) {
            if (closed.get()) return
            val normalized = dir.toAbsolutePath().normalize()
            val key = keysByDir[normalized]
                ?: throw IllegalStateException("Directory is not registered in InMemoryWatchService: $normalized")
            key.enqueue(SimpleWatchEvent(kind, FileSystems.getDefault().getPath(relativePath)))
        }

        internal fun signal(key: InMemoryWatchKey) {
            if (!closed.get()) {
                pendingKeys.offer(key)
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            keysByDir.values.forEach(InMemoryWatchKey::cancel)
            keysByDir.clear()
            pendingKeys.offer(closeSentinel)
        }

        override fun poll(): WatchKey? {
            if (closed.get()) throw ClosedWatchServiceException()
            val key = pendingKeys.poll() ?: return null
            if (key === closeSentinel || closed.get()) throw ClosedWatchServiceException()
            return key
        }

        override fun poll(timeout: Long, unit: TimeUnit): WatchKey? {
            if (closed.get()) throw ClosedWatchServiceException()
            val key = pendingKeys.poll(timeout, unit) ?: return null
            if (key === closeSentinel || closed.get()) throw ClosedWatchServiceException()
            return key
        }

        override fun take(): WatchKey {
            if (closed.get()) throw ClosedWatchServiceException()
            val key = pendingKeys.take()
            if (key === closeSentinel || closed.get()) throw ClosedWatchServiceException()
            return key
        }
    }

    private class InMemoryWatchKey(
        private val dir: Path,
        private val service: InMemoryWatchService,
    ) : WatchKey {
        private val events = mutableListOf<WatchEvent<*>>()
        private var valid = true
        private var signaled = false

        fun enqueue(event: WatchEvent<*>) {
            synchronized(this) {
                if (!valid) return
                events += event
                if (!signaled) {
                    signaled = true
                    service.signal(this)
                }
            }
        }

        override fun isValid(): Boolean = synchronized(this) { valid }

        override fun pollEvents(): MutableList<WatchEvent<*>> = synchronized(this) {
            val drained = ArrayList(events)
            events.clear()
            drained
        }

        override fun reset(): Boolean = synchronized(this) {
            if (!valid) return false
            if (events.isNotEmpty()) {
                signaled = true
                service.signal(this)
            } else {
                signaled = false
            }
            service.onKeyReset()
            true
        }

        override fun cancel() {
            synchronized(this) {
                valid = false
                events.clear()
            }
        }

        override fun watchable(): Path = dir
    }

    private class SimpleWatchEvent<T>(
        private val eventKind: WatchEvent.Kind<T>,
        private val eventContext: T,
    ) : WatchEvent<T> {
        override fun kind(): WatchEvent.Kind<T> = eventKind
        override fun count(): Int = 1
        override fun context(): T = eventContext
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

    companion object {
        private const val REAL_WATCH_TIMEOUT_MS = 10_000L
    }
}
