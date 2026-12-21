package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.CacheCopyInitResult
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

    @Test
    fun `copy stops when target project initialization fails`() {
        val projectDir = tempFolder.newFolder("mcp-cache-init-failure")
        var copyCalled = false
        val manager = object : ICompileCacheManager {
            override fun copyFrom(sourceProjectDir: String): CacheOperationResult {
                copyCalled = true
                return CacheOperationResult(true, "copied", "ok")
            }
            override fun saveSnapshot(name: String?) = CacheOperationResult(true, "saved", "ok")
            override fun restoreSnapshot(name: String?, id: String?) = CacheOperationResult(true, "restored", "ok")
            override fun listSnapshots(all: Boolean) = CacheOperationResult(true, "listed", "ok")
            override fun dropSnapshot(id: String) = CacheOperationResult(true, "dropped", "ok")
        }
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        Mockito.`when`(runtime.projectDir).thenReturn(projectDir.absolutePath)
        Mockito.`when`(runtime.cacheManager).thenReturn(manager)
        Mockito.`when`(runtime.ensureProjectInitializedForCacheCopy())
            .thenReturn(CacheCopyInitResult(errorMessage = "Unable to read Gradle project information."))
        Mockito.`when`(runtime.logger).thenReturn(Logger.getInstance("CacheMcpToolActionTest"))

        val result = CacheMcpToolAction().execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "copy",
                "sourceProjectDir" to projectDir.resolve("source").absolutePath,
            ),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.PROJECT_NOT_INITIALIZED, result.errorCode)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals("projectInitializationFailed", data["reason"])
        assertEquals(false, copyCalled)
    }

    @Test
    fun `copy initializes the target before reading its cache`() {
        val projectDir = tempFolder.newFolder("mcp-cache-init-order")
        var initialized = false
        val manager = object : ICompileCacheManager {
            override fun copyFrom(sourceProjectDir: String): CacheOperationResult {
                return if (initialized) {
                    CacheOperationResult(true, "copied", "ok")
                } else {
                    CacheOperationResult(false, "failed", "target was read before initialization", "incompatible")
                }
            }
            override fun saveSnapshot(name: String?) = CacheOperationResult(true, "saved", "ok")
            override fun restoreSnapshot(name: String?, id: String?) = CacheOperationResult(true, "restored", "ok")
            override fun listSnapshots(all: Boolean) = CacheOperationResult(true, "listed", "ok")
            override fun dropSnapshot(id: String) = CacheOperationResult(true, "dropped", "ok")
        }
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        Mockito.`when`(runtime.projectDir).thenReturn(projectDir.absolutePath)
        Mockito.`when`(runtime.cacheManager).thenReturn(manager)
        Mockito.`when`(runtime.ensureProjectInitializedForCacheCopy()).thenAnswer {
            initialized = true
            CacheCopyInitResult(
                migrationSummary = "Imported 1 Jugg run configuration from main (selected: jugg:app, Android test enabled).",
            )
        }
        Mockito.`when`(runtime.logger).thenReturn(Logger.getInstance("CacheMcpToolActionTest"))

        val result = CacheMcpToolAction().execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "copy",
                "sourceProjectDir" to projectDir.resolve("source").absolutePath,
            ),
            runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(
            "Imported 1 Jugg run configuration from main (selected: jugg:app, Android test enabled).",
            data["runConfigMigrationSummary"],
        )
    }
}
