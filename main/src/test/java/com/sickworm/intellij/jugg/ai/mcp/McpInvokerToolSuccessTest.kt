package com.sickworm.intellij.jugg.ai.mcp

import com.sickworm.intellij.jugg.ai.mcp.actions.McpToolActionRegistry
import com.sickworm.intellij.jugg.ide.controlpanel.JuggControlPanelModel
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.mock.TestPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import org.junit.Assert
import org.junit.Test

class McpInvokerToolSuccessTest : McpInvokerTestBase() {

    @Test
    fun testToolCallRecordsStructuredLifecycleEvents() {
        val model = JuggControlPanelModel()
        val invoker = newToolInvoker(eventModel = model)

        invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 4,
                params = mapOf(
                    "name" to "compile",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA"),
                ),
            )
        )

        val events = model.snapshot().recentEvents
        Assert.assertEquals(2, events.size)
        Assert.assertEquals(listOf("MCP request", "MCP response"), events.map { it.title })
        Assert.assertEquals(listOf(JuggEvent.Status.STARTED, JuggEvent.Status.SUCCEEDED), events.map { it.status })
        Assert.assertTrue(events.all { it.source == JuggEvent.Source.MCP })
        Assert.assertFalse(events.any { it.detail.orEmpty().contains("/tmp/projectA") })
        Assert.assertTrue(events.first().detail.orEmpty().contains("{}"))
        Assert.assertTrue(events.last().detail.orEmpty().contains("\"status\":\"OK\""))
        Assert.assertTrue(events.last().detail.orEmpty().contains("\"isCompileSuccess\":true"))
        Assert.assertTrue(events.last().isTaskTerminal)
    }

    @Test
    fun testToolCallLogIncludesArgumentsAndRedactsSensitiveResponseContent() {
        val model = JuggControlPanelModel()
        val sensitiveRegistry = McpToolRegistry(
            McpToolActionRegistry(
                listOf(
                    fakeAction("remote-command", McpToolActionRegistry().getAction("remote-command")!!.definition) { _ ->
                        McpToolResult(
                            McpToolStatus.OK,
                            "remote-command executed successfully (exit code 0).",
                            mapOf(
                                "exitCode" to 0,
                                "password" to "top-secret",
                            ),
                            emptyList(),
                            null,
                        )
                    }
                )
            )
        )
        val invoker = McpToolInvoker("/tmp/projectA", McpRuntimeHolder.runtime, sensitiveRegistry, eventModel = model)

        invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 41,
                params = mapOf(
                    "name" to "remote-command",
                    "arguments" to mapOf(
                        "projectDir" to "/tmp/projectA",
                        "command" to "echo hi",
                        "reason" to "manual troubleshooting",
                        "confirm" to true,
                    ),
                ),
            )
        )

        val events = model.snapshot().recentEvents
        Assert.assertTrue(events.first().detail.orEmpty().contains("\"reason\":\"manual troubleshooting\""))
        Assert.assertFalse(events.any { it.detail.orEmpty().contains("/tmp/projectA") })
        Assert.assertTrue(events.last().detail.orEmpty().contains("\"password\":\"[REDACTED]\""))
        Assert.assertFalse(events.last().detail.orEmpty().contains("top-secret"))
    }

    @Test
    fun testListProjectsAcceptedWithoutProjectDir() {
        val invoker = newBaseInvoker()
        PlatformApi.impl = TestPlatformApi()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 1,
                params = mapOf(
                    "name" to "list-projects",
                    "arguments" to emptyMap<String, Any?>(),
                )
            )
        )

        Assert.assertNull(response.error)
        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testVersionAcceptedWithoutProjectDir() {
        val invoker = newBaseInvoker()
        PlatformApi.impl = TestPlatformApi()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 2,
                params = mapOf(
                    "name" to "version",
                    "arguments" to emptyMap<String, Any?>(),
                )
            )
        )

        Assert.assertNull(response.error)
        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
        Assert.assertTrue(result.content.first().text.contains("version executed successfully"))
    }

    @Test
    fun testCompileToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 5,
                params = mapOf(
                    "name" to "compile",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
        Assert.assertTrue(result.content.first().text.contains("compile executed successfully"))
        Assert.assertFalse(result.content.first().text.contains("structuredContent="))
    }

    @Test
    fun testDeployToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 6,
                params = mapOf(
                    "name" to "deploy",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
        Assert.assertTrue(result.content.first().text.contains("deploy executed successfully"))
    }

    @Test
    fun testCleanReinstallToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 7,
                params = mapOf(
                    "name" to "clean-reinstall",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
        Assert.assertTrue(result.content.first().text.contains("clean-reinstall executed successfully"))
    }

    @Test
    fun testForceGradleCompileToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 8,
                params = mapOf(
                    "name" to "gradle-build",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testGetCompileStatusToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 81,
                params = mapOf(
                    "name" to "get-compile-status",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA", "jobId" to "job-1")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testRemoteCommandToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 82,
                params = mapOf(
                    "name" to "remote-command",
                    "arguments" to mapOf(
                        "projectDir" to "/tmp/projectA",
                        "command" to "pwd",
                        "reason" to "manual troubleshooting",
                        "confirm" to true,
                    )
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testDeviceListToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 9,
                params = mapOf(
                    "name" to "devices",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testScreenshotToolCallNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 10,
                params = mapOf(
                    "name" to "screenshot",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testStartRecordToolCallNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 11,
                params = mapOf(
                    "name" to "record-start",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testStopRecordToolCallNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 111,
                params = mapOf(
                    "name" to "record-stop",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA", "sessionId" to "rec_123")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testLayoutDumpToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 12,
                params = mapOf(
                    "name" to "layout-dump",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testActivityStackToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 19,
                params = mapOf(
                    "name" to "activity-stack",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
        val data = result.structuredContent["data"] as Map<*, *>
        Assert.assertEquals("com.example.app/.MainActivity", data["topActivity"])
        val activities = data["activities"] as List<*>
        Assert.assertFalse(activities.isEmpty())
    }

    @Test
    fun testStartAppToolCallNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 13,
                params = mapOf(
                    "name" to "start-app",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testStartActivityToolCallNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 17,
                params = mapOf(
                    "name" to "start-activity",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA", "activity" to ".MainActivity")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testStartActivityWithIntentArgsNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 18,
                params = mapOf(
                    "name" to "start-activity",
                    "arguments" to mapOf(
                        "projectDir" to "/tmp/projectA",
                        "packageName" to "com.example.myapplication",
                        "activity" to ".MainActivity",
                        "action" to "android.intent.action.VIEW",
                        "categories" to listOf("android.intent.category.DEFAULT"),
                        "data" to "app://detail/123",
                        "mimeType" to "text/plain",
                        "flags" to listOf("0x10000000"),
                        "extras" to mapOf(
                            "from" to "mcp",
                            "count" to 3,
                            "debug" to true,
                        ),
                        "user" to 0,
                    )
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testFigmaLayoutVerifyNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 15,
                params = mapOf(
                    "name" to "figma-layout-verify",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA", "figmaJsonPath" to "/tmp/figma.json")
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testLayoutVerifyNotRegistered() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 19,
                params = mapOf(
                    "name" to "layout-verify",
                    "arguments" to mapOf(
                        "projectDir" to "/tmp/projectA",
                        "checks" to listOf(
                            mapOf(
                                "target" to mapOf("text" to "Submit"),
                                "type" to "property",
                                "property" to "exists",
                                "value" to true,
                            )
                        )
                    )
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertTrue(result.isError)
        Assert.assertEquals(McpToolStatus.ERROR, result.structuredContent["status"])
        Assert.assertEquals(McpErrorCode.TOOL_NOT_FOUND, result.structuredContent["errorCode"])
    }

    @Test
    fun testDefaultRegistryDoesNotExposeLayoutVerify() {
        val toolNames = McpToolActionRegistry.defaultActions().map { it.toolName }

        Assert.assertFalse(toolNames.contains(McpToolActionRegistry.ToolNames.LAYOUT_VERIFY))
    }

    @Test
    fun testTapToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 14,
                params = mapOf(
                    "name" to "tap",
                    "arguments" to mapOf("projectDir" to "/tmp/projectA", "x" to 100, "y" to 200)
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
    }

    @Test
    fun testWaitLogsToolCallSuccess() {
        val invoker = newToolInvoker()
        val response = invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 20,
                params = mapOf(
                    "name" to "wait-logs",
                    "arguments" to mapOf(
                        "projectDir" to "/tmp/projectA",
                        "marker" to "\\[JUGG_AR\\] DONE",
                    )
                )
            )
        )

        val result = response.result as McpToolCallResult
        Assert.assertFalse(result.isError)
        Assert.assertEquals(McpToolStatus.OK, result.structuredContent["status"])
        val data = result.structuredContent["data"] as Map<*, *>
        Assert.assertEquals("marker", data["stopReason"])
    }

    @Test
    fun testPanelLoggingStripsSettingsValueRedactsNestedSecretsAndTruncatesLongOutput() {
        val model = JuggControlPanelModel()
        val settingsAction = object : com.sickworm.intellij.jugg.ai.mcp.actions.McpToolAction {
            override val toolName: String = McpToolActionRegistry.ToolNames.SETTINGS
            override val definition: McpToolDefinition = McpToolDefinition(
                name = toolName,
                description = "settings",
                inputSchema = McpJsonSchemaObject(
                    properties = mapOf(
                        "projectDir" to McpJsonSchemaProperty(type = "string"),
                        "key" to McpJsonSchemaProperty(type = "string"),
                        "value" to McpJsonSchemaProperty(type = "string"),
                    ),
                    required = listOf("projectDir"),
                    additionalProperties = false,
                ),
                outputSchema = McpJsonSchemaObject(properties = emptyMap()),
            )

            override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
                return McpToolResult(
                    status = McpToolStatus.OK,
                    message = "ok",
                    data = mapOf(
                        "nested" to mapOf(
                            "api_key" to "k-123",
                            "privateKey" to "pk-456",
                            "environmentVariables" to "A=1",
                            "authorization" to "Bearer xyz",
                            "projectDir" to "/tmp/projectA",
                        ),
                        "list" to listOf(mapOf("token" to "tok-789")),
                        "blob" to "x".repeat(5_000),
                    ),
                    artifacts = emptyList(),
                    errorCode = null,
                )
            }
        }
        val invoker = McpToolInvoker(
            currentProjectDir = "/tmp/projectA",
            runtime = McpRuntimeHolder.runtime!!,
            toolRegistry = McpToolRegistry(McpToolActionRegistry(listOf(settingsAction))),
            eventModel = model,
        )

        invoker.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 99,
                params = mapOf(
                    "name" to McpToolActionRegistry.ToolNames.SETTINGS,
                    "arguments" to mapOf(
                        "projectDir" to "/tmp/projectA",
                        "key" to "remoteSshPassword",
                        "value" to "my-raw-secret-value",
                    ),
                ),
            ),
        )

        val events = model.snapshot().recentEvents
        Assert.assertEquals(2, events.size)
        val requestDetail = events[0].detail.orEmpty()
        Assert.assertFalse("settings request log must strip arguments.value", requestDetail.contains("my-raw-secret-value"))
        Assert.assertTrue(requestDetail.contains("\"key\":\"remoteSshPassword\""))

        val responseDetail = events[1].detail.orEmpty()
        Assert.assertFalse(responseDetail.contains("k-123"))
        Assert.assertFalse(responseDetail.contains("pk-456"))
        Assert.assertFalse(responseDetail.contains("A=1"))
        Assert.assertFalse(responseDetail.contains("Bearer xyz"))
        Assert.assertFalse(responseDetail.contains("tok-789"))
        Assert.assertFalse(responseDetail.contains("/tmp/projectA"))
        Assert.assertTrue(responseDetail.contains("[REDACTED]"))
        Assert.assertTrue("Long panel payload must truncate with ellipsis", responseDetail.endsWith("…"))
    }

    @Test
    fun testThrowingActionRecordsTerminalFailedEventBeforeRethrowing() {
        val model = JuggControlPanelModel()
        val failingAction = object : com.sickworm.intellij.jugg.ai.mcp.actions.McpToolAction {
            override val toolName: String = "boom-tool"
            override val definition: McpToolDefinition = McpToolDefinition(
                name = toolName,
                description = "boom",
                inputSchema = McpJsonSchemaObject(
                    properties = mapOf("projectDir" to McpJsonSchemaProperty(type = "string")),
                    required = listOf("projectDir"),
                    additionalProperties = false,
                ),
                outputSchema = McpJsonSchemaObject(properties = emptyMap()),
            )

            override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
                throw IllegalStateException("action exploded")
            }
        }
        val invoker = McpToolInvoker(
            currentProjectDir = "/tmp/projectA",
            runtime = McpRuntimeHolder.runtime!!,
            toolRegistry = McpToolRegistry(McpToolActionRegistry(listOf(failingAction))),
            eventModel = model,
        )

        try {
            invoker.invokeMcp(
                McpJsonRpcRequest(
                    method = McpJsonRpc.Method.ToolsCall,
                    id = 100,
                    params = mapOf("name" to "boom-tool", "arguments" to mapOf("projectDir" to "/tmp/projectA")),
                ),
            )
            Assert.fail("Expected IllegalStateException to propagate")
        } catch (expected: IllegalStateException) {
            Assert.assertEquals("action exploded", expected.message)
        }

        val events = model.snapshot().recentEvents
        Assert.assertEquals(2, events.size)
        Assert.assertEquals(JuggEvent.Status.STARTED, events[0].status)
        Assert.assertEquals(JuggEvent.Status.FAILED, events[1].status)
        Assert.assertTrue(events[1].isTaskTerminal)
        Assert.assertTrue(events[1].detail.orEmpty().contains("action exploded"))
    }
}
