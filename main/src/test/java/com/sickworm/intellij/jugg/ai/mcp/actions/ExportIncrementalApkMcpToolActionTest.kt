package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime
import com.sickworm.intellij.jugg.compiler.ExportApkFailureKind
import com.sickworm.intellij.jugg.compiler.ExportApkOutcome
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.IncrementalApkExporter
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** L1 tests for MCP tool `export-apk` registration, parameter handling, and error mapping. */
class ExportIncrementalApkMcpToolActionTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `export-apk is registered in defaultActions with expected schema`() {
        val action = McpToolActionRegistry().getAction(McpToolActionRegistry.ToolNames.EXPORT_APK)
        assertTrue(action is ExportIncrementalApkMcpToolAction)
        assertEquals(listOf("projectDir"), action.definition.inputSchema.required)
        assertEquals(setOf("projectDir", "outputDir"), action.definition.inputSchema.properties.keys)
        assertEquals(false, action.definition.inputSchema.additionalProperties)
    }

    @Test
    fun `execute returns FEATURE_NOT_SUPPORTED when runtime has no apkExporter`() {
        val projectDir = folder.newFolder("proj_unsupported")
        val runtime = createRuntime(projectDir, exporter = null)

        val result = ExportIncrementalApkMcpToolAction().execute(
            mapOf("projectDir" to projectDir.absolutePath),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.FEATURE_NOT_SUPPORTED, result.errorCode)
    }

    @Test
    fun `execute rejects mismatched projectDir, blank outputDir, and active compilation without locking`() {
        val projectDir = folder.newFolder("proj_mismatch")
        val exporter = mock<IncrementalApkExporter>()
        val runtime = createRuntime(projectDir, exporter)
        val action = ExportIncrementalApkMcpToolAction()

        val mismatch = action.execute(mapOf("projectDir" to "/other/project"), runtime)
        assertEquals(McpToolStatus.ERROR, mismatch.status)
        assertEquals(McpErrorCode.PROJECT_NOT_INITIALIZED, mismatch.errorCode)

        val blankOut = action.execute(
            mapOf("projectDir" to projectDir.absolutePath, "outputDir" to "   "),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, blankOut.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, blankOut.errorCode)

        val compilingRuntime = createRuntime(projectDir, exporter, isCompiling = true)
        val compiling = action.execute(mapOf("projectDir" to projectDir.absolutePath), compilingRuntime)
        assertEquals(McpToolStatus.ERROR, compiling.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, compiling.errorCode)
        assertEquals(0, compilingRuntime.lockedCommands.size)
    }

    @Test
    fun `execute defaults outputDir, forwards lock command and custom sign script, and returns structured payload`() {
        val projectDir = folder.newFolder("proj_default_dir")
        val expectedDir = JuggPathManager(projectDir).exportApkDir
        val exportedApk = File(expectedDir, "jugg_inc_app-debug.apk")
        val exporter = mock<IncrementalApkExporter>()
        whenever(exporter.exportLocked(any(), any())).thenReturn(
            ExportApkOutcome.Success(
                outputDir = expectedDir,
                apkFiles = listOf(exportedApk),
                incrementalItemCount = 3,
            )
        )
        val runtime = createRuntime(projectDir, exporter, customSignScript = "./scripts/sign.sh")

        val result = ExportIncrementalApkMcpToolAction().execute(
            mapOf("projectDir" to projectDir.absolutePath),
            runtime,
        )

        verify(exporter).exportLocked(expectedDir, "./scripts/sign.sh")
        assertEquals(listOf("Export incremental APK"), runtime.lockedCommands)
        assertEquals(McpToolStatus.OK, result.status)
        assertEquals(null, result.errorCode)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(expectedDir.absolutePath, data["outputDir"])
        assertEquals(listOf(exportedApk.absolutePath), data["apkFiles"])
        assertEquals(1, data["exportedCount"])
        assertEquals(3, data["incrementalItemCount"])
    }

    @Test
    fun `execute preserves outputDir path casing instead of case-folding`() {
        val projectDir = folder.newFolder("ProjMixedCase")
        val explicitOut = File(projectDir, "CustomOutputDir")
        val exporter = mock<IncrementalApkExporter>()
        whenever(exporter.exportLocked(any(), any())).thenReturn(
            ExportApkOutcome.Success(
                outputDir = explicitOut,
                apkFiles = listOf(File(explicitOut, "jugg_inc_app-debug.apk")),
                incrementalItemCount = 1,
            )
        )
        val runtime = createRuntime(projectDir, exporter)

        val result = ExportIncrementalApkMcpToolAction().execute(
            mapOf("projectDir" to projectDir.absolutePath, "outputDir" to explicitOut.absolutePath),
            runtime,
        )

        verify(exporter).exportLocked(explicitOut.normalize(), "")
        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(explicitOut.absolutePath, data["outputDir"])
    }

    @Test
    fun `execute maps exporter failure kinds to stable MCP error codes and data`() {
        val projectDir = folder.newFolder("proj_errors")
        val uncompiled = File(projectDir, "app/src/main/java/Main.kt")
        val cases = listOf(
            Triple(
                ExportApkOutcome.Failure(ExportApkFailureKind.NO_BASELINE, "No full build baseline"),
                McpErrorCode.NO_DEPLOY_BASELINE,
                "noBaseline",
            ),
            Triple(
                ExportApkOutcome.Failure(ExportApkFailureKind.BASE_APK_MISSING, "Base APK missing"),
                McpErrorCode.NO_DEPLOY_BASELINE,
                "baseApkMissing",
            ),
            Triple(
                ExportApkOutcome.Failure(ExportApkFailureKind.INVALID_OUTPUT_DIR, "Output path is a file"),
                McpErrorCode.INVALID_PARAMS,
                "invalidOutputDir",
            ),
            Triple(
                ExportApkOutcome.Failure(ExportApkFailureKind.COMPILING, "Compiling"),
                McpErrorCode.INTERNAL_ERROR,
                "compiling",
            ),
            Triple(
                ExportApkOutcome.Failure(
                    ExportApkFailureKind.UNCOMPILED_FILES,
                    "Not all files are compiled",
                    uncompiledFiles = listOf(uncompiled),
                ),
                McpErrorCode.INTERNAL_ERROR,
                "uncompiledFiles",
            ),
            Triple(
                ExportApkOutcome.Failure(ExportApkFailureKind.EXPORT_FAILED, "apksigner failed"),
                McpErrorCode.INTERNAL_ERROR,
                "exportFailed",
            ),
        )

        cases.forEach { (outcome, expectedErrorCode, expectedReason) ->
            val exporter = mock<IncrementalApkExporter>()
            whenever(exporter.exportLocked(any(), any())).thenReturn(outcome)
            val result = ExportIncrementalApkMcpToolAction().execute(
                mapOf("projectDir" to projectDir.absolutePath),
                createRuntime(projectDir, exporter),
            )
            assertEquals(McpToolStatus.ERROR, result.status)
            assertEquals(expectedErrorCode, result.errorCode)
            @Suppress("UNCHECKED_CAST")
            val data = result.data as Map<String, Any?>
            assertEquals(expectedReason, data["reason"])
            if (outcome.kind == ExportApkFailureKind.UNCOMPILED_FILES) {
                assertEquals(listOf(uncompiled.absolutePath), data["uncompiledFiles"])
            }
        }
    }

    private fun createRuntime(
        projectDir: File,
        exporter: IncrementalApkExporter?,
        isCompiling: Boolean = false,
        customSignScript: String = "",
    ) = RecordingRuntime(projectDir, exporter, isCompiling, customSignScript)

    private class RecordingRuntime(
        projectDir: File,
        override val apkExporter: IncrementalApkExporter?,
        compiling: Boolean,
        private val customSignScript: String,
    ) : TestMcpRuntime() {
        val lockedCommands = mutableListOf<String>()
        override val projectDir: String = projectDir.absolutePath
        override val logger: Logger = mock()
        override val deployTargetManager: IDeployTargetManager = mock()
        override val forceGradleCompileHelper: ForceGradleCompileHelper = mock()
        override val juggConfigurationRunner: IJuggConfigurationRunner = mock<IJuggConfigurationRunner>().also {
            whenever(it.isCompiling).thenReturn(compiling)
        }

        override fun resolveCustomApkSignScript(): String = customSignScript

        override fun <T> withProjectStateLocked(command: String, action: () -> T): T {
            lockedCommands.add(command)
            return action()
        }
    }
}
