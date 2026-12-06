package com.sickworm.intellij.jugg.gradle.compile

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.JuggException
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.util.stream.Collectors


/**
 * CmdExecutor runs shell/expect commands for Gradle and SSH flows, streams filtered output
 * to logger/listeners, and supports cancellation via [release].
 */
class CmdExecutor(
    private val logger: Logger,
    /** only use to print to other place e.g. running terminal */
    var terminalOutputListener: IGradleCompileClient.TerminalOutputListener = IGradleCompileClient.TerminalOutputListener.IDLE,
    private val isLogAllDebug: Boolean = false,
    private val debugLogFilter: ((String) -> Boolean)? = null,
) {

    // for old custom compiler
    constructor(
        logger: Logger,
        terminalOutputListener: IGradleCompileClient.TerminalOutputListener = IGradleCompileClient.TerminalOutputListener.IDLE,
        debugLogFilter: ((String) -> Boolean)? = null,
    ) : this (logger, terminalOutputListener, false, debugLogFilter)

    @Volatile
    private var currentRunningProcess: Process? = null
    private val processLock = Any()
    private var isInvokePending = false
    private var isPendingReleaseRequested = false
    @Volatile
    private var isDirectProcessCanceled = false

    /** Executes native argv and uses the actual exit status instead of shell markers. */
    internal fun invokeProcess(
        arguments: List<String>,
        environment: Map<String, String> = emptyMap(),
        outputCollector: MutableList<String>? = null,
        quietOnSuccess: Boolean = false,
    ): Int {
        val diagnostics = NativeProcessDiagnostics(logger, arguments)
        val process = synchronized(processLock) {
            if (isInvokePending && isPendingReleaseRequested) {
                isInvokePending = false
                isPendingReleaseRequested = false
                return IGradleCompileClient.Error.ERROR_CANCELED
            }
            isDirectProcessCanceled = false
            try {
                diagnostics.starting()
                ProcessBuilder(arguments).apply { environment().putAll(environment) }
                    .start().also {
                        currentRunningProcess = it
                        diagnostics.started(it)
                    }
            } catch (exception: Exception) {
                diagnostics.failed(exception)
                throw exception
            } finally {
                isInvokePending = false
                isPendingReleaseRequested = false
            }
        }
        val outputFailure = java.util.concurrent.atomic.AtomicReference<Exception>()
        val pendingOutput = if (quietOnSuccess) java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>()) else null
        var succeeded = false
        val stderr = readProcessOutput(process.errorStream, outputCollector, true, outputFailure, pendingOutput)
        try {
            process.outputStream.close()
            readProcessOutput(process.inputStream, outputCollector, false, outputFailure, pendingOutput).join()
            val result = process.waitFor()
            stderr.join()
            diagnostics.finished(result, isDirectProcessCanceled)
            if (!isDirectProcessCanceled) outputFailure.get()?.let { throw it }
            succeeded = result == 0 && !isDirectProcessCanceled
            return if (isDirectProcessCanceled) IGradleCompileClient.Error.ERROR_CANCELED else result
        } catch (exception: Exception) {
            diagnostics.failed(exception)
            throw exception
        } finally {
            if (process.isAlive) destroyProcessTree(process)
            synchronized(processLock) {
                if (currentRunningProcess === process) currentRunningProcess = null
            }
            if (!succeeded && pendingOutput != null) synchronized(pendingOutput) {
                pendingOutput.forEach { (line, isError) ->
                    if (isError) printToStreamError(line) else printToStream(line)
                }
            }
        }
    }

    private fun readProcessOutput(
        stream: java.io.InputStream,
        collector: MutableList<String>?,
        isError: Boolean,
        failure: java.util.concurrent.atomic.AtomicReference<Exception>,
        pendingOutput: MutableList<Pair<String, Boolean>>?,
    ): Thread = kotlin.concurrent.thread(name = "Jugg native process output") {
        val reader = ProcessOutputReader(stream, isWindows)
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (collector != null) synchronized(collector) { collector.add(line) }
                if (pendingOutput != null) pendingOutput.add(line to isError)
                else if (isError) printToStreamError(line) else printToStream(line)
            }
        } catch (exception: Exception) {
            failure.compareAndSet(null, exception)
        } finally {
            reader.close()
        }
    }

    /** Opens a cancellation window before the process is created. The next [invoke] consumes it. */
    fun prepareForInvoke() {
        synchronized(processLock) {
            isInvokePending = true
            isPendingReleaseRequested = false
        }
    }

    fun invoke(
        command: ISshCommand,
        envArray: List<String>? = null,
        outputCollector: MutableList<String>? = null,
    ): Int = invoke(command, envArray, outputCollector, null)

    fun invoke(
        command: ISshCommand,
        envArray: List<String>?,
        outputCollector: MutableList<String>?,
        workingDir: File?,
    ): Int {
        val printSafeCommand = command.getPrintSafeCommand(isNeedSetChineseLanguage = false, isWindows = isWindows)
        logger.debug("CmdExecutor invoke command: $printSafeCommand")

        val commandString = command.getCommand(isNeedSetChineseLanguage = false, isWindows = isWindows)
        val sshLoginPassword = if (command is RsyncCommand && command.isNeedEnterPassword()) command.password else null
        val commands = if (sshLoginPassword != null) {
            if (isWindows) {
                throw JuggException.rSyncNotSupportsWindows()
            }
            buildExpectCommand(commandString, sshLoginPassword)
        } else if (isWindows) {
            arrayOf("cmd.exe", "/c", commandString)
        } else {
            arrayOf("/bin/bash", "-c", commandString)
        }

        val process = synchronized(processLock) {
            if (isInvokePending && isPendingReleaseRequested) {
                isInvokePending = false
                isPendingReleaseRequested = false
                return@synchronized null
            }
            try {
                // Pass null for an empty env list so Runtime.exec inherits the parent environment
                // instead of launching the child process with an empty environment.
                Runtime.getRuntime().exec(
                    commands,
                    envArray?.takeIf { it.isNotEmpty() }?.toTypedArray(),
                    workingDir,
                ).also { currentRunningProcess = it }
            } finally {
                isInvokePending = false
                isPendingReleaseRequested = false
            }
        } ?: return IGradleCompileClient.Error.ERROR_CANCELED

        val commander = PrintStream(process.outputStream, false)
        val errorPrintThread = object : Thread() {
            override fun run() {
                val reader = ProcessOutputReader(process.errorStream, isWindows)
                while (!isInterrupted) {
                    try {
                        val line = reader.readLine()
                        if (line != null) {
                            if (line.isNotEmpty()) {
                                outputCollector?.add(line)
                                if (command.isCanOutput(line, isError = true)) {
                                    if (isLogAllDebug) {
                                        printToStream(line)
                                    } else {
                                        printToStreamError(line)
                                    }
                                } else {
                                    terminalOutputListener.onOutput(line, isNeedPrint = false)
                                }
                            }
                        }
                    } catch (e: IOException) {
                        // java.io.IOException: Stream closed
                        break
                    }
                }
            }
        }
        errorPrintThread.start()

        var isShouldBreak = false
        var timeOutJob: Job? = null
        val reader = ProcessOutputReader(process.inputStream, isWindows)
        var result: Int = IGradleCompileClient.Error.RESULT_CHANNEL_CLOSED
        while (!isShouldBreak) {
            try {
                val line = reader.readLine()
                if (line != null) {
                    if (line.isNotEmpty()) {
                        outputCollector?.add(line)
                        if (command.isCanOutput(line, isError = false)) {
                            printToStream(line)
                        } else {
                            terminalOutputListener.onOutput(line, isNeedPrint = false)
                        }
                    }
                    val output = command.getInput(line)
                    if (output != null) {
                        logger.debug("output: $output")
                        commander.println(output)
                        commander.flush()
                    }
                    val currentResult = command.hasFinishWithResult(line)
                    if (currentResult != null) {
                        result = currentResult
                        break
                    }
                }
            } catch (e: IOException) {
                // java.io.IOException: Stream closed
                logger.debug("get IOException $e")
                break
            }

            if (!process.isAlive) {
                // process is exited, maybe it's canceled by user
                // but process may not print all out, wait for max 200ms
                if (timeOutJob == null) {
                    printToStream("[Jugg] exit-status: " + process.exitValue())
                    timeOutJob = CoroutineScope(Dispatchers.IO).launch {
                        delay(200)
                        logger.debug("Command result not received and process is exited for 200ms, break loop")
                        reader.close()
                        isShouldBreak = true
                    }
                }
            }
        }
        timeOutJob?.cancel()
        process.waitFor()
        errorPrintThread.interrupt()
        synchronized(processLock) {
            if (currentRunningProcess === process) {
                currentRunningProcess = null
            }
        }

        return result
    }

    fun release() {
        val process = synchronized(processLock) {
            isDirectProcessCanceled = true
            if (isInvokePending) {
                isPendingReleaseRequested = true
            }
            currentRunningProcess
        }
        process?.let(::destroyProcessTree)
    }

    private fun destroyProcessTree(process: Process) {
        val processHandle = process.toHandle()
        val descendants = processHandle.descendants().collect(Collectors.toList())
        process.destroy()
        descendants.asReversed().forEach { if (it.isAlive) it.destroy() }
        descendants.asReversed().forEach { if (it.isAlive) it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly()
    }

    private fun printToStream(line: String) {
        if (line.startsWith("rsync")) {
            if (line.contains("fail") || line.contains("error")) {
                printToStreamError(line)
                return
            }
        }
        if (line.startsWith("spawn /bin/bash")) {
            // filter lines that contains password
            logger.debug("spawn /bin/bash ********(secret)")
            return
        }
        if (debugLogFilter == null || debugLogFilter.invoke(line)) {
            logger.debug(line)
        }
        terminalOutputListener.onOutput(line)
    }

    private fun printToStreamError(line: String, e: Exception? = null) {
        terminalOutputListener.onOutput(line, isNeedPrint = false)
        logger.warn(line, e)
    }
}

// Pass the command and password through the child environment so Tcl cannot expand their contents.
internal fun buildExpectCommand(command: String, password: String): Array<String> = arrayOf(
    "/usr/bin/env",
    "JUGG_EXPECT_COMMAND=$command",
    "JUGG_EXPECT_PASSWORD=$password",
    "expect",
    "-c",
    """
        set timeout 36000
        set command ${'$'}env(JUGG_EXPECT_COMMAND)
        set password ${'$'}env(JUGG_EXPECT_PASSWORD)
        spawn /bin/bash -c ${'$'}command
        expect {
            "*yes/no" { send "yes\r"; exp_continue }
            "*assword:" { send "${'$'}password\r"; exp_continue }
        }
    """.trimIndent(),
)
