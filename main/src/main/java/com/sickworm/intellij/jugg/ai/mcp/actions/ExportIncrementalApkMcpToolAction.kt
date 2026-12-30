package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.compiler.ExportApkFailureKind
import com.sickworm.intellij.jugg.compiler.ExportApkOutcome
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.ProjectDirNormalizer
import java.io.File

/**
 * Project-scoped MCP tool `export-apk` that writes compiled incremental outputs into baseline APKs
 * and re-signs them into a target output directory.
 */
class ExportIncrementalApkMcpToolAction : McpToolAction {
    override val toolName: String = McpToolActionRegistry.ToolNames.EXPORT_APK

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Export compiled incremental results into installable re-signed APK file(s).",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "outputDir" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Optional output directory path for exported APK(s). Defaults to <projectDir>/build/jugg/export_apk.",
                ),
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val requestedProjectDir = arguments["projectDir"] as? String
        if (requestedProjectDir.isNullOrBlank() ||
            !ProjectDirNormalizer.projectDirEquals(requestedProjectDir, runtime.projectDir)
        ) {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "export-apk failed. Reason: requested projectDir does not match the target runtime project.",
                errorCode = McpErrorCode.PROJECT_NOT_INITIALIZED,
            )
        }

        val outputDir = resolveOutputDir(arguments, runtime)
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "export-apk failed. Reason: outputDir must be a non-empty string when specified.",
                errorCode = McpErrorCode.INVALID_PARAMS,
            )

        val exporter = runtime.apkExporter ?: return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "Export incremental APK is not supported by this Jugg Runtime.",
            errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
        )

        if (runtime.juggConfigurationRunner.isCompiling) {
            return mapOutcome(
                ExportApkOutcome.Failure(
                    ExportApkFailureKind.COMPILING,
                    "A Jugg compilation task is currently running. Wait for it to finish before exporting.",
                )
            )
        }

        val outcome = try {
            runtime.withProjectStateLocked("Export incremental APK") {
                exporter.exportLocked(outputDir, runtime.resolveCustomApkSignScript())
            }
        } catch (e: Exception) {
            runtime.logger.warn("export-apk failed unexpectedly", e)
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "export-apk failed: ${e.message ?: e.javaClass.simpleName}",
                data = mapOf("reason" to "exportFailed"),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        }

        return mapOutcome(outcome)
    }

    private fun resolveOutputDir(arguments: Map<String, Any?>, runtime: IMcpRuntime): File? {
        if (!arguments.containsKey("outputDir")) {
            return JuggPathManager(File(runtime.projectDir)).exportApkDir
        }
        val rawOutputDir = arguments["outputDir"] as? String
        if (rawOutputDir.isNullOrBlank()) {
            return null
        }
        val converted = ProjectDirNormalizer.convertPosixStyleWindowsPath(rawOutputDir.trim())
        val candidate = File(converted)
        return if (candidate.isAbsolute) {
            candidate.normalize()
        } else {
            File(runtime.projectDir, converted).absoluteFile.normalize()
        }
    }

    private fun mapOutcome(outcome: ExportApkOutcome): McpToolResult = when (outcome) {
        is ExportApkOutcome.Success -> {
            val outDirPath = outcome.outputDir.absolutePath
            val apkPaths = outcome.apkFiles.map { it.absolutePath }
            McpToolResult(
                status = McpToolStatus.OK,
                message = "Exported ${apkPaths.size} incremental APK(s) to $outDirPath.",
                data = mapOf(
                    "outputDir" to outDirPath,
                    "apkFiles" to apkPaths,
                    "exportedCount" to apkPaths.size,
                    "incrementalItemCount" to outcome.incrementalItemCount,
                ),
            )
        }
        is ExportApkOutcome.Failure -> {
            val (errorCode, reasonKey) = when (outcome.kind) {
                ExportApkFailureKind.NO_BASELINE -> McpErrorCode.NO_DEPLOY_BASELINE to "noBaseline"
                ExportApkFailureKind.BASE_APK_MISSING -> McpErrorCode.NO_DEPLOY_BASELINE to "baseApkMissing"
                ExportApkFailureKind.INVALID_OUTPUT_DIR -> McpErrorCode.INVALID_PARAMS to "invalidOutputDir"
                ExportApkFailureKind.COMPILING -> McpErrorCode.INTERNAL_ERROR to "compiling"
                ExportApkFailureKind.UNCOMPILED_FILES -> McpErrorCode.INTERNAL_ERROR to "uncompiledFiles"
                ExportApkFailureKind.EXPORT_FAILED -> McpErrorCode.INTERNAL_ERROR to "exportFailed"
            }
            val data = linkedMapOf<String, Any?>("reason" to reasonKey)
            if (outcome.uncompiledFiles.isNotEmpty()) {
                data["uncompiledFiles"] = outcome.uncompiledFiles.map { it.absolutePath }
            }
            McpToolResult(
                status = McpToolStatus.ERROR,
                message = outcome.reason,
                data = data,
                errorCode = errorCode,
            )
        }
    }
}
