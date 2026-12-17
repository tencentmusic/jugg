package com.sickworm.intellij.jugg.deploy

import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import java.io.File

/**
 * Manage deployment history for a project.
 */
interface IDeployHistoryManager {

    /**
     * history feature is available for use.
     */
    val isRecoverFeatureAvailable: Boolean

    /**
     * Whether current project has deployment history.
     */
    val hasBeenFullCompiled: Boolean

    /**
     * Whether last local full compilation is failed. Use to detect whether is need to fallback.
     */
    var isLastFullCompileFailed: Boolean

    /**
     * Records the last overlay ids to verify deployment state before deploy.
     */
    var lastDeployOverlayIds: Map<String, String>

    /**
     * Mark to force reinstall apk on next running.
     */
    var isCleanAndReinstall: Boolean

    /**
     * Current project directory is history.
     */
    val historyProjectDir: File?

    /**
     * Delete the deployment history and fallback at next time compilation.
     */
    fun deleteDeployHistory()

    /**
     * @return recover info if we can recover by git.
     */
    fun tryGetContextRecoverInfoFromDb(isOnInit: Boolean = true): DeployContextRecoverInfo?

    /**
     * Returns Git changed files without validating or invalidating compile recovery state.
     */
    fun getChangedFilesSinceLastFullCompiled(): List<File>?

    /**
     * Invoke this method to cache changed files
     */
    fun beforeFullCompiled(changedFiles: List<ChangedFile>)

    /**
     * Invoke this method to reset deploy history after project complete compiling by gradle.
     * Will do:
     * 1. Clear deploy history
     * 2. Collect incremental compile dependencies after full build.
     */
    fun reInitAfterFullCompiled(fullBuildInfo: FullBuildInfo, apkInfos: List<ApkInfo>, modules: Map<String, ModuleInfo>, startCompileTime: Long): CompileContextInfo

    fun getFullBuildInfo(): FullBuildInfo?

    /**
     * Updates only the persisted APK list and in-memory compile context view without rewriting full build metadata.
     */
    fun updateApkInfos(apkInfos: List<ApkInfo>)

    fun isBuildTargetChanged(options: JuggGradleCompileOptions): Boolean

    /**
     * Invoke this method to cache changed files
     */
    fun beforeIncrementalCompile(sourceFiles: List<ChangedFile>)

    /**
     * Invoke this method to update deploy history after project complete deploying by Jugg.
     */
    fun updateHistoryOnAfterDeployed(deployedFiles: List<CompileOutput>)

    /** Returns persisted outputs from successful deployments, or null when no full-build history exists. */
    fun getDeployedData(): List<CompileOutput>? = null

    /**
     * Check whether file is changed with checking its checksum.
     */
    fun filterUnchangedFiles(files: List<File>): List<File>

    /**
     * Get the build file for specific build file since last full build.
     */
    fun getLastBuildFiles(files: List<ChangedFile>): List<Pair<ChangedFile, File?>>

    fun getDeployHistoryData(): DeployHistoryData?

    /**
     * Check whether project dir changed and write down the current project directory.
     */
    fun checkProjectDirChanged()

    /**
     * Update the ignore update build file rules to filter result of [filterUnchangedFiles]
     */
    fun updateDontFilterIgnoredFileRules(rules: List<String>)

    /** Clears in-memory history/context caches after disk state is replaced by a cache copy or restore. */
    fun invalidateCache() = Unit

    /** True only when this Host observed the start of the current undeployed compile sequence. */
    val ownsPendingCompileLog: Boolean get() = false

    /** Returns project-relative paths marked as forced recompile from a restored cache snapshot. */
    fun getForcedRecompilePaths(): Set<String> = emptySet()

    /** Persists project-relative paths that must be recompiled after a cache copy or restore. */
    fun setForcedRecompilePaths(relativePaths: Collection<String>) = Unit
}

/**
 * All things we need to recover incremental compile.
 */
data class DeployContextRecoverInfo(
    val changedFiles: List<File>,
    val compileContextInfo: CompileContextInfo,
    val deployedFiles: List<CompileOutput>,
)

/**
 * All incremental compile dependencies that we need.
 */
data class CompileContextInfo(
    val apkInfos: List<ApkInfo>,
    val moduleBuildPathInfos: Map<String, ModuleBuildPathInfo>,
) {

    override fun toString(): String {
        val projectRootDir = moduleBuildPathInfos.values.firstOrNull()?.projectRootDir ?: File("")
        return "CompileContextInfo(" +
                "apkInfos=${apkInfos.map { it.getDescription() }}, " +
                "projectRootDir=$projectRootDir, " +
                "moduleBuildPathInfos=${moduleBuildPathInfos.mapValues { it.value.moduleRootDir.relativeToOrSelf(projectRootDir) }}" +
                ")"
    }

    private fun ApkInfo.getDescription(): String {
        return "ApkInfo(applicationId=$applicationId, files=${files.map { "Module: ${it.moduleName}, File: ${it.apkFile}" }})"
    }
}
