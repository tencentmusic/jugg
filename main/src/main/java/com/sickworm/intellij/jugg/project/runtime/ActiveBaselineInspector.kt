package com.sickworm.intellij.jugg.project.runtime

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.CompileContextInfo
import com.sickworm.intellij.jugg.deploy.DeployHistoryData
import com.sickworm.intellij.jugg.deploy.DeployHistoryDb
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.resolveIncludedBuildSnapshotFiles
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal enum class ActiveBaselineFailureCode {
    DIRTY_CI_BASELINE,
    LAST_FULL_COMPILE_FAILED,
    NO_FULL_BUILD,
    MISSING_FULL_BUILD_INFO,
    MISSING_COMPILE_COMMAND,
    SENSITIVE_COMPILE_COMMAND,
    TARGET_MISMATCH,
    MISSING_COMPILE_CONTEXT,
    MISSING_MODULE_OUTPUTS,
    MISSING_DEPLOY_HISTORY,
    INVALID_GIT_HISTORY,
    SETTINGS_INCOMPATIBLE,
    MISSING_PROJECT_MODEL,
    EMPTY_PROJECT_MODEL,
    MISSING_INCLUDED_BUILD_MODEL,
    INVALID_GIT_REPO,
    UNRESOLVABLE_HEAD,
}

/**
 * Immutable read-only snapshot of a project's current local compilation baseline.
 * Shared by switch-backup assessment, manual snapshot preview, bundle export, and auto-recovery eligibility.
 */
internal sealed class ActiveBaselineState {
    data class Unusable(
        val code: ActiveBaselineFailureCode,
        val reason: String,
    ) : ActiveBaselineState()

    class Intact(
        val canonicalProjectDir: File,
        val pathManager: JuggPathManager,
        val fullBuildInfo: FullBuildInfo,
        val compileCommand: String,
        val compileContextInfo: CompileContextInfo,
        val deployHistoryDb: DeployHistoryDb,
        val deployHistoryData: DeployHistoryData,
        val activeBranch: String?,
        val activeFullCommit: String,
        val gitManager: GitManager,
        val currentHead: String,
        val currentBranch: String?,
        val gitCommonDir: File,
        val currentSettingsRevisions: SettingsRevisions,
        val primaryProjectInfo: JuggProjectInfo? = null,
        val includedBuildSnapshots: List<Pair<String, JuggProjectInfo>> = emptyList(),
        val allModules: Map<String, ModuleInfo> = emptyMap(),
        val primaryModule: ModuleInfo? = null,
    ) : ActiveBaselineState() {
        val buildTarget: BuildTarget get() = fullBuildInfo.buildTarget

        val buildFilesChecksums: Map<String, String> by lazy {
            ActiveBaselineInspector.computeBuildFilesChecksums(File(pathManager.deployHistoryDbDir, "build_files"))
        }

        val baselineStateKey: String by lazy {
            ActiveBaselineInspector.computeBaselineStateKey(
                compileCommand = fullBuildInfo.compileCommand,
                buildTarget = fullBuildInfo.buildTarget.name,
                fullBuildCreatedAt = fullBuildInfo.createdAt,
                fullCompileGitCommitHash = activeFullCommit,
                buildFileChecksums = buildFilesChecksums,
                settingsRevisions = currentSettingsRevisions,
            )
        }

        fun matchesTarget(buildTarget: BuildTarget, compileCommand: String): Boolean {
            return fullBuildInfo.buildTarget == buildTarget && this.compileCommand == compileCommand
        }

        fun isSameBranchCheckout(): Boolean {
            return activeBranch != null && currentBranch != null && activeBranch == currentBranch
        }
    }
}

/**
 * Single read-only inspector for active local compilation baselines.
 * Consolidates `.dirty`, compile-context, module-output, deploy-history, settings-revision,
 * Git repository, and optional project-model checks without mutating project state.
 */
internal class ActiveBaselineInspector(
    private val logger: Logger,
) {

    companion object {
        private val PRIVATE_KEY = Regex(
            """(?i)password|passwd|secret|token|cookie|api[-_.]?key|private[-_.]?key|access[-_.]?key|auth|credential"""
        )
        private val URL_WITH_USER_INFO = Regex("""://[^/\s]+@""")
        private val PROPERTY_OPTIONS = setOf("-P", "-D", "--project-prop", "--system-prop")

        internal fun hasSensitiveArguments(command: String): Boolean {
            if (URL_WITH_USER_INFO.containsMatchIn(command)) return true
            var propertyFollows = false
            for (arg in command.replace("'", "").replace("\"", "").split(Regex("""\s+"""))) {
                val property = arg.removePrefix("--project-prop=").removePrefix("--system-prop=")
                if ((propertyFollows || arg.startsWith('-') || '=' in arg) &&
                    PRIVATE_KEY.containsMatchIn(property.substringBefore('='))
                ) {
                    return true
                }
                propertyFollows = arg in PROPERTY_OPTIONS
            }
            return false
        }

        internal fun hasAnyModuleBuildOutput(compileContextInfo: CompileContextInfo): Boolean {
            return compileContextInfo.moduleBuildPathInfos.values.any { info ->
                info.allBuildPaths.any { it.isFile || (it.isDirectory && it.list()?.isNotEmpty() == true) }
            }
        }

        internal fun selectPrimaryModule(modules: Map<String, ModuleInfo>, buildTarget: BuildTarget): ModuleInfo? {
            // Always prefer the main Application module even for ANDROID_TEST baselines so metadata and
            // default slot keys stay anchored to the app variant rather than an arbitrary library androidTest.
            modules.values.firstOrNull { it.moduleType == ModuleInfo.Type.Application && !it.isAndroidTestModule }
                ?.let { return it }
            if (buildTarget == BuildTarget.ANDROID_TEST) {
                modules.values.firstOrNull { it.isAndroidTestModule }?.let { return it }
            }
            return modules.values.firstOrNull()
        }

        internal fun computeBuildFilesChecksums(buildFilesDir: File): Map<String, String> {
            if (!buildFilesDir.isDirectory) return emptyMap()
            val rootPath = buildFilesDir.toPath()
            if (Files.isSymbolicLink(rootPath)) return emptyMap()
            val result = sortedMapOf<String, String>()
            Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink && attrs.isRegularFile) {
                        val rel = rootPath.relativize(file).toString().replace('\\', '/')
                        result[rel] = CompileCacheCopier.sha256File(file.toFile())
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            return result
        }

        internal fun extractBuildFileChecksums(metadataChecksums: Map<String, String>): Map<String, String> {
            return metadataChecksums
                .filterKeys { it.startsWith("build_files/") }
                .mapKeys { (k, _) -> k.removePrefix("build_files/") }
        }

        internal fun computeBaselineStateKeyFromManifest(manifest: CacheBundleManifest): String {
            return computeBaselineStateKey(
                compileCommand = manifest.compileCommand.ifEmpty { null },
                buildTarget = manifest.buildTarget,
                fullBuildCreatedAt = manifest.fullBuildCreatedAt,
                fullCompileGitCommitHash = manifest.fullBuildCommit,
                buildFileChecksums = extractBuildFileChecksums(manifest.metadataChecksums),
                settingsRevisions = manifest.settingsRevisions,
            )
        }

        internal fun computeBaselineStateKey(
            compileCommand: String?,
            buildTarget: String,
            fullBuildCreatedAt: Long,
            fullCompileGitCommitHash: String?,
            buildFileChecksums: Map<String, String>,
            settingsRevisions: SettingsRevisions,
        ): String {
            val sb = StringBuilder()
            sb.append("cmd=").append(compileCommand).append('\n')
            sb.append("target=").append(buildTarget).append('\n')
            sb.append("createdAt=").append(fullBuildCreatedAt).append('\n')
            sb.append("fullCommit=").append(fullCompileGitCommitHash).append('\n')
            buildFileChecksums.toSortedMap().forEach { (k, v) ->
                sb.append("buildFile=").append(k).append(':').append(v).append('\n')
            }
            sb.append("revisions=").append(settingsRevisions.backupClasspathRevision)
                .append(':').append(settingsRevisions.deviceCompatRevision)
                .append(':').append(settingsRevisions.nativeSandboxRevision).append('\n')
            return CompileCacheCopier.sha256String(sb.toString())
        }
    }

    fun inspect(
        pathManager: JuggPathManager,
        loadProjectModels: Boolean = false,
        requireNonBlankCompileCommand: Boolean = false,
        rejectSensitiveArguments: Boolean = true,
        expectedTarget: Pair<BuildTarget, String>? = null,
    ): ActiveBaselineState {
        val canonicalProjectDir = runCatching { pathManager.projectDir.canonicalFile }
            .getOrElse { pathManager.projectDir.absoluteFile.normalize() }

        if (File(pathManager.juggRootDir, ".dirty").exists()) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.DIRTY_CI_BASELINE,
                "Source has a consumed CI baseline.",
            )
        }

        val compileContextDb = CompileContextDb(
            juggRootDir = pathManager.juggRootDir,
            dbDir = pathManager.compileContextDbDir,
            logger = logger,
        )
        if (compileContextDb.isLastFullCompileFailed) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.LAST_FULL_COMPILE_FAILED,
                "Source project's last Gradle full build failed.",
            )
        }
        if (!compileContextDb.hasBeenFullCompiled) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.NO_FULL_BUILD,
                "Source project does not have a completed full-build baseline.",
            )
        }

        val fullBuildInfo = compileContextDb.getFullBuildInfoFromDb()
            ?: return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.MISSING_FULL_BUILD_INFO,
                "Source full_build_info.json is missing or unreadable.",
            )
        val compileCommand = fullBuildInfo.compileCommand.orEmpty()
        if (expectedTarget != null &&
            (fullBuildInfo.buildTarget != expectedTarget.first || compileCommand != expectedTarget.second)
        ) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.TARGET_MISMATCH,
                "Source active cache targets ${fullBuildInfo.buildTarget.name} ($compileCommand), " +
                    "which does not match target's selected ${expectedTarget.first.name} (${expectedTarget.second}).",
            )
        }
        if (requireNonBlankCompileCommand && compileCommand.isBlank()) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.MISSING_COMPILE_COMMAND,
                "No valid full Gradle build baseline found.",
            )
        }
        if (rejectSensitiveArguments && hasSensitiveArguments(compileCommand)) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.SENSITIVE_COMPILE_COMMAND,
                "Cannot export a Gradle command with potentially sensitive arguments.",
            )
        }

        val compileContextInfo = compileContextDb.readCompileContextReadOnly()
            ?: return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.MISSING_COMPILE_CONTEXT,
                "Source compile context (APKs or module build paths) is incomplete or unreadable.",
            )
        if (!hasAnyModuleBuildOutput(compileContextInfo)) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.MISSING_MODULE_OUTPUTS,
                "Source module build outputs are missing (likely cleaned externally).",
            )
        }

        val deployHistoryDb = DeployHistoryDb(
            projectDir = canonicalProjectDir,
            dbDir = pathManager.deployHistoryDbDir,
            fileChangesHandler = FileChangesHandler(canonicalProjectDir, pathManager.juggRootDir, logger),
            logger = logger,
        )
        val deployHistoryData = deployHistoryDb.readDeployHistoryDataReadOnly()
            ?: return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.MISSING_DEPLOY_HISTORY,
                "Source deploy_history.json is missing or unreadable.",
            )
        val activeFullCommit = deployHistoryData.fullCompileGitCommitHash?.takeIf { it.isNotBlank() }
        if (!deployHistoryData.hasValidGitHistory || activeFullCommit == null) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.INVALID_GIT_HISTORY,
                "Source deploy history has no valid Git base commit.",
            )
        }

        val currentSettingsRevisions = CompileCacheCopier.readCurrentSettingsRevisions()
        if (!CompileCacheCopier.isSettingsRevisionCompatible(
                CompileCacheCopier.readAppliedSettingsRevisions(pathManager),
                currentSettingsRevisions,
            )
        ) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.SETTINGS_INCOMPATIBLE,
                "Source cache was invalidated by a newer global Jugg setting; rebuild the source project first.",
            )
        }

        val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProjectDir) as? GitManager
        if (gitManager == null || !gitManager.hasInitGit) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.INVALID_GIT_REPO,
                "Source project is not inside a valid Git repository.",
            )
        }
        val currentHead = gitManager.getLastCommitHash()
            ?: return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.UNRESOLVABLE_HEAD,
                "Source Git repository has no resolvable HEAD commit.",
            )
        val currentBranch = gitManager.getCurrentBranchName()

        val lightweight = ActiveBaselineState.Intact(
            canonicalProjectDir = canonicalProjectDir,
            pathManager = pathManager,
            fullBuildInfo = fullBuildInfo,
            compileCommand = compileCommand,
            compileContextInfo = compileContextInfo,
            deployHistoryDb = deployHistoryDb,
            deployHistoryData = deployHistoryData,
            activeBranch = deployHistoryData.gitBranch?.takeIf { it.isNotBlank() },
            activeFullCommit = activeFullCommit,
            gitManager = gitManager,
            currentHead = currentHead,
            currentBranch = currentBranch,
            gitCommonDir = gitManager.commonGitDir,
            currentSettingsRevisions = currentSettingsRevisions,
        )

        if (!loadProjectModels) {
            if (!pathManager.gradleProjectInfoFile.isFile) {
                return ActiveBaselineState.Unusable(
                    ActiveBaselineFailureCode.MISSING_PROJECT_MODEL,
                    "Source gradle_project_infos.json is missing, incompatible, or unreadable.",
                )
            }
            return lightweight
        }
        return loadProjectModels(lightweight)
    }

    /** Upgrades a lightweight [ActiveBaselineState.Intact] inspection with primary and included-build project models. */
    fun loadProjectModels(state: ActiveBaselineState.Intact): ActiveBaselineState {
        val primaryProjectInfo = ProjectInfoSerializer(state.pathManager.gradleProjectInfoFile, logger)
            .loadPreservingFile(isSkipVersionCheck = false)
            ?: return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.MISSING_PROJECT_MODEL,
                "Source gradle_project_infos.json is missing, incompatible, or unreadable.",
            )
        if (primaryProjectInfo.modules.isEmpty()) {
            return ActiveBaselineState.Unusable(
                ActiveBaselineFailureCode.EMPTY_PROJECT_MODEL,
                "Source gradle_project_infos.json contains no modules.",
            )
        }

        val includedSnapshots = mutableListOf<Pair<String, JuggProjectInfo>>()
        val includedFiles = resolveIncludedBuildSnapshotFiles(state.pathManager.gradleIncludeBuildsFile)
        for (snapshotFile in includedFiles) {
            val info = ProjectInfoSerializer(snapshotFile, logger).loadPreservingFile(isSkipVersionCheck = false)
                ?: return ActiveBaselineState.Unusable(
                    ActiveBaselineFailureCode.MISSING_INCLUDED_BUILD_MODEL,
                    "Source included-build snapshot is missing or unreadable: ${snapshotFile.name}",
                )
            includedSnapshots += snapshotFile.name to info
        }

        val allModules = linkedMapOf<String, ModuleInfo>().apply {
            putAll(primaryProjectInfo.modules)
            includedSnapshots.forEach { (_, info) ->
                info.modules.forEach { (k, v) -> putIfAbsent(k, v) }
            }
        }
        val primaryModule = selectPrimaryModule(allModules, state.fullBuildInfo.buildTarget)
        return ActiveBaselineState.Intact(
            canonicalProjectDir = state.canonicalProjectDir,
            pathManager = state.pathManager,
            fullBuildInfo = state.fullBuildInfo,
            compileCommand = state.compileCommand,
            compileContextInfo = state.compileContextInfo,
            deployHistoryDb = state.deployHistoryDb,
            deployHistoryData = state.deployHistoryData,
            activeBranch = state.activeBranch,
            activeFullCommit = state.activeFullCommit,
            gitManager = state.gitManager,
            currentHead = state.currentHead,
            currentBranch = state.currentBranch,
            gitCommonDir = state.gitCommonDir,
            currentSettingsRevisions = state.currentSettingsRevisions,
            primaryProjectInfo = primaryProjectInfo,
            includedBuildSnapshots = includedSnapshots,
            allModules = allModules,
            primaryModule = primaryModule,
        )
    }
}
