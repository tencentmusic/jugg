package com.sickworm.intellij.jugg.project.runtime

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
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
        private const val STANDALONE_BOOTSTRAP_MAIN = "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap"
        private const val STANDALONE_DAEMON_MAIN = "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt"
        private const val JUGG_ROOT_ARGUMENT = "-Djugg.root.dir="
        private const val STOP_ALL_ARGUMENT = "--stop-all"
        private const val VERIFY_ARGUMENT = "--verify"
        private const val MAX_LEASE_METADATA_BYTES = 64 * 1024L

        private data class ActiveLease(val type: String, val pid: Long, val rootKey: String)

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
            activeLeases[file] = ActiveLease(type, pid, pathKey(root))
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
                    if (suppressed !== e) e.addSuppressed(suppressed)
                } finally {
                    try {
                        handle?.close()
                    } catch (suppressed: Throwable) {
                        if (suppressed !== e) e.addSuppressed(suppressed)
                    } finally {
                        try {
                            file.delete()
                        } catch (suppressed: Throwable) {
                            if (suppressed !== e) e.addSuppressed(suppressed)
                        } finally {
                            activeLeases.remove(file)
                        }
                    }
                }
                throw e
            }
        }

        fun stopStandaloneProcesses(root: File = JuggGlobalPathManager.rootDir): List<Long> {
            val currentPid = ProcessHandle.current().pid()
            val rootKey = pathKey(root)
            val discovered = LinkedHashMap<Long, ProcessHandle>()
            // Primary cross-platform discovery via active process leases (works on Windows where ProcessHandle arguments are empty).
            liveProcesses("standalone", root)
                .filter { it != currentPid }
                .forEach { pid ->
                    ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive }?.let { discovered[pid] = it }
                }
            // Fallback scan for standalone daemons without an active process lease.
            ProcessHandle.allProcesses().use { stream ->
                stream.iterator().asSequence().filter { process ->
                    process.pid() != currentPid && isStandaloneDaemonInfo(process.info(), rootKey)
                }.forEach { process ->
                    discovered.putIfAbsent(process.pid(), process)
                }
            }
            val processes = discovered.values.sortedBy { it.pid() }
            if (processes.isEmpty()) return emptyList()

            val graceful = processes.filter { it.supportsNormalTermination() }
            graceful.forEach { it.destroy() }
            val gracefulDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (graceful.any { it.isAlive } && System.nanoTime() < gracefulDeadline) Thread.sleep(20)
            val survivors = processes.filter { it.isAlive }
            survivors.forEach { it.destroyForcibly() }
            val forceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (survivors.any { it.isAlive } && System.nanoTime() < forceDeadline) Thread.sleep(20)
            check(survivors.none { it.isAlive }) {
                "Failed to stop standalone daemon processes: ${survivors.filter { it.isAlive }.map { it.pid() }}"
            }
            return processes.map { it.pid() }
        }

        fun liveProcesses(type: String, root: File): Set<Long> {
            val dir = JuggGlobalPathManager.processLeaseDir
            val files = if (!dir.exists()) emptyArray() else checkNotNull(dir.listFiles()) { "Cannot list process leases: $dir" }
            val targetRootKey = pathKey(root)
            return files.filter { it.extension == "lock" }.mapNotNull { file ->
                val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
                val active = activeLeases[canonical]
                if (active != null) {
                    // Skip probing own lease files because closing any FD releases POSIX fcntl locks for this process.
                    return@mapNotNull if (active.type == type && active.rootKey == targetRootKey) active.pid else null
                }
                readLiveLeasePid(file, type, targetRootKey)
            }.toSet()
        }

        private fun readLiveLeasePid(file: File, expectedType: String, targetRootKey: String): Long? {
            return try {
                FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                    val probe = try {
                        channel.tryLock(0, 1, false)
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                    if (probe != null) {
                        probe.release()
                        return null
                    }
                    val size = channel.size() - 1L
                    if (size <= 0L || size > MAX_LEASE_METADATA_BYTES) return null
                    val buffer = ByteBuffer.allocate(size.toInt())
                    var position = 1L
                    while (buffer.hasRemaining()) {
                        val read = channel.read(buffer, position)
                        if (read <= 0) break
                        position += read
                    }
                    val content = String(buffer.array(), 0, buffer.position(), Charsets.UTF_8).split('\n')
                    val leaseType = content.getOrNull(0)?.trimEnd('\r')
                    val pid = content.getOrNull(1)?.trimEnd('\r')?.toLongOrNull()
                    val leaseRoot = content.getOrNull(2)?.trimEnd('\r')?.takeIf { it.isNotEmpty() }
                    if (leaseType == expectedType && leaseRoot != null && pathKey(File(leaseRoot)) == targetRootKey) pid else null
                }
            } catch (_: IOException) {
                null
            }
        }

        private fun isStandaloneDaemonInfo(info: ProcessHandle.Info, targetRootKey: String): Boolean {
            val arguments = extractArguments(info)
            val isBootstrap = STANDALONE_BOOTSTRAP_MAIN in arguments
            val isDaemon = STANDALONE_DAEMON_MAIN in arguments
            if (!isBootstrap && !isDaemon) return false
            if (STOP_ALL_ARGUMENT in arguments || VERIFY_ARGUMENT in arguments) return false
            val explicitRoot = arguments.firstOrNull { it.startsWith(JUGG_ROOT_ARGUMENT) }
                ?.substringAfter('=')
                ?.trim('"')
                ?.takeIf { it.isNotBlank() }
                ?.let(::File)
            // Isolated JuggDaemonKt processes configured via JUGG_ROOT_DIR are discovered strictly via JuggProcessLease;
            // only StandaloneBootstrap may fall back to configuredRootDir when -Djugg.root.dir= is omitted.
            val processRoot = explicitRoot ?: if (isBootstrap) JuggGlobalPathManager.configuredRootDir else return false
            return pathKey(processRoot) == targetRootKey
        }

        private fun extractArguments(info: ProcessHandle.Info): List<String> {
            val rawArguments = info.arguments()?.orElse(null)
            if (!rawArguments.isNullOrEmpty()) return rawArguments.toList()
            return tokenizeCommandLine(info.commandLine()?.orElse(null))
        }

        private fun tokenizeCommandLine(commandLine: String?): List<String> {
            if (commandLine.isNullOrBlank()) return emptyList()
            val tokens = mutableListOf<String>()
            val current = StringBuilder()
            var inQuotes = false
            var hasToken = false
            for (ch in commandLine) {
                when {
                    ch == '"' -> {
                        inQuotes = !inQuotes
                        hasToken = true
                    }
                    ch.isWhitespace() && !inQuotes -> {
                        if (hasToken) {
                            tokens += current.toString()
                            current.setLength(0)
                            hasToken = false
                        }
                    }
                    else -> {
                        current.append(ch)
                        hasToken = true
                    }
                }
            }
            if (hasToken) tokens += current.toString()
            return tokens
        }

        private fun pathKey(file: File): String {
            val canonical = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
            return if (osName.contains("mac") || osName.contains("win")) {
                canonical.lowercase(Locale.ROOT)
            } else {
                canonical
            }
        }
    }
}
