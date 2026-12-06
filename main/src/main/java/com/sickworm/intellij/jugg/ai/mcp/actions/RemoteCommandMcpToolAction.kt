package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpArtifact
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus

/**
 * Executes one non-interactive shell command in the configured remote project directory
 * without exposing SSH credentials. Always requires explicit user authorization (`confirm=true`).
 */
class RemoteCommandMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.REMOTE_COMMAND

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Execute one non-interactive shell command in the configured remote project directory " +
            "without exposing SSH credentials. Requires explicit user authorization (confirm=true) and must " +
            "never be executed automatically without prior user approval.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "command" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Non-interactive shell command to run in the configured remote project directory.",
                ),
                "reason" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Why this remote command is needed for troubleshooting.",
                ),
                "confirm" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "Explicit confirmation that the user has authorized running this remote command. " +
                        "Passing true means the user explicitly approved execution; never set confirm=true " +
                        "automatically without prior user authorization.",
                ),
                "timeoutSeconds" to McpJsonSchemaProperty(
                    type = "integer",
                    description = "Maximum execution time in seconds. Range [$MIN_TIMEOUT_SECONDS, $MAX_TIMEOUT_SECONDS]. " +
                        "Default: $DEFAULT_TIMEOUT_SECONDS.",
                    default = DEFAULT_TIMEOUT_SECONDS,
                    minimum = MIN_TIMEOUT_SECONDS.toDouble(),
                    maximum = MAX_TIMEOUT_SECONDS.toDouble(),
                ),
            ),
            required = listOf("projectDir", "command", "reason"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val command = (arguments["command"] as? String)?.trim().orEmpty()
        if (command.isBlank()) {
            return invalidParams("command is required")
        }
        val reason = (arguments["reason"] as? String)?.trim().orEmpty()
        if (reason.isBlank()) {
            return invalidParams("reason is required")
        }

        val rawConfirm = arguments["confirm"]
        if (rawConfirm != null && rawConfirm !is Boolean) {
            return invalidParams("confirm must be a boolean")
        }
        val confirm = rawConfirm == true

        val timeoutSeconds = parseTimeoutSeconds(arguments["timeoutSeconds"])
            ?: return invalidParams(
                "timeoutSeconds must be an integer in [$MIN_TIMEOUT_SECONDS, $MAX_TIMEOUT_SECONDS]"
            )

        val targetResolution = runtime.forceGradleCompileHelper.resolveRemoteCommandTarget()
        if (!targetResolution.available) {
            val reasonText = formatFailureReason(
                targetResolution.errorMessage,
                defaultReason = "current run configuration is not remote compile",
            )
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "$toolName failed. Reason: $reasonText.",
                data = emptyMap<String, Any>(),
                artifacts = emptyList(),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        }

        val target = targetResolution.target.orEmpty()
        val remoteProjectPath = targetResolution.remoteProjectPath.orEmpty()
        if (!confirm) {
            val confirmationMessage = buildString {
                append("Running a remote command requires explicit user authorization first. Do not auto-confirm.\n")
                append("Target: ").append(target).append('\n')
                append("Remote project path: ").append(remoteProjectPath).append('\n')
                append("Command: ").append(command).append('\n')
                append("Reason: ").append(reason).append('\n')
                append("Ask the user for explicit approval before re-running with confirm=true.")
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "remote-command requires explicit user authorization before execution. " +
                    "Do not auto-confirm; ask the user to approve the command and re-run with confirm=true.",
                data = mapOf(
                    "command" to command,
                    "reason" to reason,
                    "target" to target,
                    "remoteProjectPath" to remoteProjectPath,
                    "confirmation" to mapOf(
                        "title" to CONFIRMATION_TITLE,
                        "message" to confirmationMessage,
                        "confirmLabel" to CONFIRMATION_CONFIRM_LABEL,
                        "cancelLabel" to CONFIRMATION_CANCEL_LABEL,
                    ),
                    "requiredArgument" to mapOf("confirm" to true),
                ),
                artifacts = emptyList(),
                errorCode = McpErrorCode.CONFIRMATION_REQUIRED,
            )
        }

        val execution = runtime.forceGradleCompileHelper.executeRemoteCommand(command, timeoutSeconds)
        val data = mutableMapOf<String, Any?>(
            "exitCode" to execution.exitCode,
            "target" to execution.target.ifBlank { target },
            "remoteProjectPath" to execution.remoteProjectPath.ifBlank { remoteProjectPath },
        )
        if (execution.timedOut) {
            data["timedOut"] = true
        }
        val artifacts = mutableListOf<McpArtifact>()
        if (execution.output.isNotBlank()) {
            CompileAndDeployMcpToolAction.attachDetailToData(toolName, execution.output, data, artifacts)
        }

        if (!execution.timedOut && execution.exitCode == 0) {
            return McpToolResult(
                status = McpToolStatus.OK,
                message = "$toolName executed successfully (exit code 0).",
                data = data,
                artifacts = artifacts,
                errorCode = null,
            )
        }

        val defaultReason = if (execution.timedOut) {
            "command timed out after ${timeoutSeconds}s"
        } else {
            "command exited with code ${execution.exitCode}"
        }
        val normalizedReason = formatFailureReason(execution.errorMessage, defaultReason)
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "$toolName failed. Reason: $normalizedReason.",
            data = data,
            artifacts = artifacts,
            errorCode = McpErrorCode.INTERNAL_ERROR,
        )
    }

    private fun formatFailureReason(rawReason: String?, defaultReason: String): String {
        val candidate = rawReason?.trim().takeUnless { it.isNullOrEmpty() } ?: defaultReason
        val prefix = "$toolName failed. Reason:"
        val stripped = if (candidate.startsWith(prefix)) {
            candidate.removePrefix(prefix).trim()
        } else {
            candidate
        }
        return stripped.trimEnd('.').ifBlank { defaultReason }
    }

    private fun parseTimeoutSeconds(raw: Any?): Int? {
        if (raw == null) {
            return DEFAULT_TIMEOUT_SECONDS
        }
        if (raw !is Number) {
            return null
        }
        val doubleValue = raw.toDouble()
        if (!doubleValue.isFinite() || doubleValue % 1.0 != 0.0) {
            return null
        }
        if (doubleValue < MIN_TIMEOUT_SECONDS || doubleValue > MAX_TIMEOUT_SECONDS) {
            return null
        }
        return doubleValue.toInt()
    }

    private fun invalidParams(reason: String): McpToolResult {
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "$toolName failed. Reason: $reason.",
            data = emptyMap<String, Any>(),
            artifacts = emptyList(),
            errorCode = McpErrorCode.INVALID_PARAMS,
        )
    }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 120
        const val MIN_TIMEOUT_SECONDS = 5
        const val MAX_TIMEOUT_SECONDS = 600
        const val CONFIRMATION_TITLE = "Confirm remote command execution"
        const val CONFIRMATION_CONFIRM_LABEL = "Run remote command"
        const val CONFIRMATION_CANCEL_LABEL = "Cancel"
    }
}
