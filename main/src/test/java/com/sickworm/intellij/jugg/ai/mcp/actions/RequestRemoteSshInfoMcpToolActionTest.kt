package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.RemoteSshInfoResult
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class RequestRemoteSshInfoMcpToolActionTest {

    @Test
    fun `blank reason returns INVALID_PARAMS without invoking forceGradleCompileHelper`() {
        var invoked = false
        val runtime = runtimeWithHelper(object : FakeForceGradleCompileHelper() {
            override fun requestRemoteSshInfo(requestedBy: String, reason: String): RemoteSshInfoResult {
                invoked = true
                return RemoteSshInfoResult(approved = true, message = "ok")
            }
        })

        val result = RequestRemoteSshInfoMcpToolAction().execute(
            mapOf("projectDir" to "/tmp/demo", "reason" to "   "),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, result.errorCode)
        assertEquals(false, invoked)
    }

    @Test
    fun `denied approval returns INTERNAL_ERROR with empty data and zero credential leak`() {
        var capturedRequester: String? = null
        var capturedReason: String? = null
        val runtime = runtimeWithHelper(object : FakeForceGradleCompileHelper() {
            override fun requestRemoteSshInfo(requestedBy: String, reason: String): RemoteSshInfoResult {
                capturedRequester = requestedBy
                capturedReason = reason
                return RemoteSshInfoResult(
                    approved = false,
                    message = "User rejected SSH credential request",
                    user = "secret-user",
                    ip = "10.0.0.1",
                    port = 22,
                    password = "super-secret-password",
                    sshLoginCommand = "ssh secret-user@10.0.0.1",
                )
            }
        })

        val result = RequestRemoteSshInfoMcpToolAction().execute(
            mapOf("projectDir" to "/tmp/demo", "reason" to "  inspect build host  "),
            runtime,
        )

        assertEquals("mcp_agent", capturedRequester)
        assertEquals("inspect build host", capturedReason)
        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, result.errorCode)
        assertEquals(emptyMap<String, Any>(), result.data)
    }

    @Test
    fun `approved request trims requestedBy and returns SSH credentials`() {
        var capturedRequester: String? = null
        val runtime = runtimeWithHelper(object : FakeForceGradleCompileHelper() {
            override fun requestRemoteSshInfo(requestedBy: String, reason: String): RemoteSshInfoResult {
                capturedRequester = requestedBy
                return RemoteSshInfoResult(
                    approved = true,
                    message = "Approved",
                    user = "dev",
                    ip = "192.168.1.10",
                    port = 2222,
                    password = "pw",
                    sshLoginCommand = "ssh dev@192.168.1.10 -p 2222",
                )
            }
        })

        val result = RequestRemoteSshInfoMcpToolAction().execute(
            mapOf("projectDir" to "/tmp/demo", "reason" to "debug", "requestedBy" to "  ci_bot  "),
            runtime,
        )

        assertEquals("ci_bot", capturedRequester)
        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals("dev", data["user"])
        assertEquals("192.168.1.10", data["ip"])
        assertEquals(2222, data["port"])
        assertEquals("pw", data["password"])
        assertEquals("ssh dev@192.168.1.10 -p 2222", data["sshLoginCommand"])
        assertTrue(result.errorCode == null)
    }

    private fun runtimeWithHelper(helper: ForceGradleCompileHelper): TestMcpRuntime {
        return object : TestMcpRuntime() {
            override val logger: Logger = Logger.getInstance("RequestRemoteSshInfoMcpToolActionTest")
            override val deployTargetManager: IDeployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
            override val forceGradleCompileHelper: ForceGradleCompileHelper = helper
            override val juggConfigurationRunner: IJuggConfigurationRunner = FakeJuggConfigurationRunner()
        }
    }
}
