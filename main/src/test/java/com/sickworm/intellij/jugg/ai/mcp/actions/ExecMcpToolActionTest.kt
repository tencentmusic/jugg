package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class ExecMcpToolActionTest {

    private val action = ExecMcpToolAction()

    private fun stubRuntime(): IMcpRuntime {
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        Mockito.`when`(runtime.logger).thenReturn(Logger.getInstance("ExecMcpToolActionTest"))
        Mockito.`when`(runtime.projectDir).thenReturn("/tmp/project")
        Mockito.`when`(runtime.compileContext).thenReturn(null)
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
    fun `withDispatchCaution preserves no-blind-retry guidance even when device is backgrounded or sleeping`() {
        val backgrounded = com.sickworm.intellij.jugg.ai.mcp.McpToolResult(
            status = McpToolStatus.ERROR,
            message = "exec failed. Reason: target app is not in foreground; Bring the target app to foreground and retry.",
            errorCode = McpErrorCode.APP_NOT_FOREGROUND,
        )
        val wrapped = action.withDispatchCaution(
            backgrounded,
            "Probe execution may already have started on device; avoid blindly retrying mutating code.",
        )
        assertEquals(McpErrorCode.APP_NOT_FOREGROUND, wrapped.errorCode)
        assertTrue(!wrapped.message.contains("and retry."))
        assertTrue(wrapped.message.contains("may already have started on device"))
    }
}
