package com.sickworm.intellij.jugg.gradle.compile

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.RemoteCommandExecutionResult
import com.sickworm.intellij.jugg.compiler.RemoteCommandTargetResolution
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.logger.getInstance
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared executor for running one non-interactive shell command in the configured remote project directory
 * with bounded output capture, timeout cancellation, and SSH secret redaction.
 */
class RemoteCommandExecutor(
    private val logger: Logger,
) {

    fun resolveTarget(options: JuggGradleCompileOptions?): RemoteCommandTargetResolution {
        if (options == null) {
            return RemoteCommandTargetResolution(
                available = false,
                errorMessage = "Jugg run configuration not found",
            )
        }
        if (!options.isRemoteCompile) {
            return RemoteCommandTargetResolution(
                available = false,
                errorMessage = "current run configuration is not remote compile",
            )
        }
        if (options.remoteSshUser.isBlank() || options.remoteSshIp.isBlank() || options.remoteSshPort <= 0) {
            return RemoteCommandTargetResolution(
                available = false,
                errorMessage = "remote SSH user, host, or port is not configured",
            )
        }
        if (!options.syncMode.isRsyncSimple) {
            val localSyncPath = options.localToRemoteSyncPath
            if (localSyncPath.isBlank()) {
                return RemoteCommandTargetResolution(
                    available = false,
                    errorMessage = "local to remote sync path is not configured",
                )
            }
            val projectDir = File(options.projectRootPath)
            val syncDir = File(localSyncPath)
            if (!projectDir.isChild(syncDir) && options.projectRootPath != localSyncPath) {
                return RemoteCommandTargetResolution(
                    available = false,
                    errorMessage = "local to remote sync path ($localSyncPath) must be the parent of project path (${options.projectRootPath})",
                )
            }
        }
        val remoteProjectPath = try {
            options.remoteProjectPath
        } catch (e: Exception) {
            logger.warn("Failed to resolve remote project path for remote-command", e)
            val safeReason = redactSecret(
                e.message ?: "failed to resolve remote project path",
                options.remoteSshPassword,
            )
            return RemoteCommandTargetResolution(
                available = false,
                errorMessage = safeReason,
            )
        }
        return RemoteCommandTargetResolution(
            available = true,
            target = formatTarget(options),
            remoteProjectPath = remoteProjectPath,
        )
    }

    fun execute(
        options: JuggGradleCompileOptions?,
        command: String,
        timeoutSeconds: Int,
    ): RemoteCommandExecutionResult {
        val resolution = resolveTarget(options)
        if (!resolution.available || options == null) {
            return RemoteCommandExecutionResult(
                exitCode = -1,
                timedOut = false,
                target = resolution.target.orEmpty(),
                remoteProjectPath = resolution.remoteProjectPath.orEmpty(),
                errorMessage = resolution.errorMessage ?: "current run configuration is not remote compile",
            )
        }

        val target = resolution.target.orEmpty()
        val remoteProjectPath = resolution.remoteProjectPath.orEmpty()
        val secret = options.remoteSshPassword
        val client = RemoteGradleCompileClient(
            projectDir = File(options.projectRootPath),
            logger = logger.getInstance("RemoteCommandClient"),
        )
        val outputBuffer = BoundedOutputBuffer(MAX_CAPTURED_OUTPUT_CHARS)
        client.terminalOutputListener = object : IGradleCompileClient.TerminalOutputListener {
            override fun onOutput(line: String, isNeedPrint: Boolean) {
                if (isNeedPrint) {
                    outputBuffer.appendLine(line)
                }
            }

            override fun onOutputErr(line: String) {
                outputBuffer.appendLine(line)
            }
        }

        val completed = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "jugg-remote-command-timeout").apply { isDaemon = true }
        }
        val watchdog = scheduler.schedule(
            {
                if (completed.compareAndSet(false, true)) {
                    timedOut.set(true)
                    logger.warn("Remote command timed out after ${timeoutSeconds}s on $target")
                    runCatching { client.cancelAction(true) }
                }
            },
            timeoutSeconds.toLong(),
            TimeUnit.SECONDS,
        )

        val connectTimeoutMs = minOf(
            RemoteGradleCompileClient.REMOTE_COMMAND_CONNECT_TIMEOUT_MS,
            timeoutSeconds * 1000,
        )
        var errorMessage: String? = null
        val exitCode = try {
            client.executeRemoteCommand(
                juggGradleCompileOptions = options,
                command = command,
                allowInteractiveAuth = false,
                connectTimeoutMs = connectTimeoutMs,
            )
        } catch (e: Throwable) {
            logger.warn("Remote command execution failed on $target", e)
            errorMessage = redactSecret(e.message ?: e.javaClass.simpleName, secret)
            IGradleCompileClient.Error.ERROR_FAILED
        } finally {
            completed.set(true)
            watchdog.cancel(false)
            scheduler.shutdownNow()
            try {
                scheduler.awaitTermination(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            try {
                client.dispose()
            } catch (e: Exception) {
                logger.debug("Failed to dispose remote command client", e)
            }
        }

        val resolvedRemoteProjectPath = runCatching { options.remoteProjectPath }
            .getOrDefault(remoteProjectPath)
        val isTimedOut = timedOut.get()
        val capturedOutput = redactSecret(outputBuffer.toString(), secret)
        if (isTimedOut && errorMessage == null) {
            errorMessage = "Remote command timed out after ${timeoutSeconds}s"
        } else if (exitCode < 0 && errorMessage == null) {
            errorMessage = when (exitCode) {
                IGradleCompileClient.Error.ERROR_CANCELED -> "Remote command was canceled"
                IGradleCompileClient.Error.RESULT_CHANNEL_CLOSED -> "Remote SSH channel closed before returning an exit code"
                else -> "Remote command failed to execute (code=$exitCode)"
            }
        }
        return RemoteCommandExecutionResult(
            exitCode = exitCode,
            timedOut = isTimedOut,
            target = target,
            remoteProjectPath = resolvedRemoteProjectPath,
            output = capturedOutput,
            errorMessage = errorMessage,
        )
    }

    private class BoundedOutputBuffer(
        private val maxChars: Int,
    ) {
        private val builder = StringBuilder()
        private var truncated = false

        @Synchronized
        fun appendLine(line: String) {
            if (truncated) {
                return
            }
            val remaining = maxChars - builder.length
            if (remaining <= 0) {
                markTruncated()
                return
            }
            if (builder.isNotEmpty()) {
                builder.append('\n')
            }
            val available = maxChars - builder.length
            if (line.length <= available) {
                builder.append(line)
            } else {
                if (available > 0) {
                    builder.append(line, 0, available)
                }
                markTruncated()
            }
        }

        private fun markTruncated() {
            if (!truncated) {
                truncated = true
                builder.append("\n...[output exceeded capture limit]")
            }
        }

        @Synchronized
        override fun toString(): String = builder.toString()
    }

    companion object {
        private const val MAX_CAPTURED_OUTPUT_CHARS = 512 * 1024
        private const val REDACTED_PLACEHOLDER = "[REDACTED]"

        internal fun formatTarget(options: JuggGradleCompileOptions): String {
            return "${options.remoteSshUser}@${options.remoteSshIp}:${options.remoteSshPort}"
        }

        fun redactSecret(text: String, secret: String): String {
            if (secret.isBlank() || text.isEmpty()) {
                return text
            }
            return text.replace(secret, REDACTED_PLACEHOLDER)
        }
    }
}
