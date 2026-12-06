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
import org.junit.Assume.assumeTrue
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
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

            val overflowTriggered = await(3_000) { overflowCount.get() > 0 }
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
            val afterLimitReported = await(3_000) { afterLimit.canonicalPath in changedPaths }
            assertTrue(
                "Expected parent directory watch to stay active after runtime overflow, got $changedPaths",
                afterLimitReported,
            )
        } finally {
            monitor.close()
        }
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
    ) : FileSystem() {
        private val delegate: FileSystem = FileSystems.getDefault()
        private val defaultProvider: FileSystemProvider = delegate.provider()
        private val providerImpl = Provider()
        val capturedWatchService = AtomicReference<WatchService?>()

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
        override fun newWatchService(): WatchService = delegate.newWatchService()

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
                if (ExtendedWatchEventModifier.FILE_TREE in modifiers) {
                    throw UnsupportedOperationException("Force directory-tree mode in test")
                }
                capturedWatchService.compareAndSet(null, watcher)
                val normalized = delegate.toAbsolutePath().normalize()
                registerErrorFor[normalized]?.let { throw it }
                return delegate.register(watcher, events, *modifiers)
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
