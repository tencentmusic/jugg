package com.sickworm.intellij.jugg.deploy.run

import com.intellij.execution.RunManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.sickworm.intellij.jugg.compiler.ExportApkOutcome
import com.sickworm.intellij.jugg.compiler.IncrementalApkExporter
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.ui.CommonErrorDialog
import com.sickworm.intellij.jugg.ide.ui.DirectorySelector
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import java.io.File

class ExportIncrementalApkHelper(
    private val project: Project,
    private val taskRunnerManager: TaskRunnerManager,
    private val apkExporter: IncrementalApkExporter,
    private val recoverAfterRuntimeOwnerChange: () -> Boolean,
    private val logger: Logger,
) {

    fun exportIncrementalApk(dialog: DialogWrapper) {
        logger.debug("exportIncrementalApk")

        apkExporter.validateFast()?.let { failure ->
            dialog.close(DialogWrapper.CLOSE_EXIT_CODE)
            showErrorDialog(failure.reason)
            return
        }

        val outputDir = DirectorySelector(project).selectDirectory()
        logger.debug("exportIncrementalApk to $outputDir")
        if (outputDir == null || !outputDir.isDirectory) {
            return
        }

        dialog.close(DialogWrapper.CLOSE_EXIT_CODE)
        taskRunnerManager.runTaskSafe("Export incremental APK", {
            doExportIncrementalApk(outputDir)
        })
    }

    private fun doExportIncrementalApk(outputDir: File) {
        val outcome = taskRunnerManager.runProjectWriteLocked("Export incremental APK") {
            recoverAfterRuntimeOwnerChange()
            apkExporter.exportLocked(outputDir, resolveCustomApkSignScript())
        }
        when (outcome) {
            is ExportApkOutcome.Success -> DirectorySelector(project).openDirectoryInFileManager(outcome.outputDir)
            is ExportApkOutcome.Failure -> showErrorDialog("Export incremental APK failed: ${outcome.reason}")
        }
    }

    private fun resolveCustomApkSignScript(): String {
        val config = RunManager.getInstance(project).selectedConfiguration?.configuration as? JuggRunConfiguration
            ?: return ""
        val options = config.state ?: return ""
        return options.customApkSignScript?.takeIf { options.enableCustomApkSignScript }.orEmpty()
    }

    private fun showErrorDialog(message: String) {
        CommonErrorDialog.show(project, "Export incremental APK failed", message)
    }
}
