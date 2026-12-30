package com.sickworm.intellij.jugg.project.change

import com.intellij.openapi.diagnostic.Logger
import com.sun.nio.file.ExtendedWatchEventModifier
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Watches a project tree with NIO WatchService and emits debounced cross-platform change batches. */
class WatchServiceFileChangeMonitor(
    projectDir: File,
    private val logger: Logger,
    private val debounceMs: Long = 200L,
) : IFileChangeMonitor {

    private val rootPath = projectDir.toPath().toAbsolutePath().normalize()
    private val watchService: WatchService = rootPath.fileSystem.newWatchService()
    private val watchDirectories = mutableMapOf<WatchKey, Path>()
    private val pendingChangedPaths = linkedSetOf<Path>()
    private val pendingDeletedPaths = linkedSetOf<Path>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "jugg-watch-debounce").apply { isDaemon = true }
    }
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val highSensitivityModifier: WatchEvent.Modifier? = loadHighSensitivityModifier()
    @Volatile private var supportsHighSensitivity = highSensitivityModifier != null
    private var listener: FileChangesListener? = null
    private var flushFuture: ScheduledFuture<*>? = null
    private var watchThread: Thread? = null
    private var isNativeRecursiveWatch = false

    override fun startListen(listener: FileChangesListener) {
        check(!closed.get()) { "WatchServiceFileChangeMonitor is closed" }
        this.listener = listener
        if (!started.compareAndSet(false, true)) return
        try {
            require(Files.isDirectory(rootPath)) { "Project directory does not exist: $rootPath" }
            isNativeRecursiveWatch = registerNativeRecursive()
            if (!isNativeRecursiveWatch) registerTree(rootPath)
            if (closed.get()) return
            val mode = if (isNativeRecursiveWatch) "native-recursive" else "directory-tree"
            val watchKeyCount = synchronized(watchDirectories) { watchDirectories.size }
            logger.debug("WatchService monitoring started, mode=$mode, " +
                    "watchService=${watchService.javaClass.simpleName}, " +
                    "highSensitivity=$supportsHighSensitivity, " +
                    "watchKeys=$watchKeyCount, root=$rootPath")
            watchThread = Thread(::watchLoop, "jugg-watch-service").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            runCatching { close() }
                .onFailure { logger.debug("Close WatchService after startup failure failed", it) }
            throw t
        }
    }

    private fun watchLoop() {
        while (started.get()) {
            val key = try {
                watchService.take()
            } catch (_: InterruptedException) {
                break
            } catch (_: ClosedWatchServiceException) {
                break
            } catch (e: Exception) {
                if (started.get()) logger.warn("WatchService stopped unexpectedly", e)
                break
            }
            try {
                processKey(key)
            } catch (e: Exception) {
                if (!closed.get()) logger.warn("Process WatchService event failed", e)
            }
        }
    }

    private fun processKey(key: WatchKey) {
        val directory = synchronized(watchDirectories) { watchDirectories[key] }
        if (directory == null) {
            key.reset()
            return
        }
        try {
            key.pollEvents().forEach { event ->
                if (closed.get()) return
                if (event.kind() == OVERFLOW) {
                    listener?.onOverflow()
                    return@forEach
                }
                val relativePath = event.context() as? Path ?: return@forEach
                val path = directory.resolve(relativePath).toAbsolutePath().normalize()
                if (isIgnored(path)) return@forEach
                when (event.kind()) {
                    ENTRY_DELETE -> recordDeleted(path)
                    ENTRY_CREATE, ENTRY_MODIFY -> {
                        if (!isNativeRecursiveWatch && event.kind() == ENTRY_CREATE && Files.isDirectory(path)) {
                            registerTree(path, emitExistingFiles = true)
                        }
                        recordChanged(path)
                    }
                }
            }
        } finally {
            if (!key.reset()) synchronized(watchDirectories) { watchDirectories.remove(key) }
        }
    }

    private fun registerNativeRecursive(): Boolean {
        val highModifier = highSensitivityModifier
        if (highModifier != null && supportsHighSensitivity) {
            try {
                val key = rootPath.register(
                    watchService,
                    WATCH_EVENTS,
                    ExtendedWatchEventModifier.FILE_TREE,
                    highModifier,
                )
                synchronized(watchDirectories) { watchDirectories[key] = rootPath }
                return true
            } catch (_: UnsupportedOperationException) {
                // Retry with FILE_TREE alone below so an unsupported sensitivity modifier does not
                // force directory-tree mode on platforms that support FILE_TREE.
            }
        }
        return try {
            val key = rootPath.register(watchService, WATCH_EVENTS, ExtendedWatchEventModifier.FILE_TREE)
            synchronized(watchDirectories) { watchDirectories[key] = rootPath }
            supportsHighSensitivity = false
            true
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    private fun registerDirectory(dir: Path): WatchKey {
        val highModifier = highSensitivityModifier
        if (highModifier != null && supportsHighSensitivity) {
            try {
                return dir.register(watchService, WATCH_EVENTS, highModifier)
            } catch (_: UnsupportedOperationException) {
                supportsHighSensitivity = false
            }
        }
        return dir.register(watchService, WATCH_EVENTS)
    }

    private fun registerTree(start: Path, emitExistingFiles: Boolean = false) {
        val pendingDirs = ArrayDeque<Path>()
        pendingDirs.add(start.toAbsolutePath().normalize())
        while (pendingDirs.isNotEmpty()) {
            if (closed.get()) return
            val dir = pendingDirs.removeFirst()
            if (dir != rootPath && isIgnored(dir)) continue
            val attrs = try {
                if (dir == rootPath) {
                    Files.readAttributes(dir, BasicFileAttributes::class.java)
                } else {
                    Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }
            } catch (e: IOException) {
                if (handleDirectoryError(dir, "Read watch directory attributes", e, emitExistingFiles)) {
                    continue
                }
                return
            }
            if (!attrs.isDirectory) continue
            // Register before scanning children so files created concurrently are never missed.
            val key = try {
                registerDirectory(dir)
            } catch (_: ClosedWatchServiceException) {
                return
            } catch (e: IOException) {
                if (handleDirectoryError(dir, "Register watch directory", e, emitExistingFiles)) {
                    continue
                }
                return
            }
            synchronized(watchDirectories) { watchDirectories[key] = dir }
            try {
                Files.newDirectoryStream(dir).use { stream ->
                    for (child in stream) {
                        if (closed.get()) return
                        val normalizedChild = child.toAbsolutePath().normalize()
                        if (isIgnored(normalizedChild)) continue
                        val childAttrs = try {
                            Files.readAttributes(
                                normalizedChild,
                                BasicFileAttributes::class.java,
                                LinkOption.NOFOLLOW_LINKS,
                            )
                        } catch (e: IOException) {
                            if (handleDirectoryError(
                                    normalizedChild,
                                    "Read watch child attributes",
                                    e,
                                    emitExistingFiles,
                                )
                            ) {
                                continue
                            }
                            return
                        }
                        when {
                            childAttrs.isDirectory -> pendingDirs.addLast(normalizedChild)
                            emitExistingFiles && childAttrs.isRegularFile -> recordChanged(normalizedChild)
                        }
                    }
                }
            } catch (e: IOException) {
                if (!handleDirectoryError(dir, "Scan watch directory", e, emitExistingFiles)) {
                    return
                }
            } catch (e: DirectoryIteratorException) {
                if (!handleDirectoryError(dir, "Iterate watch directory", e, emitExistingFiles)) {
                    return
                }
            }
        }
    }

    private fun handleDirectoryError(
        path: Path,
        action: String,
        error: Throwable,
        emitExistingFiles: Boolean,
    ): Boolean {
        val cause = if (error is DirectoryIteratorException) error.cause ?: error else error
        if (path != rootPath && isSkippableDirectoryError(cause)) {
            logger.debug("$action skipped: $path", cause)
            return true
        }
        // Propagate non-transient errors (e.g. EMFILE/ENOSPC) during initial registration so
        // startup closes the WatchService and FileChangeManager falls back to Git polling.
        if (path == rootPath || !emitExistingFiles) {
            throw cause
        }
        logger.warn("$action failed, reconcile via overflow: $path", cause)
        listener?.onOverflow()
        return false
    }

    private fun isSkippableDirectoryError(error: Throwable): Boolean {
        val cause = if (error is DirectoryIteratorException) error.cause else error
        return cause is NoSuchFileException ||
            cause is AccessDeniedException ||
            cause is NotDirectoryException
    }

    private fun isIgnored(path: Path): Boolean {
        if (!path.startsWith(rootPath)) return false
        return rootPath.relativize(path).any { it.toString() in ignoredDirectoryNames }
    }

    private fun recordChanged(path: Path) {
        synchronized(this) {
            if (closed.get()) return
            pendingDeletedPaths.remove(path)
            pendingChangedPaths.add(path)
            scheduleFlush()
        }
    }

    private fun recordDeleted(path: Path) {
        synchronized(this) {
            if (closed.get()) return
            pendingChangedPaths.remove(path)
            pendingDeletedPaths.add(path)
            scheduleFlush()
        }
    }

    /** Flushes any debounced events immediately so callers observe already-delivered changes without waiting. */
    override fun flushPendingChanges() {
        if (closed.get() || !started.get()) return
        flushChanges(cancelScheduled = true)
    }

    private fun scheduleFlush() {
        if (closed.get()) return
        flushFuture?.cancel(false)
        flushFuture = scheduler.schedule({ flushChanges() }, debounceMs, TimeUnit.MILLISECONDS)
    }

    private fun flushChanges(cancelScheduled: Boolean = false) {
        val changedFiles: List<File>
        val deletedFiles: List<File>
        synchronized(this) {
            if (cancelScheduled) {
                flushFuture?.cancel(false)
                flushFuture = null
            }
            changedFiles = pendingChangedPaths.map(Path::toFile)
            deletedFiles = pendingDeletedPaths.map(Path::toFile)
            pendingChangedPaths.clear()
            pendingDeletedPaths.clear()
        }
        if (changedFiles.isNotEmpty() || deletedFiles.isNotEmpty()) {
            listener?.onFileChanges(changedFiles, deletedFiles)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        started.set(false)
        try {
            runCatching { watchService.close() }
                .onFailure { logger.debug("Close WatchService failed", it) }
            watchThread?.takeIf { it !== Thread.currentThread() }?.interrupt()
            flushChanges(cancelScheduled = true)
        } finally {
            scheduler.shutdownNow()
        }
    }

    companion object {
        private val WATCH_EVENTS = arrayOf<WatchEvent.Kind<*>>(ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
        private val ignoredDirectoryNames = setOf(".git", ".gradle", ".idea", "build")

        // Load reflectively because SensitivityWatchEventModifier is deprecated for removal in JDK 21+.
        private fun loadHighSensitivityModifier(): WatchEvent.Modifier? = runCatching {
            val modifierClass = Class.forName("com.sun.nio.file.SensitivityWatchEventModifier")
            modifierClass.getField("HIGH").get(null) as? WatchEvent.Modifier
        }.getOrNull()
    }
}
