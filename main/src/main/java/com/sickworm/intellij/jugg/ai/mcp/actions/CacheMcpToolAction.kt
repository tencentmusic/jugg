package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.project.runtime.CacheOperationResult
import com.sickworm.intellij.jugg.project.runtime.ProjectDirNormalizer

/**
 * Project-scoped MCP tool `cache` for cross-worktree cache copy and same-directory snapshot save,
 * restore, list, and drop operations.
 */
class CacheMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.CACHE

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Copy compilation cache from another local checkout, or save, restore, list, and drop bounded compilation cache snapshots.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "action" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Cache operation: copy, save, restore, list, or drop.",
                    `enum` = listOf("copy", "save", "restore", "list", "drop"),
                ),
                "sourceProjectDir" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Source Gradle project root directory (required and allowed only for action=copy).",
                ),
                "name" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Optional named snapshot slot (allowed only for action=save and action=restore). Named snapshots are protected from automatic eviction.",
                ),
                "id" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Immutable snapshot ID reported by list (required for action=drop; optional for action=restore and mutually exclusive with name).",
                ),
                "all" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "List snapshots across all projects in the active global root, including removed directories (allowed only for action=list).",
                ),
            ),
            required = listOf("projectDir", "action"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val requestedProjectDir = arguments["projectDir"] as? String
        if (requestedProjectDir.isNullOrBlank() ||
            !ProjectDirNormalizer.projectDirEquals(requestedProjectDir, runtime.projectDir)
        ) {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "cache failed. Reason: requested projectDir does not match the target runtime project.",
                errorCode = McpErrorCode.PROJECT_NOT_INITIALIZED,
            )
        }

        val action = arguments["action"] as? String
            ?: return invalidParams("action is required.")

        val allowedKeys = when (action) {
            "copy" -> setOf("projectDir", "action", "sourceProjectDir")
            "save" -> setOf("projectDir", "action", "name")
            "restore" -> setOf("projectDir", "action", "name", "id")
            "list" -> setOf("projectDir", "action", "all")
            "drop" -> setOf("projectDir", "action", "id")
            else -> return invalidParams("Unknown cache action: $action.")
        }
        val extraKeys = arguments.keys.filter { it !in allowedKeys }
        if (extraKeys.isNotEmpty()) {
            return invalidParams("Argument(s) not allowed for cache $action: ${extraKeys.joinToString(", ")}.")
        }

        // Validate per-action required arguments and types before checking runtime capability.
        val normalizedSourceDir: String?
        val snapshotName: String?
        val listAll: Boolean
        val snapshotId: String?
        when (action) {
            "copy" -> {
                val rawSource = arguments["sourceProjectDir"] as? String
                if (rawSource.isNullOrBlank()) {
                    return invalidParams("sourceProjectDir is required for cache copy.")
                }
                normalizedSourceDir = ProjectDirNormalizer.normalizeProjectDir(rawSource)
                snapshotName = null
                listAll = false
                snapshotId = null
            }
            "save" -> {
                if (arguments.containsKey("name")) {
                    val rawName = arguments["name"] as? String
                    if (rawName.isNullOrBlank()) {
                        return invalidParams("name must be a non-empty string when specified.")
                    }
                    snapshotName = rawName
                } else {
                    snapshotName = null
                }
                normalizedSourceDir = null
                listAll = false
                snapshotId = null
            }
            "restore" -> {
                if (arguments.containsKey("name") && arguments.containsKey("id")) {
                    return invalidParams("Specify either name or id for cache restore, not both.")
                }
                if (arguments.containsKey("name")) {
                    val rawName = arguments["name"] as? String
                    if (rawName.isNullOrBlank()) {
                        return invalidParams("name must be a non-empty string when specified.")
                    }
                    snapshotName = rawName
                    snapshotId = null
                } else if (arguments.containsKey("id")) {
                    val rawId = arguments["id"] as? String
                    if (rawId.isNullOrBlank()) {
                        return invalidParams("id must be a non-empty string when specified.")
                    }
                    snapshotName = null
                    snapshotId = rawId
                } else {
                    snapshotName = null
                    snapshotId = null
                }
                normalizedSourceDir = null
                listAll = false
            }
            "list" -> {
                if (arguments.containsKey("all") && arguments["all"] !is Boolean) {
                    return invalidParams("all must be a boolean when specified.")
                }
                listAll = (arguments["all"] as? Boolean) ?: false
                normalizedSourceDir = null
                snapshotName = null
                snapshotId = null
            }
            "drop" -> {
                val rawId = arguments["id"] as? String
                if (rawId.isNullOrBlank()) {
                    return invalidParams("id is required for cache drop.")
                }
                snapshotId = rawId
                normalizedSourceDir = null
                snapshotName = null
                listAll = false
            }
            else -> return invalidParams("Unknown cache action: $action.")
        }

        val manager = runtime.cacheManager ?: return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "Compilation cache management is not supported by this Jugg Runtime.",
            errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
        )

        var migrationSummary: String? = null
        if (action == "copy") {
            val initResult = runtime.ensureProjectInitializedForCacheCopy()
            migrationSummary = initResult.migrationSummary?.takeIf { it.isNotBlank() }
            if (initResult.errorMessage != null) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "cache copy failed: ${initResult.errorMessage}",
                    data = mapOf("reason" to "projectInitializationFailed"),
                    errorCode = McpErrorCode.PROJECT_NOT_INITIALIZED,
                )
            }
        }

        val operationResult: CacheOperationResult = try {
            when (action) {
                "copy" -> manager.copyFrom(normalizedSourceDir!!)
                "save" -> manager.saveSnapshot(snapshotName)
                "restore" -> manager.restoreSnapshot(name = snapshotName, id = snapshotId)
                "list" -> manager.listSnapshots(listAll)
                "drop" -> manager.dropSnapshot(snapshotId!!)
                else -> return invalidParams("Unknown cache action: $action.")
            }
        } catch (e: Exception) {
            runtime.logger.warn("cache $action failed unexpectedly", e)
            val errData = linkedMapOf<String, Any?>("reason" to "${action}Failed")
            if (migrationSummary != null) {
                errData["runConfigMigrationSummary"] = migrationSummary
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "cache $action failed: ${e.message ?: e.javaClass.simpleName}",
                data = errData,
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        }

        return mapResult(operationResult, migrationSummary)
    }

    private fun mapResult(result: CacheOperationResult, migrationSummary: String? = null): McpToolResult {
        if (result.isSuccess) {
            val payload = if (migrationSummary != null) {
                linkedMapOf<String, Any?>().apply {
                    putAll(result.data)
                    put("runConfigMigrationSummary", migrationSummary)
                }
            } else {
                result.data
            }
            return McpToolResult(
                status = McpToolStatus.OK,
                message = result.message,
                data = payload,
            )
        }
        val errorCode = when (result.reason) {
            "INVALID_PARAMS", "detachedHeadRequiresName" -> McpErrorCode.INVALID_PARAMS
            else -> McpErrorCode.INTERNAL_ERROR
        }
        val payload = linkedMapOf<String, Any?>()
        payload.putAll(result.data)
        if (result.reason != null && !payload.containsKey("reason")) {
            payload["reason"] = result.reason
        }
        if (migrationSummary != null) {
            payload["runConfigMigrationSummary"] = migrationSummary
        }
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = result.message,
            data = payload,
            errorCode = errorCode,
        )
    }

    private fun invalidParams(reason: String): McpToolResult {
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "cache failed. Reason: $reason",
            errorCode = McpErrorCode.INVALID_PARAMS,
        )
    }
}
