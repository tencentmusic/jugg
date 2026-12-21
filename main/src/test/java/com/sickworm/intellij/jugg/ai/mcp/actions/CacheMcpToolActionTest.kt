package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.project.runtime.CacheOperationResult
import com.sickworm.intellij.jugg.project.runtime.ICompileCacheManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

class CacheMcpToolActionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `restore passes id through and rejects mutual exclusion or invalid params`() {
        val projectDir = tempFolder.newFolder("mcp-cache-proj")
        var capturedName: String? = "unset"
        var capturedId: String? = "unset"
        val manager = object : ICompileCacheManager {
            override fun copyFrom(sourceProjectDir: String) = CacheOperationResult(true, "copied", "ok")
            override fun saveSnapshot(name: String?) = CacheOperationResult(true, "saved", "ok")
            override fun restoreSnapshot(name: String?, id: String?): CacheOperationResult {
                capturedName = name
                capturedId = id
                return CacheOperationResult(
                    isSuccess = true,
                    outcome = "restored",
                    message = "restored",
                    data = mapOf("outcome" to "restored", "snapshotId" to (id ?: "default")),
                )
            }
            override fun listSnapshots(all: Boolean) = CacheOperationResult(true, "listed", "ok")
            override fun dropSnapshot(id: String) = CacheOperationResult(true, "dropped", "ok")
        }
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        Mockito.`when`(runtime.projectDir).thenReturn(projectDir.absolutePath)
        Mockito.`when`(runtime.cacheManager).thenReturn(manager)
        Mockito.`when`(runtime.logger).thenReturn(Logger.getInstance("CacheMcpToolActionTest"))

        val action = CacheMcpToolAction()

        // Valid restore by id passes id through cleanly.
        val okRes = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "restore",
                "id" to "snap_20261221120000_a1b2c3d4",
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, okRes.status)
        assertNull(capturedName)
        assertEquals("snap_20261221120000_a1b2c3d4", capturedId)

        // Mutually exclusive name + id rejected as INVALID_PARAMS.
        val bothRes = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "restore",
                "name" to "my-slot",
                "id" to "snap_20261221120000_a1b2c3d4",
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, bothRes.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, bothRes.errorCode)

        // Blank id rejected as INVALID_PARAMS.
        val blankIdRes = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "restore",
                "id" to "   ",
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, blankIdRes.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, blankIdRes.errorCode)

        // Non-string id rejected as INVALID_PARAMS.
        val nonStringIdRes = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "restore",
                "id" to 12345,
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, nonStringIdRes.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, nonStringIdRes.errorCode)
    }
}
