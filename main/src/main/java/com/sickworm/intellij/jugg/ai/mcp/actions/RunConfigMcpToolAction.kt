package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.runtime.IRunConfigManager
import com.sickworm.intellij.jugg.project.runtime.RunConfigBusyException
import com.sickworm.intellij.jugg.project.runtime.RunConfigEditor
import com.sickworm.intellij.jugg.project.runtime.RunConfigValidationException
import com.sickworm.intellij.jugg.project.runtime.toRemoteTemplate

/**
 * Project-scoped MCP tool for listing, reading, selecting, creating, updating, and deleting
 * Jugg run configurations, including remote compilation settings.
 */
class RunConfigMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.RUN_CONFIG

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "List, inspect, select, create, update, or delete project-level Jugg run configurations " +
            "(including build command, APK scripts, and remote compilation settings). " +
            "Use action=fields to inspect all editable keys and types. Credentials are redacted in output; " +
            "agents must never ask users for plaintext SSH passwords in chat.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "action" to McpJsonSchemaProperty(
                    type = "string",
                    `enum` = listOf("list", "get", "fields", "select", "create", "set", "delete"),
                    description = "Run configuration operation to execute.",
                ),
                "target" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Run configuration UUID or exact name. Optional for get/set (defaults to current); required for select/delete.",
                ),
                "name" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Unique name for a newly created run configuration (create only).",
                ),
                "from" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Optional existing configuration UUID or exact name to clone from (create only).",
                ),
                "select" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "When true, immediately select the newly created configuration as current (create only).",
                ),
                "config" to McpJsonSchemaProperty(
                    type = "object",
                    description = "Partial map of camelCase run-configuration fields to update (create/set). " +
                        "Call action=fields for all valid keys and types.",
                    additionalProperties = true,
                ),
                "unset" to McpJsonSchemaProperty(
                    type = "array",
                    description = "Editable camelCase field keys to reset to default values (set only).",
                    items = McpJsonSchemaProperty(type = "string"),
                ),
                "resetRemote" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "When true, reset all remote compilation fields to defaults before applying config/unset (set only).",
                ),
                "fromDefaultRemote" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "When true, apply global defaultCompileSettings remote fields before applying config/unset (set only).",
                ),
                "saveAsDefault" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "When true, also save the resulting remote fields to global defaultCompileSettings (create/set).",
                ),
            ),
            required = listOf("projectDir", "action"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val action = arguments["action"] as? String
            ?: return invalidParams("action is required.")
        if (action == "fields") {
            return try {
                validateAllowedArguments(action, arguments, setOf("projectDir", "action"))
                okResult(
                    "run-config fields executed successfully.",
                    withRuntimeMeta(mapOf("fields" to RunConfigEditor.fieldCatalog())),
                )
            } catch (e: RunConfigValidationException) {
                validationError(e)
            }
        }

        val manager = runtime.runConfigManager
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "$toolName is not supported by this runtime.",
                data = emptyMap<String, Any>(),
                artifacts = emptyList(),
                errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
            )

        return try {
            val payload = when (action) {
                "list" -> handleList(arguments, manager, runtime)
                "get" -> handleGet(arguments, manager, runtime)
                "select" -> handleSelect(arguments, manager, runtime)
                "create" -> handleCreate(arguments, manager, runtime)
                "set" -> handleSet(arguments, manager, runtime)
                "delete" -> handleDelete(arguments, manager, runtime)
                else -> throw RunConfigValidationException("action", "Unknown run-config action: $action")
            }
            okResult("run-config $action executed successfully.", withRuntimeMeta(payload))
        } catch (e: RunConfigValidationException) {
            validationError(e)
        } catch (e: RunConfigBusyException) {
            McpToolResult(
                status = McpToolStatus.ERROR,
                message = e.message ?: "Cannot modify run configurations while compilation is running.",
                data = emptyMap<String, Any>(),
                artifacts = emptyList(),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        } catch (e: IllegalArgumentException) {
            invalidParams(e.message ?: "Invalid run-config arguments.")
        } catch (e: Exception) {
            runtime.logger.warn("Failed to execute run-config action=$action", e)
            McpToolResult(
                status = McpToolStatus.ERROR,
                message = "run-config $action failed. Inspect the runtime log for details.",
                data = emptyMap<String, Any>(),
                artifacts = emptyList(),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        }
    }

    private fun handleList(
        arguments: Map<String, Any?>,
        manager: IRunConfigManager,
        runtime: IMcpRuntime,
    ): Map<String, Any?> {
        validateAllowedArguments("list", arguments, setOf("projectDir", "action"))
        val entries = readLocked(runtime) { manager.list() }
        val current = entries.firstOrNull { it.isCurrent }
        return linkedMapOf(
            "currentId" to current?.configuration?.id,
            "currentName" to current?.configuration?.name,
            "items" to entries.map(RunConfigEditor::toSummaryMap),
        )
    }

    private fun handleGet(
        arguments: Map<String, Any?>,
        manager: IRunConfigManager,
        runtime: IMcpRuntime,
    ): Map<String, Any?> {
        validateAllowedArguments("get", arguments, setOf("projectDir", "action", "target"))
        val target = optionalNonBlankString(arguments, "target")
        val entry = readLocked(runtime) { manager.get(target) }
        return linkedMapOf(
            "config" to RunConfigEditor.toDetailMap(entry),
        )
    }

    private fun handleSelect(
        arguments: Map<String, Any?>,
        manager: IRunConfigManager,
        runtime: IMcpRuntime,
    ): Map<String, Any?> {
        validateAllowedArguments("select", arguments, setOf("projectDir", "action", "target"))
        val target = requiredNonBlankString(arguments, "target")
        val entry = writeLocked(runtime) { manager.select(target) }
        return linkedMapOf(
            "config" to RunConfigEditor.toDetailMap(entry),
        )
    }

    private fun handleCreate(
        arguments: Map<String, Any?>,
        manager: IRunConfigManager,
        runtime: IMcpRuntime,
    ): Map<String, Any?> {
        validateAllowedArguments(
            "create",
            arguments,
            setOf("projectDir", "action", "name", "from", "select", "config", "saveAsDefault"),
        )
        val name = requiredNonBlankString(arguments, "name")
        val from = optionalNonBlankString(arguments, "from")
        val select = optionalBoolean(arguments, "select", false)
        val saveAsDefault = optionalBoolean(arguments, "saveAsDefault", false)
        val rawConfig = optionalConfigMap(arguments)
        val defaultTemplate = JuggSettings.defaultCompileSettings

        val created = writeLocked(runtime) {
            manager.create(name, from, select) { base ->
                RunConfigEditor.applyMutation(
                    base = base,
                    projectDir = runtime.projectDir,
                    rawConfig = rawConfig,
                    fromDefaultRemote = (from == null),
                    defaultTemplate = defaultTemplate,
                )
            }
        }
        if (saveAsDefault) {
            JuggSettings.defaultCompileSettings = created.configuration.toRemoteTemplate()
        }
        return linkedMapOf(
            "created" to true,
            "savedAsDefault" to saveAsDefault,
            "config" to RunConfigEditor.toDetailMap(created),
        )
    }

    private fun handleSet(
        arguments: Map<String, Any?>,
        manager: IRunConfigManager,
        runtime: IMcpRuntime,
    ): Map<String, Any?> {
        validateAllowedArguments(
            "set",
            arguments,
            setOf("projectDir", "action", "target", "config", "unset", "resetRemote", "fromDefaultRemote", "saveAsDefault"),
        )
        val target = optionalNonBlankString(arguments, "target")
        val rawConfig = optionalConfigMap(arguments)
        val unsetKeys = optionalStringList(arguments, "unset")
        val resetRemote = optionalBoolean(arguments, "resetRemote", false)
        val fromDefaultRemote = optionalBoolean(arguments, "fromDefaultRemote", false)
        val saveAsDefault = optionalBoolean(arguments, "saveAsDefault", false)

        if (rawConfig.isEmpty() && unsetKeys.isEmpty() && !resetRemote && !fromDefaultRemote && !saveAsDefault) {
            throw RunConfigValidationException(
                message = "set requires at least one change: config, unset, resetRemote, fromDefaultRemote, or saveAsDefault.",
            )
        }
        val defaultTemplate = if (fromDefaultRemote) JuggSettings.defaultCompileSettings else null

        val (updated, changed) = writeLocked(runtime) {
            manager.update(target) { base ->
                if (rawConfig.isEmpty() && unsetKeys.isEmpty() && !resetRemote && !fromDefaultRemote) {
                    RunConfigEditor.validate(base, runtime.projectDir)
                    base
                } else {
                    RunConfigEditor.applyMutation(
                        base = base,
                        projectDir = runtime.projectDir,
                        rawConfig = rawConfig,
                        unsetKeys = unsetKeys,
                        resetRemote = resetRemote,
                        fromDefaultRemote = fromDefaultRemote,
                        defaultTemplate = defaultTemplate ?: JuggSettings.defaultCompileSettings,
                    )
                }
            }
        }
        if (saveAsDefault) {
            JuggSettings.defaultCompileSettings = updated.configuration.toRemoteTemplate()
        }
        return linkedMapOf(
            "changed" to changed,
            "savedAsDefault" to saveAsDefault,
            "config" to RunConfigEditor.toDetailMap(updated),
        )
    }

    private fun handleDelete(
        arguments: Map<String, Any?>,
        manager: IRunConfigManager,
        runtime: IMcpRuntime,
    ): Map<String, Any?> {
        validateAllowedArguments("delete", arguments, setOf("projectDir", "action", "target"))
        val target = requiredNonBlankString(arguments, "target")
        val deleted = writeLocked(runtime) { manager.delete(target) }
        return linkedMapOf(
            "deletedId" to deleted.deletedId,
            "deletedName" to deleted.deletedName,
            "newCurrentId" to deleted.newCurrentId,
            "newCurrentName" to deleted.newCurrentName,
        )
    }

    private fun <T : Any> readLocked(runtime: IMcpRuntime, block: () -> T): T {
        return runtime.tryWithProjectStateLocked { block() } ?: block()
    }

    private fun <T> writeLocked(runtime: IMcpRuntime, block: () -> T): T {
        if (runtime.juggConfigurationRunner.isCompiling) {
            throw RunConfigBusyException("Cannot modify run configurations while compilation is running.")
        }
        return runtime.withProjectStateLocked {
            if (runtime.juggConfigurationRunner.isCompiling) {
                throw RunConfigBusyException("Cannot modify run configurations while compilation is running.")
            }
            block()
        }
    }

    private fun validateAllowedArguments(action: String, arguments: Map<String, Any?>, allowed: Set<String>) {
        val unexpected = arguments.keys.filterNot { it in allowed }
        if (unexpected.isNotEmpty()) {
            throw RunConfigValidationException(
                unexpected.first(),
                "Unexpected argument(s) for run-config $action: ${unexpected.joinToString(", ")}.",
            )
        }
    }

    private fun requiredNonBlankString(arguments: Map<String, Any?>, key: String): String {
        val value = arguments[key] as? String
            ?: throw RunConfigValidationException(key, "$key is required.")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw RunConfigValidationException(key, "$key cannot be blank.")
        }
        return trimmed
    }

    private fun optionalNonBlankString(arguments: Map<String, Any?>, key: String): String? {
        if (!arguments.containsKey(key) || arguments[key] == null) {
            return null
        }
        val value = arguments[key] as? String
            ?: throw RunConfigValidationException(key, "$key must be a string.")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw RunConfigValidationException(key, "$key cannot be blank.")
        }
        return trimmed
    }

    private fun optionalBoolean(arguments: Map<String, Any?>, key: String, default: Boolean): Boolean {
        if (!arguments.containsKey(key) || arguments[key] == null) {
            return default
        }
        return arguments[key] as? Boolean
            ?: throw RunConfigValidationException(key, "$key must be a boolean.")
    }

    @Suppress("UNCHECKED_CAST")
    private fun optionalConfigMap(arguments: Map<String, Any?>): Map<String, Any?> {
        if (!arguments.containsKey("config") || arguments["config"] == null) {
            return emptyMap()
        }
        val raw = arguments["config"] as? Map<*, *>
            ?: throw RunConfigValidationException("config", "config must be an object.")
        val map = LinkedHashMap<String, Any?>(raw.size)
        for ((k, v) in raw) {
            if (k !is String) {
                throw RunConfigValidationException("config", "config keys must be strings.")
            }
            map[k] = v
        }
        return map
    }

    private fun optionalStringList(arguments: Map<String, Any?>, key: String): List<String> {
        if (!arguments.containsKey(key) || arguments[key] == null) {
            return emptyList()
        }
        val raw = arguments[key] as? List<*>
            ?: throw RunConfigValidationException(key, "$key must be an array of strings.")
        return raw.mapIndexed { index, item ->
            (item as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw RunConfigValidationException("$key[$index]", "$key[$index] must be a non-empty string.")
        }
    }

    private fun withRuntimeMeta(payload: Map<String, Any?>): Map<String, Any?> {
        val info = runCatching { PlatformApi.getRuntimeInfo() }.getOrNull()
        val result = LinkedHashMap<String, Any?>(payload.size + 3)
        result["scope"] = "project"
        if (info != null) {
            result["runtimeType"] = info.runtimeType
            result["runtimeVersion"] = info.runtimeVersion
        }
        result.putAll(payload)
        return result
    }

    private fun okResult(message: String, data: Map<String, Any?>): McpToolResult {
        return McpToolResult(
            status = McpToolStatus.OK,
            message = message,
            data = data,
            artifacts = emptyList(),
            errorCode = null,
        )
    }

    private fun validationError(e: RunConfigValidationException): McpToolResult {
        val data = LinkedHashMap<String, Any?>()
        e.fieldPath?.let { data["fieldPath"] = it }
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = e.message ?: "Invalid run-config arguments.",
            data = data,
            artifacts = emptyList(),
            errorCode = McpErrorCode.INVALID_PARAMS,
        )
    }

    private fun invalidParams(reason: String): McpToolResult {
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = reason,
            data = emptyMap<String, Any>(),
            artifacts = emptyList(),
            errorCode = McpErrorCode.INVALID_PARAMS,
        )
    }
}
