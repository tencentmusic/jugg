package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.GradleCompileExecutionResult
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.compiler.ui.TargetDeviceInfo
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.ide.logic.JuggRunInvocationResult
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.util.LastDeployTimestampRegistry
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

object CompileJobManager {
    private const val DEFAULT_SOFT_TIMEOUT_MILLIS = 25_000L
    private const val STATUS_WAIT_POLL_INTERVAL_MILLIS = 50L
    private const val INDICATOR_CHANGE_MIN_WAIT_MILLIS = 500L
    const val POLL_INTERVAL_SUGGESTED_MILLIS = 15_000L
    private const val RUNNING_MESSAGE_TEMPLATE =
        "The task is still running. Please monitor progress via get-compile-status. Job ID is %s."

    @Volatile
    internal var softTimeoutMillisOverrideForTest: Long? = null

    private val requestSoftTimeoutMillis = ThreadLocal<Long?>()

    fun <T> withRequestSoftTimeout(timeoutMillis: Long?, block: () -> T): T {
        val clamped = timeoutMillis?.coerceIn(0L, DEFAULT_SOFT_TIMEOUT_MILLIS)
        val previous = requestSoftTimeoutMillis.get()
        if (clamped == null) {
            return block()
        }
        requestSoftTimeoutMillis.set(clamped)
        return try {
            block()
        } finally {
            if (previous == null) {
                requestSoftTimeoutMillis.remove()
            } else {
                requestSoftTimeoutMillis.set(previous)
            }
        }
    }

    private val worker = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "jugg-mcp-compile-job").apply {
            isDaemon = true
        }
    }

    private val jobs: ConcurrentHashMap<String, CompileJobStatus> = ConcurrentHashMap()

    fun triggerForceGradleCompile(
        runtime: IMcpRuntime,
        waitAppReadyAfterSuccess: Boolean = false,
        targetDeviceSerial: String? = null,
    ): CompileJobTriggerResult {
        return trigger(
            executionType = runtime.forceGradleCompileHelper.resolveExecutionType(),
            logPath = runtime.compileLatestLogPath,
            indicatorProvider = { runtime.juggConfigurationRunner.currentIndicatorText },
            runTask = {
                val result: GradleCompileExecutionResult = runtime.forceGradleCompileHelper.executeGradleCompileBlockingForDevice(
                    autoConfirm = true,
                    targetDeviceSerial = targetDeviceSerial,
                )
                val status = resolveGradleBuildStatus(result)
                val initialResult = CompileJobExecutionResult(
                    status = status,
                    message = resolveGradleBuildMessage(result, status),
                    isCompileSuccess = result.isCompileSuccess,
                    isDeploySuccess = result.isDeploySuccess,
                    detail = result.detail,
                    targetDevices = result.targetDevices,
                )
                if (waitAppReadyAfterSuccess) {
                    waitAppReadyIfSuccess(runtime, "gradle-build", initialResult, targetDeviceSerial)
                } else {
                    initialResult
                }
            },
        )
    }

    fun triggerJuggCompile(
        runtime: IMcpRuntime,
        isSkipDeploy: Boolean,
        successMessageProvider: (RunResult) -> String?,
        isAlwaysRestartApp: Boolean = false,
        androidTestRunSpec: AndroidTestRunSpec? = null,
        buildTargetOverride: BuildTarget? = null,
        waitAppReadyAfterSuccess: Boolean = false,
        targetDeviceSerial: String? = null,
        isCleanReinstall: Boolean = false,
    ): CompileJobTriggerResult {
        return trigger(
            executionType = runtime.forceGradleCompileHelper.resolveExecutionType(),
            logPath = runtime.compileLatestLogPath,
            indicatorProvider = { runtime.juggConfigurationRunner.currentIndicatorText },
            runTask = {
                val runner = runtime.juggConfigurationRunner
                val runResponse = if (isCleanReinstall) {
                    runner.runCleanReinstall(targetDeviceSerial)
                } else runner.runFirstConfigurationWithSpec(
                    isRpcMode = true,
                    isSkipDeploy = isSkipDeploy,
                    isAlwaysRestartApp = isAlwaysRestartApp,
                    androidTestRunSpec = androidTestRunSpec,
                    buildTargetOverride = buildTargetOverride,
                    targetDeviceSerial = targetDeviceSerial,
                )
                val runResult = runResponse.runResult
                val compileOk = runResult?.isCompileSuccess
                val deployOk = runResult?.isDeploySuccess
                val targetDevices = if (isSkipDeploy) emptyList() else runResult?.targetDevices.orEmpty()
                if (!runResponse.isSuccess) {
                    return@trigger CompileJobExecutionResult(
                        status = "failed",
                        message = runResponse.errorMessage ?: "run configuration failed",
                        runInvocationResult = runResponse,
                        isCompileSuccess = compileOk,
                        isDeploySuccess = deployOk,
                        detail = runResponse.detail,
                        targetDevices = targetDevices,
                    )
                }
                if (runResult == null) {
                    return@trigger CompileJobExecutionResult(
                        status = "failed",
                        message = "run result is empty.",
                        runInvocationResult = runResponse,
                        isCompileSuccess = compileOk,
                        isDeploySuccess = deployOk,
                        detail = runResponse.detail,
                        targetDevices = targetDevices,
                    )
                }
                val finalStatus = resolveRunResultStatus(runResult, isSkipDeploy)
                val finalMessage = if (finalStatus == "success") {
                    successMessageProvider(runResult) ?: "Jugg compile finished successfully."
                } else {
                    "Jugg compile finished with status=$finalStatus."
                }
                val initialResult = CompileJobExecutionResult(
                    status = finalStatus,
                    message = finalMessage,
                    runInvocationResult = runResponse,
                    isCompileSuccess = compileOk,
                    isDeploySuccess = deployOk,
                    detail = runResponse.detail,
                    targetDevices = targetDevices,
                )
                // Skip app-ready check when deployment was intentionally skipped or the caller owns readiness validation.
                val result = if (isSkipDeploy || !waitAppReadyAfterSuccess) {
                    initialResult
                } else {
                    waitAppReadyIfSuccess(runtime, "deploy", initialResult, targetDeviceSerial)
                }
                if (!isSkipDeploy && result.status == "success") {
                    recordDeployTimestamp(runtime, targetDeviceSerial)
                }
                result
            },
        )
    }

    fun getStatus(
        jobId: String,
        waitTimeoutMillis: Long = 0L,
        indicatorProvider: (() -> String)? = null,
    ): CompileJobStatus {
        var state = jobs[jobId] ?: return unknownStatus(jobId)
        if (waitTimeoutMillis <= 0L || state.status != "running") {
            return state
        }

        val initialIndicator = indicatorProvider?.invoke().orEmpty()
        val start = System.currentTimeMillis()
        while (state.status == "running") {
            val elapsed = System.currentTimeMillis() - start
            val remaining = waitTimeoutMillis - elapsed
            if (remaining <= 0L) {
                break
            }
            try {
                Thread.sleep(minOf(remaining, STATUS_WAIT_POLL_INTERVAL_MILLIS))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            state = jobs[jobId] ?: return unknownStatus(jobId)
            if (state.status == "running" && indicatorProvider != null) {
                val currentIndicator = indicatorProvider.invoke()
                if (currentIndicator.isNotBlank() && currentIndicator != initialIndicator) {
                    val waited = System.currentTimeMillis() - start
                    // Wake immediately on the first indicator; rate-limit subsequent changes to avoid poll storms.
                    if (initialIndicator.isBlank() || waited >= INDICATOR_CHANGE_MIN_WAIT_MILLIS) {
                        break
                    }
                }
            }
        }
        return state
    }

    internal fun resetForTest() {
        jobs.clear()
        softTimeoutMillisOverrideForTest = null
    }

    private fun trigger(
        executionType: String,
        logPath: String,
        indicatorProvider: (() -> String)? = null,
        runTask: () -> CompileJobExecutionResult,
    ): CompileJobTriggerResult {
        val jobId = UUID.randomUUID().toString()
        val initial = CompileJobStatus(
            jobId = jobId,
            status = "running",
            executionType = executionType,
            message = "Compile job accepted.",
            finishedAt = null,
        )
        jobs[jobId] = initial

        val finalResultRef = AtomicReference<CompileJobExecutionResult?>()
        val future: Future<*> = worker.submit {
            val rawResult = try {
                runTask()
            } catch (t: Throwable) {
                CompileJobExecutionResult(
                    status = "failed",
                    message = t.message ?: "unknown error",
                )
            }
            val normalizedStatus = normalizeStatus(rawResult.status)
            val normalizedResult = rawResult.copy(status = normalizedStatus)
            finalResultRef.set(normalizedResult)
            jobs[jobId] = initial.copy(
                status = normalizedStatus,
                message = normalizedResult.message,
                finishedAt = if (normalizedStatus == "running") null else Instant.now().toString(),
                detail = normalizedResult.detail,
                isCompileSuccess = normalizedResult.isCompileSuccess,
                isDeploySuccess = normalizedResult.isDeploySuccess,
                targetDevices = normalizedResult.targetDevices,
                runResult = publicRunResult(normalizedResult, normalizedStatus),
            )
        }

        return try {
            future.get(resolveSoftTimeoutMillis(), TimeUnit.MILLISECONDS)
            val finalState = jobs[jobId] ?: initial
            CompileJobTriggerResult(
                accepted = true,
                jobId = jobId,
                executionType = finalState.executionType,
                logPath = logPath,
                isFinal = true,
                status = finalState.status,
                message = finalState.message,
                finalResult = finalResultRef.get(),
                isCompileSuccess = finalState.isCompileSuccess,
                isDeploySuccess = finalState.isDeploySuccess,
                targetDevices = finalState.targetDevices,
            )
        } catch (_: TimeoutException) {
            CompileJobTriggerResult(
                accepted = true,
                jobId = jobId,
                executionType = initial.executionType,
                logPath = logPath,
                isFinal = false,
                status = "running",
                message = RUNNING_MESSAGE_TEMPLATE.format(jobId),
                finalResult = null,
                indicatorText = indicatorProvider?.invoke().orEmpty(),
            )
        } catch (t: Throwable) {
            val message = t.cause?.message ?: t.message ?: "unknown error"
            val failedResult = finalResultRef.get() ?: CompileJobExecutionResult(
                status = "failed",
                message = message,
            )
            val normalizedStatus = normalizeStatus(failedResult.status)
            val normalizedResult = failedResult.copy(status = normalizedStatus)
            jobs[jobId] = initial.copy(
                status = normalizedStatus,
                message = normalizedResult.message,
                finishedAt = Instant.now().toString(),
                detail = normalizedResult.detail,
                isCompileSuccess = normalizedResult.isCompileSuccess,
                isDeploySuccess = normalizedResult.isDeploySuccess,
                targetDevices = normalizedResult.targetDevices,
                runResult = publicRunResult(normalizedResult, normalizedStatus),
            )
            CompileJobTriggerResult(
                accepted = true,
                jobId = jobId,
                executionType = initial.executionType,
                logPath = logPath,
                isFinal = true,
                status = normalizedStatus,
                message = normalizedResult.message,
                finalResult = normalizedResult,
                isCompileSuccess = normalizedResult.isCompileSuccess,
                isDeploySuccess = normalizedResult.isDeploySuccess,
                targetDevices = normalizedResult.targetDevices,
            )
        }
    }

    private fun publicRunResult(result: CompileJobExecutionResult, normalizedStatus: String): RunResult? {
        if (normalizedStatus == "running") {
            return null
        }
        // Mirror CompileAndDeployMcpToolAction.deployAction: emit runResult only when run invocation succeeded.
        return result.runInvocationResult?.takeIf { it.isSuccess }?.runResult
    }

    private fun resolveRunResultStatus(runResult: RunResult, isSkipDeploy: Boolean): String {
        if (runResult.isCancel) {
            return "canceled"
        }
        val deployOk = if (isSkipDeploy) true else runResult.isDeploySuccess
        return if (runResult.isCompileSuccess && deployOk) "success" else "failed"
    }

    private fun resolveGradleBuildStatus(result: GradleCompileExecutionResult): String {
        if (result.status == "canceled") {
            return "canceled"
        }
        return if (result.isCompileSuccess && result.isDeploySuccess) "success" else "failed"
    }

    private fun resolveGradleBuildMessage(result: GradleCompileExecutionResult, status: String): String {
        if (status == result.status) {
            return result.message
        }
        return "Gradle compile finished with status=$status."
    }

    private fun resolveSoftTimeoutMillis(): Long {
        val override = softTimeoutMillisOverrideForTest
        if (override != null && override > 0L) {
            return override
        }
        val requestTimeout = requestSoftTimeoutMillis.get()
        if (requestTimeout != null && requestTimeout >= 0L) {
            return requestTimeout
        }
        return DEFAULT_SOFT_TIMEOUT_MILLIS
    }

    private fun normalizeStatus(raw: String): String {
        return when (raw.lowercase()) {
            "running", "success", "failed", "canceled", "unknown" -> raw.lowercase()
            else -> "failed"
        }
    }

    private fun waitAppReadyIfSuccess(
        runtime: IMcpRuntime,
        toolName: String,
        result: CompileJobExecutionResult,
        targetDeviceSerial: String?,
    ): CompileJobExecutionResult {
        if (result.status != "success") {
            return result
        }
        val waitResult = McpAppReadyGuard.waitAfterMutating(runtime, toolName, targetDeviceSerial)
        if (waitResult.isReady) {
            return result
        }
        return result.copy(
            status = "failed",
            message = waitResult.reason ?: "$toolName finished but app is not ready.",
            isDeploySuccess = false,
        )
    }

    private fun recordDeployTimestamp(runtime: IMcpRuntime, targetDeviceSerial: String?) {
        val projectDir = runtime.projectDir
        if (projectDir.isBlank()) {
            return
        }
        val normalizedSerial = targetDeviceSerial?.trim()?.takeIf { it.isNotEmpty() }
        LastDeployTimestampRegistry.INSTANCE.recordNow(projectDir, normalizedSerial)
        if (normalizedSerial == null) {
            // Update resolved per-device baselines too so wait-logs does not hit stale device-scoped entries.
            runCatching { runtime.deployTargetManager.getTargetDevices(null) }
                .getOrDefault(emptyList())
                .forEach { device ->
                    val serial: String? = device.serialNumber
                    if (!serial.isNullOrBlank()) {
                        LastDeployTimestampRegistry.INSTANCE.recordNow(projectDir, serial)
                    }
                }
        }
    }

    fun buildPollSuggestionData(): Map<String, Any> {
        return mapOf(
            "pollIntervalSuggestedMs" to POLL_INTERVAL_SUGGESTED_MILLIS,
        )
    }

    private fun unknownStatus(jobId: String): CompileJobStatus {
        return CompileJobStatus(
            jobId = jobId,
            status = "unknown",
            executionType = "local",
            message = "Compile job not found.",
            finishedAt = null,
        )
    }
}

data class CompileJobTriggerResult(
    val accepted: Boolean,
    val jobId: String,
    val executionType: String,
    val logPath: String,
    val isFinal: Boolean,
    val status: String,
    val message: String,
    val finalResult: CompileJobExecutionResult? = null,
    val isCompileSuccess: Boolean? = null,
    val isDeploySuccess: Boolean? = null,
    val targetDevices: List<TargetDeviceInfo> = emptyList(),
    val indicatorText: String = "",
)

data class CompileJobExecutionResult(
    val status: String,
    val message: String,
    val runInvocationResult: JuggRunInvocationResult? = null,
    val isCompileSuccess: Boolean? = null,
    val isDeploySuccess: Boolean? = null,
    val detail: String = runInvocationResult?.detail ?: "",
    val targetDevices: List<TargetDeviceInfo> = emptyList(),
)

data class CompileJobStatus(
    val jobId: String,
    val status: String,
    val executionType: String,
    val message: String,
    val finishedAt: String?,
    val detail: String = "",
    val isCompileSuccess: Boolean? = null,
    val isDeploySuccess: Boolean? = null,
    val targetDevices: List<TargetDeviceInfo> = emptyList(),
    val indicatorText: String = "",
    val runResult: RunResult? = null,
)
