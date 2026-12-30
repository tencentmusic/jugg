package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.toDeployItem
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.project.change.FileChangeManager
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import java.io.File

/** Categorizes validation and execution failures during incremental APK export. */
enum class ExportApkFailureKind {
    COMPILING,
    NO_BASELINE,
    BASE_APK_MISSING,
    UNCOMPILED_FILES,
    INVALID_OUTPUT_DIR,
    EXPORT_FAILED,
}

/** Structured outcome shared by IDEA UI and MCP/CLI incremental APK export callers. */
sealed class ExportApkOutcome {
    data class Success(
        val outputDir: File,
        val apkFiles: List<File>,
        val incrementalItemCount: Int,
    ) : ExportApkOutcome()

    data class Failure(
        val kind: ExportApkFailureKind,
        val reason: String,
        val uncompiledFiles: List<File> = emptyList(),
    ) : ExportApkOutcome()
}

/**
 * Owns incremental APK export precondition validation and execution for both IDE and CLI/MCP callers.
 */
class IncrementalApkExporter(
    private val pathManager: JuggPathManager,
    private val deployFileManager: DeployFileManager,
    private val deployHistoryManager: IDeployHistoryManager,
    private val compileContextManager: CompileContextManager,
    private val juggConfigurationRunner: IJuggConfigurationRunner,
    private val fileChangeManager: FileChangeManager,
    private val logger: Logger,
) {

    /**
     * Purely in-memory precheck safe to call on EDT before opening a directory chooser.
     * Returns null when ready; callers rely on [exportLocked] for authoritative locked validation.
     */
    fun validateFast(): ExportApkOutcome.Failure? {
        if (juggConfigurationRunner.isCompiling) {
            return compilingFailure()
        }
        return checkUncompiledFiles()
    }

    /**
     * Authoritatively validates project state, collects exportable incremental outputs, rewrites
     * and re-signs baseline APKs, and publishes them into [outputDir].
     * Callers must hold the project write lock (after any runtime-owner recovery).
     */
    fun exportLocked(outputDir: File, customApkSignScript: String = ""): ExportApkOutcome {
        return try {
            doExportLocked(outputDir, customApkSignScript)
        } catch (e: Exception) {
            logger.warn("Export incremental apk failed unexpectedly", e)
            ExportApkOutcome.Failure(
                ExportApkFailureKind.EXPORT_FAILED,
                e.message ?: e.javaClass.simpleName,
            )
        }
    }

    private fun doExportLocked(outputDir: File, customApkSignScript: String): ExportApkOutcome {
        if (juggConfigurationRunner.isCompiling) {
            return compilingFailure()
        }

        fileChangeManager.refreshChangedFiles()

        if (!deployHistoryManager.hasBeenFullCompiled ||
            compileContextManager.getProjectInfoOrNull() == null
        ) {
            return ExportApkOutcome.Failure(
                ExportApkFailureKind.NO_BASELINE,
                "Export incremental APK requires a completed full Gradle build baseline. Run a full Gradle build first.",
            )
        }

        val compileContext = compileContextManager.compileContext
        val apkFiles = compileContext.apkInfos.flatMap { it.files }.map { it.apkFile }
        if (apkFiles.isEmpty()) {
            return ExportApkOutcome.Failure(
                ExportApkFailureKind.NO_BASELINE,
                "No baseline APK metadata found. Run a full Gradle build first.",
            )
        }
        val missingApks = apkFiles.filterNot { it.isFile }
        if (missingApks.isNotEmpty()) {
            return ExportApkOutcome.Failure(
                ExportApkFailureKind.BASE_APK_MISSING,
                "Baseline APK file(s) not found on disk: ${missingApks.joinToString(", ") { it.absolutePath }}. " +
                        "Run a full Gradle build first.",
            )
        }

        checkUncompiledFiles()?.let { return it }

        val resolvedOutputDir = outputDir.absoluteFile.normalize()
        if (resolvedOutputDir.exists() && !resolvedOutputDir.isDirectory) {
            return ExportApkOutcome.Failure(
                ExportApkFailureKind.INVALID_OUTPUT_DIR,
                "Output path already exists and is not a directory: ${resolvedOutputDir.path}",
            )
        }
        if (!resolvedOutputDir.exists() && !resolvedOutputDir.mkdirs()) {
            return ExportApkOutcome.Failure(
                ExportApkFailureKind.INVALID_OUTPUT_DIR,
                "Failed to create output directory: ${resolvedOutputDir.path}",
            )
        }

        val exportableOutputs = deployFileManager.getExportableOutputs()
        val deployItems = exportableOutputs.map { it.toDeployItem() }
        logger.debug("exportIncrementalApk outputDir=$resolvedOutputDir, " +
                "exportableOutputs=${exportableOutputs.size}, " +
                "customSignScriptConfigured=${customApkSignScript.isNotBlank()}")

        val result = IncrementalDeployHelper(compileContext, logger)
            .exportIncrementalApk(resolvedOutputDir, deployItems, customApkSignScript)
        logger.info("Export incremental apk result: $result")
        if (!result.isSuccess) {
            return ExportApkOutcome.Failure(
                ExportApkFailureKind.EXPORT_FAILED,
                result.failedReason ?: "Export incremental APK failed.",
            )
        }

        return ExportApkOutcome.Success(
            outputDir = resolvedOutputDir,
            apkFiles = result.apkFiles,
            incrementalItemCount = deployItems.size,
        )
    }

    private fun compilingFailure() = ExportApkOutcome.Failure(
        ExportApkFailureKind.COMPILING,
        "A Jugg compilation task is currently running. Wait for it to finish before exporting.",
    )

    private fun checkUncompiledFiles(): ExportApkOutcome.Failure? {
        val uncompiled = deployFileManager.getUncompiledFiles()
        if (uncompiled.isEmpty()) {
            return null
        }
        val projectDir = pathManager.projectDir
        val filesText = uncompiled.joinToString("\n") { changedFile ->
            changedFile.file.relativeToOrNull(projectDir)?.path ?: changedFile.file.absolutePath
        }
        return ExportApkOutcome.Failure(
            kind = ExportApkFailureKind.UNCOMPILED_FILES,
            reason = "Not all files are compiled:\n$filesText\n\nPlease compile them first.",
            uncompiledFiles = uncompiled.map { it.file },
        )
    }
}
