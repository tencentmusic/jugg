package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpc
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcResponse
import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import com.sickworm.intellij.jugg.ai.mcp.McpRequestValidator
import com.sickworm.intellij.jugg.ai.mcp.McpResultMapper
import com.sickworm.intellij.jugg.ai.mcp.McpToolRegistry
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.McpValidationResult
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class ExecMcpToolActionTest {

    private val action = ExecMcpToolAction()

    private fun stubRuntime(): IMcpRuntime {
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        val targetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(runtime.logger).thenReturn(Logger.getInstance("ExecMcpToolActionTest"))
        Mockito.`when`(runtime.projectDir).thenReturn("/tmp/project")
        Mockito.`when`(runtime.compileContext).thenReturn(null)
        Mockito.`when`(runtime.deployTargetManager).thenReturn(targetManager)
        Mockito.`when`(targetManager.getSelectedDevices()).thenReturn(emptyList())
        Mockito.`when`(targetManager.getConnectedDevices()).thenReturn(emptyList())
        return runtime
    }

    @Test
    fun `rejects blank code invalid lang invalid thread and missing compile context`() {
        val runtime = stubRuntime()

        val blankCode = action.execute(mapOf("projectDir" to "/tmp/project", "code" to "   "), runtime)
        assertEquals(McpToolStatus.ERROR, blankCode.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, blankCode.errorCode)

        val badLang = action.execute(
            mapOf("projectDir" to "/tmp/project", "code" to "1", "lang" to "groovy"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, badLang.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, badLang.errorCode)

        val badThread = action.execute(
            mapOf("projectDir" to "/tmp/project", "code" to "1", "thread" to "io"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, badThread.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, badThread.errorCode)

        val noContext = action.execute(
            mapOf("projectDir" to "/tmp/project", "code" to "ctx.topActivity"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, noContext.status)
        assertEquals(McpErrorCode.FEATURE_NOT_SUPPORTED, noContext.errorCode)
        assertTrue(noContext.message.contains("compile context"))
    }

    @Test
    fun `enforces 5-mode mutual exclusion and breakpoint parameter rules`() {
        val runtime = stubRuntime()

        // No mode selected.
        val empty = action.execute(mapOf("projectDir" to "/tmp/project"), runtime)
        assertEquals(McpErrorCode.INVALID_PARAMS, empty.errorCode)

        // Mutually exclusive management/install modes.
        val atAndPoll = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "poll" to "p_1"),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, atAndPoll.errorCode)

        val listAndClear = action.execute(
            mapOf("projectDir" to "/tmp/project", "list" to true, "clear" to "all"),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, listAndClear.errorCode)

        val pollWithCode = action.execute(
            mapOf("projectDir" to "/tmp/project", "poll" to "p_1", "code" to "1"),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, pollWithCode.errorCode)

        val pollWithDepth = action.execute(
            mapOf("projectDir" to "/tmp/project", "poll" to "p_1", "depth" to 2),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, pollWithDepth.errorCode)

        // Breakpoint-specific restrictions.
        val atWithThread = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "thread" to "main"),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, atWithThread.errorCode)
        assertTrue(atWithThread.message.contains("thread"))

        val atWithTimeout = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "timeoutMs" to 1000),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, atWithTimeout.errorCode)

        val atWithVarsAndCode = action.execute(
            mapOf(
                "projectDir" to "/tmp/project",
                "at" to "com.example.Foo#bar",
                "vars" to listOf("x"),
                "code" to "ctx.self",
            ),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, atWithVarsAndCode.errorCode)

        val atWithEmptyVars = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "vars" to emptyList<String>()),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, atWithEmptyVars.errorCode)

        val atSnapshotWithAllowWrite = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "allowWrite" to false),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, atSnapshotWithAllowWrite.errorCode)

        // Immediate mode rejects breakpoint-only options.
        val immediateWithVars = action.execute(
            mapOf("projectDir" to "/tmp/project", "code" to "1", "vars" to listOf("x")),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, immediateWithVars.errorCode)

        val immediateWithMaxHits = action.execute(
            mapOf("projectDir" to "/tmp/project", "code" to "1", "maxHits" to 5),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, immediateWithMaxHits.errorCode)

        // Invalid `at` target fails fast before compile/device access.
        val badAt = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "NotATarget"),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, badAt.errorCode)

        // `at` + `code` requires compileContext.
        val atCodeNoContext = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "code" to "ctx.self"),
            runtime,
        )
        assertEquals(McpErrorCode.FEATURE_NOT_SUPPORTED, atCodeNoContext.errorCode)
        assertTrue(atCodeNoContext.message.contains("compile context"))
    }

    @Test
    fun `McpRequestValidator does not inject conflicting defaults across all 6 exec modes`() {
        val validator = McpRequestValidator("/tmp/project", McpToolRegistry())
        val runtime = stubRuntime()

        val validPayloads = listOf(
            mapOf("projectDir" to "/tmp/project", "code" to "1"),
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar"),
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "code" to "ctx.self"),
            mapOf("projectDir" to "/tmp/project", "poll" to "p_123_abcdef_1"),
            mapOf("projectDir" to "/tmp/project", "list" to true),
            mapOf("projectDir" to "/tmp/project", "clear" to "all"),
        )

        for (payload in validPayloads) {
            val req = McpJsonRpcRequest(
                id = 1,
                method = McpJsonRpc.Method.ToolsCall,
                params = mapOf("name" to "exec", "arguments" to payload),
            )
            val validated = validator.validate(req)
            assertTrue("Expected valid MCP request for $payload, got $validated", validated is McpValidationResult.ToolsCall)
            val result = action.execute((validated as McpValidationResult.ToolsCall).arguments, runtime)
            assertNotEquals(
                "Schema defaults must not trigger INVALID_PARAMS for valid mode $payload: ${result.message}",
                McpErrorCode.INVALID_PARAMS,
                result.errorCode,
            )
        }
    }

    @Test
    fun `jsonElementToKotlinValue preserves explicit nulls and 64-bit Long precision`() {
        val parsed = ExecMcpToolAction.parseJsonToKotlinValue(
            """{"self":null,"locals":{"x":null,"id":9007199254740993,"pi":3.14}}"""
        ) as Map<*, *>

        assertTrue(parsed.containsKey("self"))
        assertNull(parsed["self"])
        val locals = parsed["locals"] as Map<*, *>
        assertTrue(locals.containsKey("x"))
        assertNull(locals["x"])
        assertEquals(9007199254740993L, locals["id"])
        assertEquals(3.14, locals["pi"])
    }

    @Test
    fun `extractPinnedPidFromProbeId and strict ARM ABI whitelist behave accurately`() {
        assertEquals(4321, ExecMcpToolAction.extractPinnedPidFromProbeId("p_4321_a1b2c3_1"))
        assertNull(ExecMcpToolAction.extractPinnedPidFromProbeId("p_1"))
        assertNull(ExecMcpToolAction.extractPinnedPidFromProbeId("p_0_a1b2c3_1"))

        assertTrue(ExecMcpToolAction.isSupportedArmAbi("arm64-v8a"))
        assertTrue(ExecMcpToolAction.isSupportedArmAbi("armeabi-v7a"))
        assertFalse(ExecMcpToolAction.isSupportedArmAbi("armeabi"))
        assertFalse(ExecMcpToolAction.isSupportedArmAbi("x86_64"))
        assertFalse(ExecMcpToolAction.isSupportedArmAbi("x86"))
    }

    @Test
    fun `rejects fractional numeric params and packageName mismatch`() {
        val runtime = stubRuntime()

        val fracMaxHits = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "maxHits" to 1.9),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, fracMaxHits.errorCode)

        val fracDepth = action.execute(
            mapOf("projectDir" to "/tmp/project", "at" to "com.example.Foo#bar", "depth" to 2.5),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, fracDepth.errorCode)

        val fracTimeout = action.execute(
            mapOf("projectDir" to "/tmp/project", "code" to "1", "timeoutMs" to 100.5),
            runtime,
        )
        assertEquals(McpErrorCode.INVALID_PARAMS, fracTimeout.errorCode)

        // Package identity validation in probe_status rejects missing/blank and mismatched packageName.
        assertNull(ExecMcpToolAction.validateReportedPackage("com.example.app", "com.example.app", 123))
        val missing = ExecMcpToolAction.validateReportedPackage("com.example.app", null, 123)
        assertTrue(missing != null && missing.status == McpToolStatus.ERROR)
        assertTrue(missing!!.message.contains("did not report packageName"))
        val blank = ExecMcpToolAction.validateReportedPackage("com.example.app", "   ", 123)
        assertTrue(blank != null && blank.status == McpToolStatus.ERROR)
        val mismatch = ExecMcpToolAction.validateReportedPackage("com.example.app", "com.example.app.debug", 123)
        assertTrue(mismatch != null && mismatch.status == McpToolStatus.ERROR)
        assertTrue(mismatch!!.message.contains("package mismatch"))
    }

    @Test
    fun `McpLocalServer preserves explicit nulls in exec HTTP response`() {
        assertTrue(McpLocalServer.shouldPreserveNulls(McpJsonRpc.Method.ToolsCall, "exec"))

        val parsed = ExecMcpToolAction.parseJsonToKotlinValue(
            """{"self":null,"locals":{"x":null,"id":9007199254740993}}"""
        )
        val response: McpJsonRpcResponse = McpResultMapper().toolSuccess(
            id = 1,
            toolResult = com.sickworm.intellij.jugg.ai.mcp.McpToolResult(
                status = McpToolStatus.OK,
                message = "ok",
                data = mapOf("hits" to listOf(parsed)),
            ),
        )
        val wireJson = McpLocalServer.serializeResponse(response, includeNulls = true)
        assertTrue("Expected '\"self\":null' in HTTP response, got: $wireJson", wireJson.contains("\"self\":null"))
        assertTrue("Expected '\"x\":null' in HTTP response, got: $wireJson", wireJson.contains("\"x\":null"))
        assertTrue("Expected exact 64-bit Long in HTTP response, got: $wireJson", wireJson.contains("9007199254740993"))
    }

    @Test
    fun `withDispatchCaution preserves no-blind-retry guidance even when device is backgrounded or sleeping`() {
        val backgrounded = com.sickworm.intellij.jugg.ai.mcp.McpToolResult(
            status = McpToolStatus.ERROR,
            message = "exec failed. Reason: target app is not in foreground; Bring the target app to foreground and retry.",
            errorCode = McpErrorCode.APP_NOT_FOREGROUND,
        )
        val wrapped = action.withDispatchCaution(
            backgrounded,
            "Probe for 'Foo#bar' may already be installed in pid=4321; run `exec --list` (and check the returned pid) to verify before retrying.",
        )
        assertEquals(McpErrorCode.APP_NOT_FOREGROUND, wrapped.errorCode)
        assertFalse(wrapped.message.contains("and retry."))
        assertTrue(wrapped.message.contains("may already be installed in pid=4321"))
        assertTrue(wrapped.message.contains("exec --list"))
    }
}
