package com.sickworm.intellij.jugg.ai.mcp

import com.sickworm.intellij.jugg.ai.mcp.actions.McpToolAction
import com.sickworm.intellij.jugg.ai.mcp.actions.McpToolActionRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRequestValidatorTest {

    private fun validatorFor(action: McpToolAction, projectDir: String = "/tmp/demo"): McpRequestValidator {
        return McpRequestValidator(projectDir, McpToolRegistry(McpToolActionRegistry(listOf(action))))
    }

    private fun schemaAction(schema: McpJsonSchemaObject): McpToolAction = object : McpToolAction {
        override val toolName: String = "sample-tool"
        override val definition: McpToolDefinition = McpToolDefinition(
            name = toolName,
            description = "Sample schema validation tool",
            inputSchema = schema,
            outputSchema = McpJsonSchemaObject(properties = emptyMap()),
        )

        override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult =
            McpToolResult(McpToolStatus.OK, "ok", emptyMap<String, Any>(), emptyList(), null)
    }

    @Test
    fun `unsupported JSON-RPC method returns MethodNotFound JSON-RPC error`() {
        val validator = validatorFor(schemaAction(McpJsonSchemaObject(properties = emptyMap())))
        val result = validator.validate(McpJsonRpcRequest(method = "resources/read", id = 1, params = null))

        assertTrue(result is McpValidationResult.Invalid)
        val invalid = result as McpValidationResult.Invalid
        assertEquals(McpErrorCode.METHOD_NOT_SUPPORTED, invalid.errorCode)
        assertTrue(invalid.isJsonRpcError)
        assertEquals(McpJsonRpc.ErrorCode.MethodNotFound, invalid.jsonRpcCode)
    }

    @Test
    fun `applyDefaults fills omitted defaults without overriding explicit values and accepts null optional fields`() {
        val schema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpJsonSchemaProperty(type = "string"),
                "mode" to McpJsonSchemaProperty(type = "string", default = "fast", `enum` = listOf("fast", "full")),
                "limit" to McpJsonSchemaProperty(type = "number", default = 10, minimum = 1.0, maximum = 100.0),
                "optionalNote" to McpJsonSchemaProperty(type = "string"),
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        )
        val validator = validatorFor(schemaAction(schema))

        val withDefaults = validator.validate(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 1,
                params = mapOf(
                    "name" to "sample-tool",
                    "arguments" to mapOf("projectDir" to "/tmp/demo", "optionalNote" to null),
                ),
            ),
        ) as McpValidationResult.ToolsCall
        assertEquals("fast", withDefaults.arguments["mode"])
        assertEquals(10, withDefaults.arguments["limit"])

        val explicit = validator.validate(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 2,
                params = mapOf(
                    "name" to "sample-tool",
                    "arguments" to mapOf("projectDir" to "/tmp/demo", "mode" to "full", "limit" to 25),
                ),
            ),
        ) as McpValidationResult.ToolsCall
        assertEquals("full", explicit.arguments["mode"])
        assertEquals(25, explicit.arguments["limit"])
    }

    @Test
    fun `validates enum, string pattern, number bounds with clean formatting, nested object, array items, and type mismatches`() {
        val schema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpJsonSchemaProperty(type = "string"),
                "mode" to McpJsonSchemaProperty(type = "string", `enum` = listOf("a", "b")),
                "tag" to McpJsonSchemaProperty(type = "string", pattern = "^[a-z]+-[0-9]+$"),
                "score" to McpJsonSchemaProperty(type = "number", minimum = 0.0, maximum = 10.5),
                "enabled" to McpJsonSchemaProperty(type = "boolean"),
                "nested" to McpJsonSchemaProperty(
                    type = "object",
                    properties = mapOf("id" to McpJsonSchemaProperty(type = "string")),
                    required = listOf("id"),
                    additionalProperties = false,
                ),
                "items" to McpJsonSchemaProperty(
                    type = "array",
                    items = McpJsonSchemaProperty(type = "number", minimum = 1.0),
                ),
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        )
        val validator = validatorFor(schemaAction(schema))

        fun call(args: Map<String, Any?>): McpValidationResult.Invalid {
            val res = validator.validate(
                McpJsonRpcRequest(
                    method = McpJsonRpc.Method.ToolsCall,
                    id = 1,
                    params = mapOf("name" to "sample-tool", "arguments" to args),
                ),
            )
            assertTrue("Expected Invalid for $args, got $res", res is McpValidationResult.Invalid)
            return res as McpValidationResult.Invalid
        }

        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "mode" to "c")).message.contains("must be one of a, b"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "tag" to "BAD")).message.contains("does not match required pattern"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "score" to -1)).message.contains("must be >= 0"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "score" to 11)).message.contains("must be <= 10.5"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "enabled" to "yes")).message.contains("enabled must be boolean"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "nested" to "not-map")).message.contains("nested must be object"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "nested" to emptyMap<String, Any?>())).message.contains("id is required"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "nested" to mapOf("id" to "1", "extra" to true))).message.contains("Unknown argument(s): extra"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "items" to "not-list")).message.contains("items must be array"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "items" to listOf(2, 0))).message.contains("items[1] must be >= 1"))
        assertTrue(call(mapOf("projectDir" to "/tmp/demo", "items" to listOf(2, "bad"))).message.contains("items[1] must be number"))
    }
}
