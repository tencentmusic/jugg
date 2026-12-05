package com.sickworm.intellij.jugg.project.runtime

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** A process-lifetime lease, independent of task ownership and project count. */
class JuggProcessLease private constructor(
    private val file: File,
    private val handle: RandomAccessFile,
    private val lock: FileLock,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var failure: Throwable? = null
        try {
            if (lock.isValid) {
                lock.release()
            }
        } catch (e: Throwable) {
            failure = e
        } finally {
            try {
                handle.close()
            } catch (e: Throwable) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            } finally {
                try {
                    file.delete()
                } catch (e: Throwable) {
                    if (failure == null) failure = e else failure.addSuppressed(e)
                } finally {
                    activeLeases.remove(file)
                }
            }
        }
        failure?.let { throw it }
    }

    companion object {
        private data class ActiveLease(
            val type: String,
            val pid: Long,
            val rootCanonicalPath: String,
        )

        // Tracks in-process leases by canonical lock file so liveProcesses never opens/closes a
        // second FD on this process's own inode (closing any FD releases POSIX fcntl locks).
        private val activeLeases = ConcurrentHashMap<File, ActiveLease>()

        fun acquire(type: String, root: File = JuggGlobalPathManager.rootDir): JuggProcessLease {
            require(type == "idea" || type == "standalone")
            val dir = JuggGlobalPathManager.processLeaseDir
            check(dir.isDirectory || dir.mkdirs()) { "Cannot create process lease directory: $dir" }
            val pid = ProcessHandle.current().pid()
            val file = File(dir.canonicalFile, "$pid-${UUID.randomUUID()}.lock")
            val rootCanonicalPath = root.canonicalPath
            activeLeases[file] = ActiveLease(type, pid, rootCanonicalPath)
            var handle: RandomAccessFile? = null
            var lock: FileLock? = null
            try {
                val opened = RandomAccessFile(file, "rw")
                handle = opened
                val acquiredLock = opened.channel.lock(0, 1, false)
                lock = acquiredLock
                // Metadata lives outside the leased byte so Windows permits cross-process reads.
                opened.seek(1)
                opened.write("$type\n$pid\n$rootCanonicalPath".toByteArray(Charsets.UTF_8))
                return JuggProcessLease(file, opened, acquiredLock)
            } catch (e: Throwable) {
                try {
                    if (lock?.isValid == true) lock.release()
                } catch (suppressed: Throwable) {
                    e.addSuppressed(suppressed)
                }
                try {
                    handle?.close()
                } catch (suppressed: Throwable) {
                    e.addSuppressed(suppressed)
                }
                try {
                    file.delete()
                } catch (suppressed: Throwable) {
                    e.addSuppressed(suppressed)
                }
                activeLeases.remove(file)
                throw e
            }
        }

        fun stopStandaloneProcesses(root: File = JuggGlobalPathManager.rootDir) {
            val rootKey = root.canonicalFile
            val processes = ProcessHandle.allProcesses().use { stream ->
                stream.filter { process ->
                    val args = process.info().arguments().orElse(emptyArray())
                    val processRoot = args.firstOrNull { it.startsWith("-Djugg.root.dir=") }
                        ?.substringAfter('=')?.let(::File)
                        ?: JuggGlobalPathManager.preferredRootDir
                    process.pid() != ProcessHandle.current().pid() &&
                        "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap" in args &&
                        processRoot.canonicalFile == rootKey
                }.toArray().map { it as ProcessHandle }
            }
            processes.forEach { it.destroy() }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (processes.any { it.isAlive } && System.nanoTime() < deadline) Thread.sleep(20)
            processes.filter { it.isAlive }.forEach { it.destroyForcibly() }
            processes.forEach { it.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS) }
        }

        fun liveProcesses(type: String, root: File): Set<Long> {
            val dir = JuggGlobalPathManager.processLeaseDir
            val rootCanonicalPath = root.canonicalPath
            val files = if (!dir.exists()) emptyArray() else checkNotNull(dir.listFiles()) { "Cannot list process leases: $dir" }
            return files.filter { it.extension == "lock" }.mapNotNull { file ->
                val active = activeLeases[file.canonicalFile]
                if (active != null) {
                    if (active.type == type && active.rootCanonicalPath == rootCanonicalPath) active.pid else null
                } else {
                    probeExternalLease(file, type, rootCanonicalPath)
                }
            }.toSet()
        }

        private fun probeExternalLease(file: File, type: String, rootCanonicalPath: String): Long? {
            val channel = try {
                FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)
            } catch (_: NoSuchFileException) {
                return null
            }
            return channel.use { ch ->
                val probe = try {
                    ch.tryLock(0, 1, false)
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (probe != null) {
                    probe.release()
                    return@use null
                }
                val size = (ch.size() - 1).coerceAtLeast(0).toInt()
                if (size == 0) return@use null
                val buffer = ByteBuffer.allocate(size)
                var position = 1L
                while (buffer.hasRemaining()) {
                    val read = ch.read(buffer, position)
                    if (read <= 0) break
                    position += read
                }
                val content = buffer.array().copyOf(buffer.position()).toString(Charsets.UTF_8).split('\n')
                if (content.getOrNull(0) == type && content.getOrNull(2) == rootCanonicalPath) {
                    content.getOrNull(1)?.toLongOrNull()
                } else {
                    null
                }
            }
        }
    }
}
