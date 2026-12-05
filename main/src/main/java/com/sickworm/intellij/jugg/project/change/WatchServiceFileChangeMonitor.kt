package com.sickworm.intellij.jugg.project.change

import com.intellij.openapi.diagnostic.Logger
import com.sun.nio.file.ExtendedWatchEventModifier
import java.io.File
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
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
    private val watchService: WatchService = FileSystems.getDefault().newWatchService()
    private val watchDirectories = mutableMapOf<WatchKey, Path>()
    private val pendingChangedPaths = linkedSetOf<Path>()
    private val pendingDeletedPaths = linkedSetOf<Path>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "jugg-watch-debounce").apply { isDaemon = true }
    }
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private var listener: FileChangesListener? = null
    private var flushFuture: ScheduledFuture<*>? = null
    private var watchThread: Thread? = null
    private var isNativeRecursiveWatch = false

    override fun startListen(listener: FileChangesListener) {
        check(!closed.get()) { "WatchServiceFileChangeMonitor is closed" }
        this.listener = listener
        if (!started.compareAndSet(false, true)) return
        require(Files.isDirectory(rootPath)) { "Project directory does not exist: $rootPath" }
        isNativeRecursiveWatch = registerNativeRecursive()
        if (!isNativeRecursiveWatch) registerTree(rootPath)
        val mode = if (isNativeRecursiveWatch) "native-recursive" else "directory-tree"
        val watchKeyCount = synchronized(watchDirectories) { watchDirectories.size }
        logger.debug("WatchService monitoring started, mode=$mode, " +
                "watchKeys=$watchKeyCount, root=$rootPath")
        watchThread = Thread(::watchLoop, "jugg-watch-service").apply {
            isDaemon = true
            start()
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
        val events = arrayOf<WatchEvent.Kind<*>>(ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
        return try {
            val key = rootPath.register(watchService, events, ExtendedWatchEventModifier.FILE_TREE)
            synchronized(watchDirectories) { watchDirectories[key] = rootPath }
            true
        } catch (_: UnsupportedOperationException) {
            false
        }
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
                if (dir == rootPath) throw e
                logger.debug("Read watch directory attributes skipped: $dir", e)
                continue
            }
            if (!attrs.isDirectory) continue
            // Register before scanning children so files created concurrently are never missed.
            val key = try {
                dir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
            } catch (_: ClosedWatchServiceException) {
                return
            } catch (e: IOException) {
                if (dir == rootPath) throw e
                logger.debug("Register watch directory skipped: $dir", e)
                continue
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
                            logger.debug("Read watch child attributes skipped: $normalizedChild", e)
                            continue
                        }
                        when {
                            childAttrs.isDirectory -> pendingDirs.addLast(normalizedChild)
                            emitExistingFiles && childAttrs.isRegularFile -> recordChanged(normalizedChild)
                        }
                    }
                }
            } catch (e: IOException) {
                if (dir == rootPath) throw e
                logger.debug("Scan watch directory skipped: $dir", e)
            } catch (e: DirectoryIteratorException) {
                val cause = e.cause ?: e
                if (dir == rootPath) throw cause
                logger.debug("Iterate watch directory skipped: $dir", cause)
            }
        }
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

    private fun scheduleFlush() {
        if (closed.get()) return
        flushFuture?.cancel(false)
        flushFuture = scheduler.schedule(::flushChanges, debounceMs, TimeUnit.MILLISECONDS)
    }

    private fun flushChanges() {
        val changedFiles: List<File>
        val deletedFiles: List<File>
        synchronized(this) {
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
            synchronized(this) {
                flushFuture?.cancel(false)
                flushFuture = null
            }
            flushChanges()
        } finally {
            scheduler.shutdownNow()
        }
    }

    companion object {
        private val ignoredDirectoryNames = setOf(".git", ".gradle", ".idea", "build")
    }
}
