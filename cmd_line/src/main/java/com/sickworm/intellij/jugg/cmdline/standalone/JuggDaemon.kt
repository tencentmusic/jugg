package com.sickworm.intellij.jugg.cmdline.standalone

import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerResources
import com.sickworm.intellij.jugg.logger.FileLogger
import com.sickworm.intellij.jugg.logger.LoggerPrintStream
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.runtime.PluginInfoReader
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import kotlin.system.exitProcess

private const val DEFAULT_IDLE_TIMEOUT_MILLIS = 4 * 60 * 60 * 1000L
private const val DEFAULT_IDLE_RECHECK_MILLIS = 60 * 1000L
private const val IDLE_TIMEOUT_PROPERTY = "jugg.daemon.idle.timeout.ms"
private const val IDLE_TIMEOUT_ENV = "JUGG_DAEMON_IDLE_TIMEOUT_MS"
private const val IDLE_RECHECK_PROPERTY = "jugg.daemon.idle.recheck.ms"
private const val IDLE_RECHECK_ENV = "JUGG_DAEMON_IDLE_RECHECK_MS"
private const val STOP_ALL_ARGUMENT = "--stop-all"

/** Hosts standalone project runtimes and the shared MCP HTTP server. */
class JuggDaemon(
    private val runtimeInfo: RuntimeInfo = defaultRuntimeInfo(),
    idleTimeoutMillis: Long = resolveIdleTimeoutMillis(),
    idleRecheckMillis: Long = resolveIdleRecheckMillis(idleTimeoutMillis),
) : AutoCloseable {
    @Volatile
    private var processLease: JuggProcessLease? = null
    private val activity = StandaloneDaemonActivity()
    private val registry = StandaloneProjectRegistry(runtimeInfo, activity)
    private val stopped = AtomicBoolean()
    private val stoppedLatch = CountDownLatch(1)
    private val idleTimer = DaemonIdleTimer(activity, idleTimeoutMillis, idleRecheckMillis, ::close)

    fun start(projectDirs: List<File>): Int {
        return try {
            processLease = JuggProcessLease.acquire("standalone")
            StandaloneDeployerResources.prepare()
            projectDirs.forEach(registry::initialize)
            McpLocalServer.start(idleTimer::recordExternalActivity)
            check(McpLocalServer.isRunning()) { "Failed to start standalone MCP server" }
            idleTimer.start()
            McpLocalServer.getPort()
        } catch (error: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    fun awaitTermination() {
        stoppedLatch.await()
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        val errors = mutableListOf<Throwable>()
        try {
            runCatching { idleTimer.close() }.exceptionOrNull()?.let(errors::add)
            runCatching { McpLocalServer.stop() }.exceptionOrNull()?.let(errors::add)
            runCatching { registry.close() }.exceptionOrNull()?.let(errors::add)
        } finally {
            try {
                val lease = processLease
                processLease = null
                runCatching { lease?.close() }.exceptionOrNull()?.let(errors::add)
            } finally {
                stoppedLatch.countDown()
            }
        }
        if (errors.isNotEmpty()) {
            throw errors.first().also { first -> errors.drop(1).forEach(first::addSuppressed) }
        }
    }

    companion object {
        private fun defaultRuntimeInfo(): RuntimeInfo {
            return RuntimeInfo(
                runtimeType = "standalone",
                runtimeVersion = PluginInfoReader.getPluginVersion(),
                hostVersion = "java-${Runtime.version().feature()}",
                buildTime = PluginInfoReader.getPluginCompileTimestamp(),
            )
        }
    }
}

fun main(args: Array<String>) {
    val exitCode = runStandaloneDaemon(args)
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

internal fun runStandaloneDaemon(args: Array<String>): Int {
    if (isStopAll(args)) {
        val stoppedPids = JuggProcessLease.stopStandaloneProcesses()
        if (stoppedPids.isEmpty()) {
            println("No Jugg standalone Runtime is running.")
        } else {
            println("Stopped all Jugg standalone Runtimes (PID: ${stoppedPids.joinToString(", ")}).")
        }
        return 0
    }
    if (StandaloneInstallSkillsCommand.isInstallSkills(args)) {
        return StandaloneInstallSkillsCommand.execute(args)
    }
    val projectDirs = parseProjectDirs(args)
    val originalOut = System.out
    val originalErr = System.err
    val startupLogger = projectDirs.firstOrNull()?.let { projectDir ->
        val canonicalProjectDir = runCatching { projectDir.canonicalFile }.getOrDefault(projectDir.absoluteFile)
        FileLogger.createStartupLogger(JuggPathManager(canonicalProjectDir).standaloneCliLogDir)
    }
    val startupOut = startupLogger?.let { LoggerPrintStream(it.logger) }
    val startupErr = startupLogger?.let { LoggerPrintStream(it.logger) }
    val startupLoggerDisposed = AtomicBoolean()
    fun disposeStartupLogger() {
        if (startupLogger == null || !startupLoggerDisposed.compareAndSet(false, true)) return
        runCatching { startupOut?.flush() }
        runCatching { startupErr?.flush() }
        System.setOut(originalOut)
        System.setErr(originalErr)
        runCatching { startupLogger.dispose() }
    }
    if (startupOut != null && startupErr != null) {
        System.setOut(startupOut)
        System.setErr(startupErr)
    }
    var daemon: JuggDaemon? = null
    var shutdownHook: Thread? = null
    val shutdownHookFinished = CountDownLatch(1)
    var shutdownHookRegistered = false
    try {
        val createdDaemon = JuggDaemon()
        daemon = createdDaemon
        val hook = Thread({
            try {
                runCatching { createdDaemon.close() }
                disposeStartupLogger()
            } finally {
                shutdownHookFinished.countDown()
            }
        }, "jugg-standalone-shutdown")
        shutdownHook = hook
        Runtime.getRuntime().addShutdownHook(hook)
        shutdownHookRegistered = true

        val port = createdDaemon.start(projectDirs)
        println("Jugg standalone daemon started on port $port")
        createdDaemon.awaitTermination()
    } catch (error: Throwable) {
        if (startupLogger != null) {
            runCatching {
                startupOut?.flush()
                startupErr?.flush()
                startupLogger.logger.log(Level.SEVERE, "Jugg standalone daemon failed", error)
                startupLogger.logger.handlers.forEach { it.flush() }
            }
        }
        throw error
    } finally {
        runCatching { daemon?.close() }
        if (shutdownHookRegistered && shutdownHook != null) {
            val removed = try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook)
                true
            } catch (_: IllegalStateException) {
                false
            }
            if (!removed) {
                runCatching { shutdownHookFinished.await() }
            }
        }
        disposeStartupLogger()
    }
    return 0
}

private fun isStopAll(args: Array<String>): Boolean {
    if (args.size == 1 && args[0] == STOP_ALL_ARGUMENT) return true
    if (args.any { it == STOP_ALL_ARGUMENT }) {
        throw IllegalArgumentException("$STOP_ALL_ARGUMENT does not accept other arguments")
    }
    return false
}

internal fun resolveIdleTimeoutMillis(
    propertyValue: String? = System.getProperty(IDLE_TIMEOUT_PROPERTY),
    envValue: String? = System.getenv(IDLE_TIMEOUT_ENV),
): Long = parsePositiveMillis(
    propertyValue = propertyValue,
    envValue = envValue,
    propertyName = IDLE_TIMEOUT_PROPERTY,
    envName = IDLE_TIMEOUT_ENV,
    defaultValue = DEFAULT_IDLE_TIMEOUT_MILLIS,
)

internal fun resolveIdleRecheckMillis(
    idleTimeoutMillis: Long,
    propertyValue: String? = System.getProperty(IDLE_RECHECK_PROPERTY),
    envValue: String? = System.getenv(IDLE_RECHECK_ENV),
): Long {
    val defaultRecheck = minOf(DEFAULT_IDLE_RECHECK_MILLIS, maxOf(1L, idleTimeoutMillis / 4L))
    return parsePositiveMillis(
        propertyValue = propertyValue,
        envValue = envValue,
        propertyName = IDLE_RECHECK_PROPERTY,
        envName = IDLE_RECHECK_ENV,
        defaultValue = defaultRecheck,
    )
}

private fun parsePositiveMillis(
    propertyValue: String?,
    envValue: String?,
    propertyName: String,
    envName: String,
    defaultValue: Long,
): Long {
    val (sourceName, rawValue) = when {
        !propertyValue.isNullOrBlank() -> propertyName to propertyValue.trim()
        !envValue.isNullOrBlank() -> envName to envValue.trim()
        else -> return defaultValue
    }
    val parsed = rawValue.toLongOrNull()
        ?: throw IllegalArgumentException("Invalid $sourceName value '$rawValue': expected positive integer milliseconds")
    require(parsed > 0L) {
        "Invalid $sourceName value '$rawValue': must be > 0 milliseconds"
    }
    return parsed
}

private fun parseProjectDirs(args: Array<String>): List<File> {
    val projectDirs = mutableListOf<File>()
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when {
            argument == "--project-dir" -> {
                require(index + 1 < args.size) { "--project-dir requires a path" }
                projectDirs += File(args[++index])
            }
            argument.startsWith("--project-dir=") -> projectDirs += File(argument.substringAfter("="))
            else -> throw IllegalArgumentException("Unknown standalone argument: $argument")
        }
        index++
    }
    return projectDirs
}
