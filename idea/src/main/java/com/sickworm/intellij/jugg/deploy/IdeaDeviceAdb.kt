package com.sickworm.intellij.jugg.deploy

import com.android.tools.idea.log.LogWrapper
import com.google.common.base.Charsets
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkReader
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.deploy.run.utils.AdbTransientOffline
import com.sickworm.intellij.jugg.deploy.run.utils.AdbTransientOfflineException
import com.sickworm.intellij.jugg.gradle.compile.CmdExecutor
import com.sickworm.intellij.jugg.gradle.compile.SimpleSshCommand
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.deploy.api.IDevice
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

class IdeaDeviceAdb(
    private val juggDevice: IDevice,
    ideaLoggerArg: Logger,
) : IDeviceAdb {

    private val device = juggDevice.toStudioDevice()

    private val logger = ideaLoggerArg.getInstance("IdeaDeviceAdb")

    override val displayName: String
        get() = device.getProperty("ro.product.manufacturer") + " " + device.getProperty("ro.product.model")

    override val api: Int
        get() = device.version.apiLevel

    override val serial: String
        get() = device.serialNumber

    override val isOnline: Boolean
        get() = device.isOnline

    private val loggerWrapper = LogWrapper(logger).also {
        it.alwaysLogAsDebug(true)
        it.allowVerbose(true)
    }
    private val adbClient = IdeaDeviceAdbClient(juggDevice, loggerWrapper)

    override fun execAdbShellCmd(cmd: String): String {
        synchronized(IdeaDeviceAdb::class.java) {
            return execAdbShellCmd(cmd, retryCount = 0)
        }
    }

    override fun execAdbShellScript(cmd: String): String {
        synchronized(IdeaDeviceAdb::class.java) {
            logger.debug("adb script in: sh -c '...'")
            // Escape single quotes and wrap with sh -c to support shell syntax (pipes, background processes, variables, etc.).
            val escaped = cmd.replace("'", "'\\''")
            return execAdbShellCmd("sh -c '$escaped'", retryCount = 0)
        }
    }

    override fun execAdbShellScriptNoFallback(cmd: String): String {
        synchronized(IdeaDeviceAdb::class.java) {
            logger.debug("adb script(no fallback) in: sh -c '...'")
            val escaped = cmd.replace("'", "'\\''")
            return invokeAdbShellCmd("sh -c '$escaped'", NO_FALLBACK_OUTPUT_TIMEOUT_SECONDS)
        }
    }

    override fun isAdbTransportReady(): Boolean {
        return isAdbCliTransportReady() || (device.isOnline && isRawShellReady())
    }

    private fun isAdbCliTransportReady(): Boolean {
        return try {
            val adbBin = AdbCmdHelper.findAdbExecutablePath()
            if (AdbCliShellExecutor.getState(adbBin, serial) != "device") return false
            AdbCliShellExecutor.exec(adbBin, serial, "true", timeoutMillis = 5_000L)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun requestRootAdbd(): Boolean {
        synchronized(IdeaDeviceAdb::class.java) {
            val adbBin = AdbCmdHelper.findAdbExecutablePath()
            val output = AdbCliRootExecutor.request(adbBin, serial)
            logger.debug("adb root out: ${output.ifBlank { "(empty)" }}")
            return AdbCliRootExecutor.waitForDevice(adbBin, serial)
        }
    }

    /**
     * Runs [cmd] and delivers each output line to [lineConsumer] as it arrives.
     * Respects [cancelSignal]: when it returns true the receiver is closed promptly.
     * Uses ddmlib [IDevice.executeShellCommand] with a custom [IShellOutputReceiver].
     */
    override fun execAdbShellCmdStreaming(
        cmd: String,
        lineConsumer: (String) -> Unit,
        cancelSignal: () -> Boolean,
    ): Int {
        logger.info("adb streaming in: $cmd")
        var exitCode = 0
        val receiver = object : com.android.ddmlib.IShellOutputReceiver {
            private val buffer = ByteArrayOutputStream()

            override fun addOutput(data: ByteArray, offset: Int, length: Int) {
                val end = offset + length
                var lineStart = offset
                for (index in offset until end) {
                    if (data[index] != '\n'.code.toByte()) continue
                    buffer.write(data, lineStart, index - lineStart)
                    emitLine()
                    lineStart = index + 1
                }
                buffer.write(data, lineStart, end - lineStart)
            }

            override fun flush() {
                // Emit any remaining partial line.
                if (buffer.size() > 0) {
                    emitLine()
                }
            }

            private fun emitLine() {
                lineConsumer(buffer.toString(Charsets.UTF_8).trimEnd('\r'))
                buffer.reset()
            }

            override fun isCancelled(): Boolean = cancelSignal()
        }

        try {
            // Use a long timeout (1 hour) – the test suite itself governs duration.
            device.executeShellCommand(cmd, receiver, 3600L, TimeUnit.SECONDS)
        } catch (e: Exception) {
            if (isExpectedStreamingStop(e, cancelSignal)) {
                logger.debug("execAdbShellCmdStreaming stopped: $cmd", e)
            } else {
                logger.warn("execAdbShellCmdStreaming failed: $cmd", e)
            }
            exitCode = -1
        }
        return exitCode
    }

    private fun execAdbShellCmd(cmd: String, retryCount: Int): String {
        try {
            return invokeAdbShellCmd(cmd)
        } catch (e: Exception) {
            logger.debug("invoke execAdbShellCmd failed, retry count $retryCount ", e)
            if (AdbTransientOffline.isOffline(e)) {
                if (retryCount == 0 && waitAdbTransportReady(cmd)) {
                    return execAdbShellCmd(cmd, retryCount = 1)
                }
                throw AdbTransientOffline.toException("adb shell $cmd", e)
            }
            // java.nio.channels.InterruptedByTimeoutException
            // com.android.ddmlib.TimeoutException
            val timeoutException = listOf("InterruptedByTimeoutException", "TimeoutException")
            // java.net.ConnectException
            // java.net.SocketException
            val connectException = listOf("SocketException", "ConnectException")

            val exceptionName = e::class.java.simpleName
            if (exceptionName in timeoutException) {
                if (retryCount == 0) {
                    logger.warn("Got ADB timeout, retry after restart adb.")
                    killAdbProcess()
                    Thread.sleep(2000)
                    return execAdbShellCmd(cmd, retryCount = 1)
                }
            } else if (exceptionName in connectException) {
                logger.debug("ADB can not connect, try retry")
                if (retryCount == 0) {
                    killAdbProcess()
                }
                if (retryCount < 8) {
                    Thread.sleep(2000)
                    return execAdbShellCmd(cmd, retryCount = retryCount + 1)
                }
            }
            logger.warn("invoke execAdbShellCmd failed, fallback to adb cli", e)
            return try {
                execAdbShellCmdByCli(cmd)
            } catch (offline: AdbTransientOfflineException) {
                if (retryCount == 0 && waitAdbTransportReady(cmd)) {
                    return execAdbShellCmd(cmd, retryCount = 1)
                }
                throw offline
            }
        }
    }

    private fun invokeAdbShellCmd(
        cmd: String,
        outputTimeoutSeconds: Long = DEFAULT_OUTPUT_TIMEOUT_SECONDS,
    ): String {
        val cmdList = cmd.splitIgnoringQuotes()
        logger.debug("adb in:  adb shell $cmd")
        logger.debug("adb in:  cmd splits to : $cmdList")
        val response = adbClient.shell(
            cmdList.toTypedArray(),
            timeout = outputTimeoutSeconds,
            timeUnit = TimeUnit.SECONDS,
        )
        if (response.isNotEmpty()) {
            val extraMsg = String(response, Charsets.UTF_8).trim { it <= ' ' }
            val logMsg = if (extraMsg.length > 200) {
                extraMsg.substringBefore('\n') + "...(additional lines ${extraMsg.lines().size - 1})"
            } else {
                extraMsg
            }
            logger.debug("adb out: $logMsg")
            return extraMsg
        }
        logger.debug("adb out: (empty)")
        return ""
    }

    private fun waitAdbTransportReady(cmd: String): Boolean {
        return AdbTransientOffline.waitForAdbTransport(
            phase = "adb shell $cmd",
            adb = this,
        ) {
            logger.warn(it)
        }
    }

    private fun isRawShellReady(): Boolean {
        return try {
            adbClient.shell(arrayOf("true"), timeout = 5L, timeUnit = TimeUnit.SECONDS)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun execAdbShellCmdByCli(cmd: String): String {
        val adbBin = AdbCmdHelper.findAdbExecutablePath()
        val merged = AdbCliShellExecutor.exec(adbBin, serial, cmd)
        logger.debug("adb(cli) out: $merged")
        if (AdbTransientOffline.isOfflineMessage(merged)) {
            throw AdbTransientOfflineException("ADB device offline during adb cli shell $cmd: $merged")
        }
        return merged
    }

    private fun killAdbProcess() {
        logger.debug("killAdbProcess in")
        val cmdString = if (isWindows) {
            "taskkill /F /IM adb.exe"
        } else {
            "killall adb"
        }
        val cmd = SimpleSshCommand(cmdString, logger.getInstance("IdeaDeviceAdb_CMD"))
        val exitCode = CmdExecutor(logger, isLogAllDebug = true).invoke(cmd)
        logger.debug("killAdbProcess exitCode: $exitCode")
    }

    @Synchronized
    override fun push(from: File, to: String): Boolean {
        return try {
            adbClient.push(from.path, to)
        } catch (e: Exception) {
            logger.warn("adb push failed, from: $from, to: $to", e)
            false
        }
    }

    @Synchronized
    override fun pull(from: String, to: File): Boolean {
        return try {
            to.parentFile?.mkdirs()
            device.pullFile(from, to.path)
            true
        } catch (e: Exception) {
            logger.warn("adb pull by ddmlib failed, fallback to adb cli. from: $from, to: $to", e)
            try {
                val adbBin = AdbCmdHelper.findAdbExecutablePath()
                val process = Runtime.getRuntime().exec(arrayOf(adbBin, "-s", serial, "pull", from, to.path))
                process.waitFor()
                process.exitValue() == 0
            } catch (e2: Exception) {
                logger.warn("adb pull fallback failed, from: $from, to: $to", e2)
                false
            }
        }
    }

    override fun getDefaultLaunchActivity(apkFile: File): String? {
        return ApkReader(apkFile, logger).getDefaultActivity()
    }

    override fun getHomeActivity(apkFile: File): String? {
        return ApkReader(apkFile, logger).getHomeActivity()
    }

    override fun getArch(packageName: String): String {
        try {
            val pids = adbClient.getPids(packageName)
            val arch = adbClient.getArch(pids)
            return arch.name
        } catch (e: Exception) {
            // e.g. HarmonyOS. Let outside decide which arch to use
            logger.debug("getArch failed $e")
            return "ARCH_UNKNOWN"
        }
    }

    override fun getPids(packageName: String): List<Int> {
        return adbClient.getPids(packageName)
    }

    override fun getProperty(name: String): String? {
        return device.getProperty(name)
    }

    companion object {

        private const val DEFAULT_OUTPUT_TIMEOUT_SECONDS = 5L

        // Mutating scripts cannot be retried and may copy multi-gigabyte files without producing output.
        private const val NO_FALLBACK_OUTPUT_TIMEOUT_SECONDS = 5 * 60L

        /**
         * Split the string into a list of strings, handling quotes and escapes.
         *
         * input: run-as com.example.myapplication "mkdir abc && ls abc"
         * output: [run-as, com.example.myapplication, mkdir abc && ls abc]
         */
        internal fun String.splitIgnoringQuotes(): List<String> {
            val result = mutableListOf<String>()
            val sb = StringBuilder()
            var isInQuotes = false
            var isLastCharEscaping = false

            for (currentChar in this) {
                if (currentChar == '\"' || currentChar == '\'') {
                    if (!isLastCharEscaping) {
                        isInQuotes = !isInQuotes
                    }
                }

                if (currentChar == ' ' && !isInQuotes) {
                    if (sb.isNotEmpty()) {
                        result.add(sb.toString())
                        sb.clear()
                    }
                } else {
                    sb.append(currentChar)
                }

                if (currentChar == '\\') {
                    isLastCharEscaping = !isLastCharEscaping
                } else {
                    isLastCharEscaping = false
                }
            }

            if (sb.isNotEmpty()) {
                if (sb.length >= 2 && sb.startsWith("\"") && sb.endsWith("\"")) {
                    val striped = sb.substring(1, sb.length - 1)
                    result.add(striped)
                } else {
                    result.add(sb.toString())
                }
            }

            return result
        }
    }
}

internal fun isExpectedStreamingStop(error: Throwable, cancelSignal: () -> Boolean): Boolean {
    if (runCatching { cancelSignal() }.getOrDefault(false)) {
        return true
    }
    return error.causeChain().any { cause ->
        cause is InterruptedException ||
            cause is InterruptedIOException ||
            cause.message?.contains("Operation interrupted", ignoreCase = true) == true
    }
}

private fun Throwable.causeChain(): Sequence<Throwable> = sequence {
    var current: Throwable? = this@causeChain
    while (current != null) {
        yield(current)
        current = current.cause
    }
}

fun AdbCmdHelper(device: IDevice, logger: Logger): AdbCmdHelper {
    return AdbCmdHelper(IdeaDeviceAdb(device, logger), logger)
}

/**
 * Executes adb shell through the adb binary with a hard timeout for fallback paths.
 */
internal object AdbCliShellExecutor {
    private const val DEFAULT_TIMEOUT_MILLIS = 10_000L

    fun getState(
        adbBin: String,
        serial: String,
        timeoutMillis: Long = 5_000L,
    ): String {
        val process = Runtime.getRuntime().exec(arrayOf(adbBin, "-s", serial, "get-state"))
        val completed = try {
            process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("adb cli get-state interrupted: adb -s $serial get-state", e)
        }
        if (!completed) {
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
            throw IOException("adb cli get-state timed out after ${timeoutMillis}ms: adb -s $serial get-state")
        }
        if (process.exitValue() != 0) {
            val errorOutput = String(process.errorStream.readAllBytes()).trim()
            throw IOException(errorOutput.ifEmpty { "adb get-state failed with exit ${process.exitValue()}" })
        }
        return String(process.inputStream.readAllBytes()).trim()
    }

    fun exec(
        adbBin: String,
        serial: String,
        cmd: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): String {
        val process = Runtime.getRuntime().exec(arrayOf(adbBin, "-s", serial, "shell", cmd))
        val completed = try {
            process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("adb cli shell interrupted: adb -s $serial shell $cmd", e)
        }
        if (!completed) {
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
            throw IOException("adb cli shell timed out after ${timeoutMillis}ms: adb -s $serial shell $cmd")
        }

        val normalOutput = String(process.inputStream.readAllBytes())
        val errorOutput = String(process.errorStream.readAllBytes())
        return mergeOutput(normalOutput, errorOutput)
    }

    private fun mergeOutput(normalOutput: String, errorOutput: String): String {
        return buildString {
            append(normalOutput)
            if (errorOutput.isNotEmpty()) {
                if (normalOutput.isNotEmpty()) {
                    append("\n")
                }
                append(errorOutput)
            }
        }.trim()
    }
}

/**
 * Runs the host-side adb root command and waits for the selected device to reconnect.
 */
internal object AdbCliRootExecutor {
    private const val REQUEST_TIMEOUT_MILLIS = 10_000L
    private const val RECONNECT_TIMEOUT_MILLIS = 20_000L
    private const val RECONNECT_INTERVAL_MILLIS = 250L

    fun request(adbBin: String, serial: String): String {
        val process = ProcessBuilder(adbBin, "-s", serial, "root")
            .redirectErrorStream(true)
            .start()
        val completed = try {
            process.waitFor(REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("adb root interrupted for $serial", e)
        }
        if (!completed) {
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
            throw IOException("adb root timed out after ${REQUEST_TIMEOUT_MILLIS}ms for $serial")
        }
        return process.inputStream.bufferedReader().readText().trim()
    }

    fun waitForDevice(adbBin: String, serial: String): Boolean {
        val deadline = System.currentTimeMillis() + RECONNECT_TIMEOUT_MILLIS
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching { AdbCliShellExecutor.getState(adbBin, serial) }.getOrDefault("")
            if (state == "device") {
                return true
            }
            try {
                Thread.sleep(RECONNECT_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Waiting for adb root reconnect interrupted for $serial", e)
            }
        }
        return false
    }
}
