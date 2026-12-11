package com.sickworm.intellij.jugg.ai.mcp.actions

import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpArtifact
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.deploy.LastChangedDeployRegistry
import com.sickworm.intellij.jugg.deploy.LastChangedDeploySnapshot
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * CompileAndDeployMcpToolAction implements MCP tool `deploy` and converts request arguments into tool execution and MCP result payloads.
 */
class CompileAndDeployMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.DEPLOY

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Compile modified sources and deploy updated artifacts to device.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "serial" to McpToolSchemas.serialProperty,
                "alwaysRestartApp" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "When true (default), always restart the app after deployment (HOT_FIX behavior). " +
                        "When false, only restart when class structure changes require it (HOT RELOAD is allowed).",
                ),
                "waitAppReadyAfterSuccess" to McpToolSchemas.waitAppReadyAfterSuccessProperty,
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val isAlwaysRestartApp = arguments["alwaysRestartApp"] as? Boolean ?: true
        val waitAppReadyAfterSuccess = arguments["waitAppReadyAfterSuccess"] as? Boolean ?: false
        return deployAction(
            runtime = runtime,
            toolName = toolName,
            isAlwaysRestartApp = isAlwaysRestartApp,
            waitAppReadyAfterSuccess = waitAppReadyAfterSuccess,
            targetDeviceSerial = arguments.deviceSerial(),
        )
    }

    companion object {
        private const val DETAIL_PREVIEW_HEAD_CHARS = 4 * 1024
        private const val DETAIL_PREVIEW_TAIL_CHARS = 4 * 1024
        private const val DETAIL_PREVIEW_MAX_CHARS = DETAIL_PREVIEW_HEAD_CHARS + DETAIL_PREVIEW_TAIL_CHARS
        private const val LAST_DEPLOY_FILE_LIMIT = 20
        private val ABSOLUTE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")

        fun deployAction(
            runtime: IMcpRuntime,
            toolName: String,
            isSkipDeploy: Boolean = false,
            isAlwaysRestartApp: Boolean = true,
            androidTestRunSpec: AndroidTestRunSpec? = null,
            buildTargetOverride: BuildTarget? = null,
            waitAppReadyAfterSuccess: Boolean = false,
            compiledFiles: List<String> = emptyList(),
            targetDeviceSerial: String? = null,
        ): McpToolResult {
            val projectDir = runtime.projectDir.takeIf { it.isNotBlank() }
            val trigger = CompileJobManager.triggerJuggCompile(
                runtime = runtime,
                isSkipDeploy = isSkipDeploy,
                successMessageProvider = { runResult ->
                    buildSuccessMessage(toolName, projectDir, compiledFiles, runResult).takeIf {
                        toolName == McpToolActionRegistry.ToolNames.COMPILE ||
                                toolName == McpToolActionRegistry.ToolNames.DEPLOY
                    }
                },
                isAlwaysRestartApp = isAlwaysRestartApp,
                androidTestRunSpec = androidTestRunSpec,
                buildTargetOverride = buildTargetOverride,
                waitAppReadyAfterSuccess = waitAppReadyAfterSuccess,
                targetDeviceSerial = targetDeviceSerial,
                isCleanReinstall = toolName == McpToolActionRegistry.ToolNames.REINSTALL,
            )
            val jobMetaData = buildJobMetaData(trigger)
            if (!trigger.isFinal) {
                return McpToolResult(
                    status = McpToolStatus.OK,
                    message = trigger.message,
                    data = jobMetaData,
                    artifacts = emptyList(),
                    errorCode = null,
                )
            }

            val runResponse = trigger.finalResult?.runInvocationResult
            if (runResponse == null) {
                return buildRunFailureResult(
                    toolName = toolName,
                    runErrorMessage = "missing final run result",
                    detail = "",
                    extraData = jobMetaData,
                )
            }
            if (!runResponse.isSuccess) {
                return buildRunFailureResult(
                    toolName = toolName,
                    runErrorMessage = runResponse.errorMessage,
                    detail = runResponse.detail,
                    extraData = jobMetaData,
                )
            }
            return buildRunToolResult(
                toolName = toolName,
                successMessage = trigger.message,
                runResultObject = runResponse.runResult?.toPublicJson(),
                detail = runResponse.detail,
                extraData = jobMetaData,
            )
        }

        internal fun buildSuccessMessage(
            toolName: String,
            projectDir: String?,
            compiledFiles: List<String>,
            runResult: RunResult,
        ): String {
            val actualCompiledFiles = runResult.compiledFiles.ifEmpty { compiledFiles }
            val successMessage = "$toolName executed successfully."
            return when {
                runResult.isGradleCompile -> "$successMessage Gradle build completed; compiled files are not enumerated."
                toolName == McpToolActionRegistry.ToolNames.DEPLOY && runResult.deployedFiles.isNotEmpty() -> {
                    "$successMessage Deployed files (total: ${runResult.deployedFiles.size}): ${runResult.deployedFiles.joinToString(", ") { it.replace('\\', '/').substringAfterLast('/') }}"
                }
                toolName == McpToolActionRegistry.ToolNames.DEPLOY -> {
                    if (projectDir == null) "$successMessage Deployed files (total: 0)."
                    else buildNoPendingDeployMessage(projectDir)
                }
                actualCompiledFiles.isNotEmpty() -> {
                    "$successMessage Compiled files (total: ${actualCompiledFiles.size}): ${actualCompiledFiles.joinToString(", ") { it.replace('\\', '/').substringAfterLast('/') }}"
                }
                toolName == McpToolActionRegistry.ToolNames.COMPILE -> {
                    "$successMessage No pending file changes."
                }
                toolName == McpToolActionRegistry.ToolNames.DEPLOY &&
                        runResult.isDeploySuccess && projectDir != null -> {
                    buildNoPendingDeployMessage(projectDir)
                }
                else -> "$successMessage  Compiled files (total: 0)"
            }
        }

        private fun buildNoPendingDeployMessage(projectDir: String): String {
            val snapshot = LastChangedDeployRegistry.INSTANCE.get(projectDir)
                ?: return "deploy executed successfully. Deployed files (total: 0). No pending file changes. " +
                    "All changes currently detected by Jugg are already deployed. " +
                    "Last deployment details are unavailable in this IDE session."
            return buildString {
                appendLine("deploy executed successfully. Deployed files (total: 0). No pending file changes. " +
                        "All changes currently detected by Jugg are already deployed.")
                appendLine()
                appendLine("Last successful deployment with file changes:")
                append("  deployedAt: ")
                append(formatAbsoluteTime(snapshot.deployedAtMillis))
                append(" (")
                append(formatRelativeTime(snapshot.deployedAtMillis))
                appendLine(")")
                append("  files (${snapshot.files.size}): ")
                appendFilePreview(snapshot)
            }.trimEnd()
        }

        private fun StringBuilder.appendFilePreview(snapshot: LastChangedDeploySnapshot) {
            append(snapshot.files.take(LAST_DEPLOY_FILE_LIMIT).joinToString(", ") { it.name })
            val remainingCount = snapshot.files.size - LAST_DEPLOY_FILE_LIMIT
            if (remainingCount > 0) {
                append(", ... and ")
                append(remainingCount)
                append(" more")
            }
        }

        private fun formatAbsoluteTime(timestampMillis: Long): String {
            return Instant.ofEpochMilli(timestampMillis)
                .atZone(ZoneId.systemDefault())
                .format(ABSOLUTE_TIME_FORMATTER)
        }

        private fun formatRelativeTime(timestampMillis: Long): String {
            val elapsedSeconds = Duration.between(
                Instant.ofEpochMilli(timestampMillis),
                Instant.now(),
            ).seconds.coerceAtLeast(0)
            return when {
                elapsedSeconds < 60 -> "${elapsedSeconds}s ago"
                elapsedSeconds < 60 * 60 -> "${elapsedSeconds / 60}m ago"
                elapsedSeconds < 24 * 60 * 60 -> "${elapsedSeconds / (60 * 60)}h ago"
                else -> "${elapsedSeconds / (24 * 60 * 60)}d ago"
            }
        }

        private fun buildJobMetaData(trigger: CompileJobTriggerResult): Map<String, Any> {
            val data = mutableMapOf<String, Any>(
                "accepted" to trigger.accepted,
                "jobId" to trigger.jobId,
                "executionType" to trigger.executionType,
                "logPath" to trigger.logPath,
                "isFinal" to trigger.isFinal,
                "status" to trigger.status,
            )
            trigger.isCompileSuccess?.let { data["isCompileSuccess"] = it }
            trigger.isDeploySuccess?.let { data["isDeploySuccess"] = it }
            if (!trigger.isFinal && trigger.indicatorText.isNotBlank()) {
                data["indicator"] = mapOf("text" to trigger.indicatorText)
            }
            if (trigger.targetDevices.isNotEmpty()) {
                data["targetDevices"] = trigger.targetDevices.toPublicTargetDevices()
            }
            return data
        }

        private data class DetailResult(
            val detailPreview: String? = null,
            val detailLength: Int = 0,
            val isTruncated: Boolean = false,
            val artifacts: List<McpArtifact> = emptyList(),
        ) {
            val hasDetail: Boolean
                get() = detailLength > 0
        }

        private fun resolveDetailResult(toolName: String, detail: String): DetailResult {
            if (detail.isBlank()) {
                return DetailResult()
            }

            // Strip log-level prefixes (e.g. "[INFO] ", "[WARN] ", "[ERROR] ") for cleaner output.
            val filteredDetail = detail.lines()
                .map { it.replace(Regex("^\\[(INFO|WARN|ERROR|DEBUG)\\] "), "") }
                .filter { !it.startsWith("[MCP]") }
                .joinToString("\n")
                .trim()
            val detailLength = detail.length

            if (filteredDetail.length <= DETAIL_PREVIEW_MAX_CHARS) {
                return DetailResult(
                    detailPreview = filteredDetail,
                    detailLength = detailLength,
                    isTruncated = false,
                    artifacts = emptyList(),
                )
            }

            val preview = buildString {
                append("...[truncated ")
                append(filteredDetail.length - DETAIL_PREVIEW_MAX_CHARS)
                append(" chars from middle; showing first ")
                append(DETAIL_PREVIEW_HEAD_CHARS)
                append(" and last ")
                append(DETAIL_PREVIEW_TAIL_CHARS)
                append(" chars]")
                append("\n")
                append(filteredDetail.take(DETAIL_PREVIEW_HEAD_CHARS).trimEnd())
                append("\n...\n")
                append(filteredDetail.takeLast(DETAIL_PREVIEW_TAIL_CHARS).trimStart())
            }

            val artifacts = listOfNotNull(writeFullLogArtifact(toolName, detail))
            return DetailResult(
                detailPreview = preview,
                detailLength = detailLength,
                isTruncated = true,
                artifacts = artifacts,
            )
        }

        private fun writeFullLogArtifact(toolName: String, detail: String): McpArtifact? {
            return try {
                val safeToolName = toolName.replace("[^A-Za-z0-9._-]".toRegex(), "_")
                val filePath = Files.createTempFile("jugg_mcp_${safeToolName}_", ".log")
                filePath.toFile().deleteOnExit()
                Files.writeString(filePath, detail)
                McpArtifact(type = "log", path = filePath.toAbsolutePath().toString())
            } catch (_: Exception) {
                null
            }
        }

        internal fun attachDetailToData(
            toolName: String,
            detail: String,
            data: MutableMap<String, Any?>,
            artifacts: MutableList<McpArtifact>,
        ) {
            val detailResult = resolveDetailResult(toolName, detail)
            attachDetailData(data, detailResult)
            artifacts.addAll(detailResult.artifacts)
        }

        private fun attachDetailData(data: MutableMap<String, Any?>, detailResult: DetailResult) {
            val preview = detailResult.detailPreview
            if (preview.isNullOrBlank()) {
                return
            }
            data["detail"] = preview
            data["detailLength"] = detailResult.detailLength
            if (detailResult.isTruncated) {
                data["detailTruncated"] = true
            }
        }

        private fun buildRunFailureResult(
            toolName: String,
            runErrorMessage: String?,
            detail: String,
            extraData: Map<String, Any> = emptyMap(),
        ): McpToolResult {
            val detailResult = resolveDetailResult(toolName, detail)
            val reason = runErrorMessage ?: "unknown run error"
            val data = mutableMapOf<String, Any?>("message" to reason)
            attachDetailData(data, detailResult)
            data.putAll(extraData)
            val message = "$toolName failed. Reason: $reason."
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = message,
                data = data,
                artifacts = detailResult.artifacts,
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        }

        internal fun RunResult.toPublicJson(): JsonObject = JsonObject().apply {
            addProperty("isGradleCompile", isGradleCompile)
            addProperty("isCompileSuccess", isCompileSuccess)
            addProperty("isDeploySuccess", isDeploySuccess)
            addProperty("isCancel", isCancel)
            addProperty("isNeedResetHasRun", isNeedResetHasRun)
            add("errorLog", JsonArray().apply { errorLog.forEach { add(it) } })
            failedReason?.let { addProperty("failedReason", it) }
        }

        private fun buildRunToolResult(
            toolName: String,
            successMessage: String,
            runResultObject: JsonObject?,
            detail: String,
            extraData: Map<String, Any>,
        ): McpToolResult {
            if (runResultObject == null) {
                val detailResult = resolveDetailResult(toolName, detail)
                val data = mutableMapOf<String, Any?>()
                attachDetailData(data, detailResult)
                data.putAll(extraData)
                val message = "$toolName failed. Reason: invalid run result payload."
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = message,
                    data = data,
                    artifacts = detailResult.artifacts,
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                )
            }

            val jobStatus = extraData["status"] as? String
            val isRealSuccess = (jobStatus == "success")

            // Compilation failed: returns ERROR with details
            if (!isRealSuccess) {
                val detailResult = resolveDetailResult(toolName, detail)
                val data = mutableMapOf<String, Any?>("runResult" to runResultObject)
                attachDetailData(data, detailResult)
                data.putAll(extraData)
                val message = "$toolName finished with status=$jobStatus."
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = message,
                    data = data,
                    artifacts = detailResult.artifacts,
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                )
            }

            val data = mutableMapOf<String, Any?>(
                "runResult" to runResultObject,
            )
            data.putAll(extraData)

            return McpToolResult(
                status = McpToolStatus.OK,
                message = successMessage,
                data = data,
                artifacts = emptyList(),
                errorCode = null,
            )
        }
    }
}
