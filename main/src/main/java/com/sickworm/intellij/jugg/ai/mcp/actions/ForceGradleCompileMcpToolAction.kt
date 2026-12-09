package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus

/**
 * ForceGradleCompileMcpToolAction implements MCP tool `gradle-build` and converts request arguments into tool execution and MCP result payloads.
 */
class ForceGradleCompileMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.GRADLE_BUILD

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Compile via Gradle fallback instead of Jugg incremental path.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "serial" to McpToolSchemas.serialProperty,
                "waitAppReadyAfterSuccess" to McpToolSchemas.waitAppReadyAfterSuccessProperty,
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema.copy(
            properties = McpToolSchemas.baseOutputSchema.properties + mapOf(
                "data" to McpJsonSchemaProperty(
                    type = "object",
                    properties = mapOf(
                        "accepted" to McpJsonSchemaProperty(type = "boolean"),
                        "jobId" to McpJsonSchemaProperty(type = "string"),
                        "executionType" to McpJsonSchemaProperty(type = "string", `enum` = listOf("local", "remote")),
                        "logPath" to McpJsonSchemaProperty(type = "string"),
                        "isFinal" to McpJsonSchemaProperty(type = "boolean"),
                        "status" to McpJsonSchemaProperty(type = "string", `enum` = listOf("running", "success", "failed", "canceled")),
                        "triggered" to McpJsonSchemaProperty(type = "boolean"),
                        "isCompileSuccess" to McpJsonSchemaProperty(type = "boolean", description = "Whether compilation succeeded. Absent when unknown."),
                        "isDeploySuccess" to McpJsonSchemaProperty(type = "boolean", description = "Whether deployment after the Gradle build succeeded."),
                        "indicator" to McpJsonSchemaProperty(
                            type = "object",
                            properties = mapOf(
                                "text" to McpJsonSchemaProperty(type = "string"),
                            ),
                            additionalProperties = false,
                        ),
                        "targetDevices" to McpToolSchemas.targetDevicesProperty,
                        "detail" to McpJsonSchemaProperty(type = "string", description = "Preview of compile/deploy diagnostic output when available."),
                        "detailLength" to McpJsonSchemaProperty(type = "number", description = "Original diagnostic output length before preview truncation."),
                        "detailTruncated" to McpJsonSchemaProperty(type = "boolean", description = "Whether detail only contains a tail preview."),
                    ),
                    required = listOf("accepted", "jobId", "executionType", "logPath", "isFinal", "status", "triggered"),
                    additionalProperties = false,
                )
            )
        ),
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val waitAppReadyAfterSuccess = arguments["waitAppReadyAfterSuccess"] as? Boolean ?: false
        return forceGradleCompileAction(runtime, waitAppReadyAfterSuccess, arguments.deviceSerial())
    }

    private fun forceGradleCompileAction(
        runtime: IMcpRuntime,
        waitAppReadyAfterSuccess: Boolean,
        targetDeviceSerial: String?,
    ): McpToolResult {
        return try {
            val trigger = CompileJobManager.triggerForceGradleCompile(
                runtime = runtime,
                waitAppReadyAfterSuccess = waitAppReadyAfterSuccess,
                targetDeviceSerial = targetDeviceSerial,
            )
            val isFinalSuccess = trigger.isFinal && trigger.status == "success"
            val isStillRunning = !trigger.isFinal
            val status = if (isFinalSuccess || isStillRunning) McpToolStatus.OK else McpToolStatus.ERROR
            val errorCode = if (status == McpToolStatus.ERROR) McpErrorCode.INTERNAL_ERROR else null

            val data = mutableMapOf<String, Any?>(
                "accepted" to trigger.accepted,
                "jobId" to trigger.jobId,
                "executionType" to trigger.executionType,
                "logPath" to trigger.logPath,
                "isFinal" to trigger.isFinal,
                "status" to trigger.status,
                // keep old field for compatibility with old callers.
                "triggered" to trigger.accepted,
            )
            trigger.isCompileSuccess?.let { data["isCompileSuccess"] = it }
            trigger.isDeploySuccess?.let { data["isDeploySuccess"] = it }
            if (!trigger.isFinal && trigger.indicatorText.isNotBlank()) {
                data["indicator"] = mapOf("text" to trigger.indicatorText)
            }
            if (trigger.targetDevices.isNotEmpty()) {
                data["targetDevices"] = trigger.targetDevices.toPublicTargetDevices()
            }
            val artifacts = mutableListOf<com.sickworm.intellij.jugg.ai.mcp.McpArtifact>()
            if (status == McpToolStatus.ERROR) {
                CompileAndDeployMcpToolAction.attachDetailToData(
                    toolName = toolName,
                    detail = trigger.finalResult?.detail.orEmpty(),
                    data = data,
                    artifacts = artifacts,
                )
            }
            McpToolResult(
                status = status,
                message = trigger.message,
                data = data,
                artifacts = artifacts,
                errorCode = errorCode,
            )
        } catch (e: Exception) {
            McpToolResult.internalErrorResult("gradle-build", e.message ?: "unknown error")
        }
    }
}
