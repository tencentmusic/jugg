package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.change.ChangedFile

/**
 * User-visible counts for a too-many-changes fallback decision.
 * [moduleCount] is unique modules; the internal threshold still uses module-and-language keys.
 * [topModules] lists changed source modules sorted by descending source file count.
 */
data class TooManyChangesInfo(
    val javaFileCount: Int,
    val kotlinFileCount: Int,
    val moduleCount: Int,
    val exceededByModules: Boolean = false,
    val topModules: List<Pair<String, Int>> = emptyList(),
)

object TooManyChanges {

    fun evaluate(files: List<ChangedFile>): TooManyChangesInfo? {
        val sourceFiles = files.filter {
            it.type == CompileFile.Type.Java || it.type == CompileFile.Type.Kotlin
        }
        val javaFileCount = sourceFiles.count { it.type == CompileFile.Type.Java }
        val kotlinFileCount = sourceFiles.count { it.type == CompileFile.Type.Kotlin }
        val groupedByModule = sourceFiles.groupBy { it.module.name }
        val moduleCount = groupedByModule.size
        val moduleLanguageCount = sourceFiles.map { it.module.name + "_" + it.type }.toSet().size
        val filePoints = javaFileCount * 2 + kotlinFileCount * 3
        val exceededByModules = moduleLanguageCount > JuggSettings.maxCompileSourceModules
        if (!exceededByModules && filePoints <= JuggSettings.maxCompileSourceFilePoints) {
            return null
        }
        val topModules = groupedByModule.values
            .map { moduleFiles ->
                val module = moduleFiles.first().module
                val displayName = module.gradleModuleName?.takeIf { it.isNotBlank() } ?: module.name
                displayName to moduleFiles.size
            }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        return TooManyChangesInfo(
            javaFileCount = javaFileCount,
            kotlinFileCount = kotlinFileCount,
            moduleCount = moduleCount,
            exceededByModules = exceededByModules,
            topModules = topModules,
        )
    }

    fun applyUserChoice(
        info: TooManyChangesInfo,
        confirm: TooManyChangesConfirmResult,
        logger: Logger,
        logFallback: Boolean = true,
        onContinue: () -> Unit,
        onCancel: () -> Unit,
    ): CompileTaskResult? {
        return when (confirm) {
            TooManyChangesConfirmResult.CONTINUE -> {
                onContinue()
                null
            }
            TooManyChangesConfirmResult.CANCEL -> {
                onCancel()
                CompileTaskResult.incrementalFailed(false, "Compile canceled")
            }
            TooManyChangesConfirmResult.FALLBACK -> {
                logFallbackIfNeeded(info, logger, logFallback)
                CompileTaskResult.incrementalFailed(true, "Too many changes")
            }
        }
    }

    private fun logFallbackIfNeeded(info: TooManyChangesInfo, logger: Logger, logFallback: Boolean) {
        if (!logFallback) {
            return
        }
        if (info.exceededByModules) {
            logger.warn("Compile modules too much(${info.moduleCount} modules), " +
                    "will fallback to gradle compile for better performance.")
        } else {
            logger.warn("Compile files too much(${info.javaFileCount + info.kotlinFileCount} files), " +
                    "will fallback to gradle compile for better performance.")
        }
    }
}
