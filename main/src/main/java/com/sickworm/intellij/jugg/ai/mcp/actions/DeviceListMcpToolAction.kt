package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus

/**
 * DeviceListMcpToolAction implements MCP tool `devices` and converts request arguments into tool execution and MCP result payloads.
 */
class DeviceListMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.DEVICES

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "List currently connected Android devices and selected target.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "serial" to McpToolSchemas.serialProperty,
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema.copy(
            properties = McpToolSchemas.baseOutputSchema.properties + mapOf(
                "data" to McpJsonSchemaProperty(
                    type = "object",
                    properties = mapOf(
                        "devices" to McpJsonSchemaProperty(
                            type = "array",
                            items = McpJsonSchemaProperty(
                                type = "object",
                                properties = mapOf(
                                    "serial" to McpJsonSchemaProperty(type = "string"),
                                    "name" to McpJsonSchemaProperty(type = "string"),
                                    "isOnline" to McpJsonSchemaProperty(type = "boolean"),
                                    "api" to McpJsonSchemaProperty(type = "number"),
                                    "isSelected" to McpJsonSchemaProperty(type = "boolean"),
                                ),
                                required = listOf("serial", "name", "isOnline", "api", "isSelected"),
                                additionalProperties = false,
                            )
                        )
                    ),
                    required = listOf("devices"),
                    additionalProperties = false,
                )
            )
        ),
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        return deviceListAction(runtime, arguments.deviceSerial())
    }

    private fun deviceListAction(runtime: IMcpRuntime, targetDeviceSerial: String?): McpToolResult {
        val selectedSerials = targetDeviceSerial?.let(::setOf)
            ?: runCatching {
                runtime.deployTargetManager.getSelectedDevices()
                    .map { it.serialNumber }
                    .toSet()
            }.onFailure {
                runtime.logger.debug("Read selected devices failed; list connected devices without selection", it)
            }.getOrDefault(emptySet())
        val connectedDevices = if (targetDeviceSerial == null) {
            runtime.deployTargetManager.getConnectedDevices()
        } else {
            runtime.deployTargetManager.getConnectedDevices()
                .filter { it.serialNumber == targetDeviceSerial && it.isOnline }
        }

        if (targetDeviceSerial != null && connectedDevices.isEmpty()) {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "devices failed. Reason: Device $targetDeviceSerial is not online.",
                data = mapOf("devices" to emptyList<Any>()),
                artifacts = emptyList(),
                errorCode = McpErrorCode.NO_DEVICE,
            )
        }

        val devices = connectedDevices.map { device ->
            mapOf(
                "serial" to device.serialNumber,
                "name" to device.name,
                "isOnline" to device.isOnline,
                "api" to device.version.apiLevel,
                "isSelected" to selectedSerials.contains(device.serialNumber),
            )
        }

        return McpToolResult(
            status = McpToolStatus.OK,
            message = "devices executed successfully.",
            data = mapOf("devices" to devices),
            artifacts = emptyList(),
            errorCode = null,
        )
    }
}
