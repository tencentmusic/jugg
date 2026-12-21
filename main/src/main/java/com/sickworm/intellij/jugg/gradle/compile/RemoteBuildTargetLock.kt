package com.sickworm.intellij.jugg.gradle.compile

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.project.runtime.CompileCacheCopier
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serializes concurrent remote Gradle sync/build/fetch operations targeting overlapping remote
 * directories across threads, hot-update ClassLoaders, and JVM processes on this machine.
 *
 * Locking hierarchy prevents both sibling collisions and parent/child sync overlap:
 * - Project-scoped modes (`rsync_simple` or `!isSyncAllProjects`) acquire a shared lock on
 *   `finalRemoteSyncPath` and an exclusive lock on the effective sync root (`remoteProjectPath`
 *   for `rsync_simple`, `remoteSyncRootPath` for `rsync`/`ift`). Distinct projects under the same
 *   remote root run concurrently.
 * - Full-workspace sync (`!rsync_simple && isSyncAllProjects`) acquires an exclusive lock on
 *   `finalRemoteSyncPath`, serializing against any project-scoped operation under that root.
 *
 * Leases are not bound to the acquiring thread so IDEA's async post-compile classpath fetch can
 * safely release a lease acquired on the compile thread.
 */
internal object RemoteBuildTargetLock {

    private const val POLL_INTERVAL_MS = 250L
    private const val JVM_LOCKS_PROP_KEY = "com.sickworm.intellij.jugg.remoteBuildTargetLocks.v2"

    internal data class LockSpec(
        val lockKey: String,
        val shared: Boolean,
        val targetDescription: String,
    )

    internal class Lease(
        val signature: List<LockSpec>,
        private val releaseAction: () -> Unit,
    ) : AutoCloseable {
        private val released = AtomicBoolean(false)

        override fun close() {
            if (released.compareAndSet(false, true)) {
                releaseAction()
            }
        }
    }

    internal fun computeLockKey(
        remoteSshUser: String,
        remoteSshIp: String,
        remoteSshPort: Int,
        remotePath: String,
    ): String {
        val normalizedPath = normalizeRemotePath(remotePath)
        val raw = "${remoteSshUser.trim()}@${remoteSshIp.trim()}:$remoteSshPort:$normalizedPath"
        return CompileCacheCopier.sha256String(raw).take(16)
    }

    internal fun resolveLockSpecs(options: JuggGradleCompileOptions): List<LockSpec> {
        val syncRootPath = normalizeRemotePath(options.finalRemoteSyncPath)
        val effectiveTargetPath = normalizeRemotePath(
            if (options.syncMode.isRsyncSimple) {
                options.remoteProjectPath
            } else {
                options.remoteSyncRootPath
            },
        )
        val rootKey = computeLockKey(
            options.remoteSshUser,
            options.remoteSshIp,
            options.remoteSshPort,
            syncRootPath,
        )
        if (effectiveTargetPath == syncRootPath || effectiveTargetPath.isEmpty()) {
            return listOf(
                LockSpec(
                    lockKey = rootKey,
                    shared = false,
                    targetDescription = "${options.remoteSshIp}:$syncRootPath",
                ),
            )
        }
        val targetKey = computeLockKey(
            options.remoteSshUser,
            options.remoteSshIp,
            options.remoteSshPort,
            effectiveTargetPath,
        )
        return listOf(
            LockSpec(
                lockKey = rootKey,
                shared = true,
                targetDescription = "${options.remoteSshIp}:$syncRootPath",
            ),
            LockSpec(
                lockKey = targetKey,
                shared = false,
                targetDescription = "${options.remoteSshIp}:$effectiveTargetPath",
            ),
        )
    }

    fun acquire(
        options: JuggGradleCompileOptions,
        isCanceled: () -> Boolean,
        logger: Logger,
        locksDir: File = JuggGlobalPathManager.globalLockFile.parentFile,
        onWaiting: (() -> Unit)? = null,
    ): Lease? {
        return acquireSpecs(
            specs = resolveLockSpecs(options),
            isCanceled = isCanceled,
            logger = logger,
            locksDir = locksDir,
            onWaiting = onWaiting,
        )
    }

    fun <T> withLock(
        options: JuggGradleCompileOptions,
        isCanceled: () -> Boolean,
        logger: Logger,
        locksDir: File = JuggGlobalPathManager.globalLockFile.parentFile,
        onWaiting: (() -> Unit)? = null,
        action: () -> T,
    ): T? {
        val lease = acquire(options, isCanceled, logger, locksDir, onWaiting) ?: return null
        return lease.use { action() }
    }

    internal fun <T> withLockByKey(
        lockKey: String,
        targetDescription: String,
        isCanceled: () -> Boolean,
        logger: Logger,
        locksDir: File = JuggGlobalPathManager.globalLockFile.parentFile,
        shared: Boolean = false,
        onWaiting: (() -> Unit)? = null,
        action: () -> T,
    ): T? {
        val lease = acquireSpecs(
            specs = listOf(LockSpec(lockKey, shared, targetDescription)),
            isCanceled = isCanceled,
            logger = logger,
            locksDir = locksDir,
            onWaiting = onWaiting,
        ) ?: return null
        return lease.use { action() }
    }

    internal fun acquireSpecs(
        specs: List<LockSpec>,
        isCanceled: () -> Boolean,
        logger: Logger,
        locksDir: File = JuggGlobalPathManager.globalLockFile.parentFile,
        onWaiting: (() -> Unit)? = null,
    ): Lease? {
        if (isCanceled()) return null
        val acquiredReleasers = mutableListOf<() -> Unit>()
        var loggedWaiting = false
        try {
            for (spec in specs) {
                val releaser = acquireSingle(
                    spec = spec,
                    isCanceled = isCanceled,
                    logger = logger,
                    locksDir = locksDir,
                    onFirstWait = {
                        if (!loggedWaiting) {
                            loggedWaiting = true
                            logger.info("Waiting for remote build directory lock (${spec.targetDescription})...")
                            onWaiting?.invoke()
                        }
                    },
                ) ?: run {
                    acquiredReleasers.asReversed().forEach { runCatching(it) }
                    return null
                }
                acquiredReleasers += releaser
            }
            return Lease(specs) {
                acquiredReleasers.asReversed().forEach { runCatching(it) }
            }
        } catch (t: Throwable) {
            acquiredReleasers.asReversed().forEach { runCatching(it) }
            throw t
        }
    }

    /**
     * Acquires one non-thread-bound shared or exclusive lock backed by a single JVM-wide
     * [FileChannel]/[FileLock] per lock file path, preventing POSIX `fcntl` premature release
     * across threads and hot-update ClassLoaders.
     */
    private fun acquireSingle(
        spec: LockSpec,
        isCanceled: () -> Boolean,
        logger: Logger,
        locksDir: File,
        onFirstWait: () -> Unit,
    ): (() -> Unit)? {
        val lockFile = File(locksDir, "remote_${spec.lockKey}.lock").absoluteFile.normalize()
        val stateKey = runCatching { lockFile.canonicalPath }.getOrElse { lockFile.path }
        val entry = sharedLockEntries().computeIfAbsent(stateKey) {
            // Bootstrap-JDK-only layout so hot-update ClassLoaders share the exact same state:
            // [0]=monitor Object, [1]=IntArray(readers, writers, waitingWriters),
            // [2]=FileChannel?, [3]=FileLock?, [4]=Boolean(isShared)
            arrayOf<Any?>(Any(), IntArray(3), null, null, false)
        }
        val monitor = entry[0] as Any
        val counts = entry[1] as IntArray
        var registeredWaitingWriter = false

        try {
            while (true) {
                if (isCanceled()) return null
                var needExternalPollSleep = false
                synchronized(monitor) {
                    if (isCanceled()) return null
                    if (!spec.shared && !registeredWaitingWriter) {
                        counts[2]++
                        registeredWaitingWriter = true
                    }
                    if (spec.shared) {
                        if (counts[1] == 0 && counts[2] == 0) {
                            if (counts[0] > 0) {
                                counts[0]++
                                return { releaseSingle(entry, shared = true) }
                            }
                            val filePair = tryAcquireFileLock(lockFile, shared = true, logger = logger)
                            if (filePair != null) {
                                entry[2] = filePair.first
                                entry[3] = filePair.second
                                entry[4] = true
                                counts[0] = 1
                                return { releaseSingle(entry, shared = true) }
                            }
                            needExternalPollSleep = true
                        }
                    } else {
                        if (counts[0] == 0 && counts[1] == 0) {
                            val filePair = tryAcquireFileLock(lockFile, shared = false, logger = logger)
                            if (filePair != null) {
                                entry[2] = filePair.first
                                entry[3] = filePair.second
                                entry[4] = false
                                counts[1] = 1
                                if (registeredWaitingWriter) {
                                    counts[2] = (counts[2] - 1).coerceAtLeast(0)
                                    registeredWaitingWriter = false
                                }
                                return { releaseSingle(entry, shared = false) }
                            }
                            needExternalPollSleep = true
                        }
                    }

                    onFirstWait()
                    if (!needExternalPollSleep) {
                        try {
                            (monitor as Object).wait(POLL_INTERVAL_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return null
                        }
                    }
                }
                if (needExternalPollSleep) {
                    try {
                        Thread.sleep(POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
        } finally {
            if (registeredWaitingWriter) {
                synchronized(monitor) {
                    counts[2] = (counts[2] - 1).coerceAtLeast(0)
                    (monitor as Object).notifyAll()
                }
            }
        }
    }

    private fun releaseSingle(entry: Array<Any?>, shared: Boolean) {
        val monitor = entry[0] as Any
        val counts = entry[1] as IntArray
        synchronized(monitor) {
            if (shared) {
                counts[0] = (counts[0] - 1).coerceAtLeast(0)
            } else {
                counts[1] = (counts[1] - 1).coerceAtLeast(0)
            }
            if (counts[0] == 0 && counts[1] == 0) {
                val fileLock = entry[3] as? FileLock
                val channel = entry[2] as? FileChannel
                entry[3] = null
                entry[2] = null
                runCatching { fileLock?.release() }
                runCatching { channel?.close() }
            }
            (monitor as Object).notifyAll()
        }
    }

    private fun tryAcquireFileLock(
        lockFile: File,
        shared: Boolean,
        logger: Logger,
    ): Pair<FileChannel, FileLock>? {
        lockFile.parentFile?.mkdirs()
        var channel: FileChannel? = null
        return try {
            channel = FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            )
            val lock = try {
                channel.tryLock(0L, Long.MAX_VALUE, shared)
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock != null) {
                channel to lock
            } else {
                runCatching { channel.close() }
                null
            }
        } catch (e: Exception) {
            runCatching { channel?.close() }
            logger.debug("Acquire remote target file lock failed for ${lockFile.path}: ${e.message}")
            null
        }
    }

    private fun normalizeRemotePath(remotePath: String): String {
        val normalized = remotePath.trim().replace('\\', '/').trimEnd('/')
        return if (normalized.isEmpty() && remotePath.trim().startsWith("/")) "/" else normalized
    }

    @Suppress("UNCHECKED_CAST")
    private fun sharedLockEntries(): ConcurrentHashMap<String, Array<Any?>> {
        val props = System.getProperties()
        synchronized(props) {
            val existing = props[JVM_LOCKS_PROP_KEY] as? ConcurrentHashMap<String, Array<Any?>>
            if (existing != null) return existing
            return ConcurrentHashMap<String, Array<Any?>>().also {
                props[JVM_LOCKS_PROP_KEY] = it
            }
        }
    }
}
