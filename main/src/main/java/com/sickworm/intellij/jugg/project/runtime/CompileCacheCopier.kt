package com.sickworm.intellij.jugg.project.runtime

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CacheProgressReporter
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.isMac
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.CompileContextInfo
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployHistoryData
import com.sickworm.intellij.jugg.deploy.DeployHistoryDb
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.JuggProjectInfoSerialize
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator.isSameOrChild
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.hasMissingDependencies
import com.sickworm.intellij.jugg.project.info.resolveIncludedBuildSnapshotFiles
import com.sickworm.intellij.jugg.runtime.PluginInfoReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Host-neutral cache management contract exposed to MCP actions and CLI commands. */
interface ICompileCacheManager {
    fun copyFrom(sourceProjectDir: String): CacheOperationResult
    fun saveSnapshot(name: String?): CacheOperationResult
    fun restoreSnapshot(name: String? = null, id: String? = null): CacheOperationResult
    fun listSnapshots(all: Boolean): CacheOperationResult
    fun dropSnapshot(id: String): CacheOperationResult
}

/** Structured result returned by cache copy, save, restore, list, and drop operations. */
data class CacheOperationResult(
    val isSuccess: Boolean,
    val outcome: String,
    val message: String,
    val reason: String? = null,
    val data: Map<String, Any?> = emptyMap(),
)

/** Host-side hooks used by [CompileCacheCopier] and [CompileCacheSnapshotStore] without coupling to IDE APIs. */
interface ICompileCacheHostBridge {
    val pathManager: JuggPathManager
    val deployHistoryManager: IDeployHistoryManager
    val deployFileManager: DeployFileManager
    fun isCompiling(): Boolean
    fun <T : Any> tryWithProjectWriteLocked(
        command: String,
        claimRuntimeOwner: Boolean = true,
        action: () -> T,
    ): T?
    fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean
    fun clearRuntimeStateAfterCacheRollback()
    fun findLiveSourceHost(canonicalSourceProjectDir: File): ILiveCacheSourceHost? = null
    fun currentCompileTarget(): Pair<BuildTarget, String>? = null
}

/** Read-only handle to another initialized project inside the same JVM. */
interface ILiveCacheSourceHost {
    val pathManager: JuggPathManager
    fun isCompiling(): Boolean
    fun <T : Any> tryWithReadSnapshotLocked(
        command: String,
        action: (LiveCacheSourceState) -> T,
    ): T?
}

/** Consistent in-memory undeployed/compiled input snapshot read inside the source project's lock. */
data class LiveCacheSourceState(
    val pathManager: JuggPathManager,
    val compiledSinceLastDeployPaths: Set<String>,
    val ownsPendingCompileLog: Boolean,
    val forcedRecompileRelativePaths: Set<String>,
    val hasPendingStagingOutputs: Boolean = false,
)

/**
 * Exports, validates, relocates, commits, and rolls back Jugg incremental compilation baselines.
 * Shared by cross-worktree copy, manual snapshot save/restore, and pre-fallback automatic recovery.
 */
class CompileCacheCopier(
    private val logger: Logger,
) {

    companion object {
        const val BUNDLE_FORMAT_VERSION = 2
        private const val LEGACY_BUNDLE_FORMAT_VERSION = 1
        internal val CURRENT_PROJECT_INFO_MODEL_VERSION: Int =
            JuggProjectInfoSerialize.serialize(JuggProjectInfo(emptyMap(), null)).version
        private const val DISK_SAFETY_MARGIN_BYTES = 64L * 1024L * 1024L
        private const val APFS_SINGLE_FILE_CLONE_MIN_BYTES = 1024L * 1024L
        private const val PARALLEL_VERIFY_MIN_FILES = 128
        private const val CANCEL_CHECK_INTERVAL = 256
        private const val LIVE_SOURCE_LOCK_RETRY_MS = 500L
        private const val LOGICAL_PROJECT_ROOT = "/__jugg_logical_project_root__"
        private const val LOGICAL_JUGG_ROOT = "/__jugg_logical_project_root__/build/jugg"

        private val PRIVATE_KEY = Regex(
            """(?i)password|passwd|secret|token|cookie|api[-_.]?key|private[-_.]?key|access[-_.]?key|auth|credential"""
        )
        private val URL_WITH_USER_INFO = Regex("""://[^/\s]+@""")
        private val PROPERTY_OPTIONS = setOf("-P", "-D", "--project-prop", "--system-prop")

        private fun hasSensitiveArguments(command: String): Boolean {
            if (URL_WITH_USER_INFO.containsMatchIn(command)) return true
            var propertyFollows = false
            for (arg in command.replace("'", "").replace("\"", "").split(Regex("""\s+"""))) {
                val property = arg.removePrefix("--project-prop=").removePrefix("--system-prop=")
                if ((propertyFollows || arg.startsWith('-') || '=' in arg) &&
                    PRIVATE_KEY.containsMatchIn(property.substringBefore('='))) return true
                propertyFollows = arg in PROPERTY_OPTIONS
            }
            return false
        }

        private fun isSafeRelative(path: String): Boolean {
            val normalized = path.replace('\\', '/')
            return normalized.isNotBlank() && !normalized.startsWith('/') && ':' !in normalized &&
                normalized.split('/').none { it == ".." || it == "." || it.isEmpty() }
        }

        private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

        /**
         * Removes leftover `import_*` directories from earlier interrupted imports while holding the
         * project write lock. Never removes [currentWorkDir] or concurrent `copy_*` export staging.
         */
        private fun cleanStaleImportWorkDirs(
            pathManager: JuggPathManager,
            currentWorkDir: File,
            logger: Logger,
        ) {
            val tempRoot = pathManager.cacheImportTempDir
            if (!tempRoot.isDirectory || Files.isSymbolicLink(tempRoot.toPath())) return
            val currentCanonical = runCatching { currentWorkDir.canonicalFile }
                .getOrElse { currentWorkDir.absoluteFile.normalize() }
            for (child in tempRoot.listFiles().orEmpty()) {
                if (!child.name.startsWith("import_")) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                val childCanonical = runCatching { child.canonicalFile }
                    .getOrElse { child.absoluteFile.normalize() }
                if (childCanonical == currentCanonical) continue
                discardTemporaryTree(child, logger)
            }
        }

        private fun transactionPaths(paths: JuggPathManager): List<File> = listOf(
            paths.compileContextDbDir, paths.deployHistoryDbDir, paths.projectInfosDir,
            paths.localClasspathStoragePathManager.rootDir, paths.settingsAppliedFile,
            paths.deploymentCacheDbFile, paths.deploymentCacheTempFile, paths.stagingDir,
            File(paths.compileRootDir, "compiled"), File(paths.compileRootDir, "incremental"),
            File(paths.databaseDir, "resource_apks"), File(paths.databaseDir, "apk"),
            File(paths.databaseDir, "source_files.db"),
        )

        private fun restoreBackupDirectories(paths: JuggPathManager, backupDir: File, pending: List<String>?) {
            for (target in transactionPaths(paths)) {
                val backup = File(backupDir, target.name)
                val absent = File(backupDir, ".absent-${target.name}")
                // No marker means the original was never moved, or was already restored.
                if (backup.exists()) {
                    deleteTree(target)
                    moveReplacing(backup, target)
                } else if (absent.isFile) {
                    deleteTree(target)
                    Files.delete(absent.toPath())
                }
            }
            if (!pending.isNullOrEmpty()) {
                require(pending.all { isSafeRelative(it) })
                writeTextAtomically(File(paths.deployHistoryDbDir, "forced_recompile_paths.json"), gson.toJson(pending))
            }
            DeployHistoryData.invalidateCache(File(paths.deployHistoryDbDir, "deploy_history.json"))
        }

        internal fun deleteTree(root: File) {
            if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(root.toPath(), object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    Files.delete(file)
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): java.nio.file.FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
        }

        private fun discardTemporaryTree(dir: File, logger: Logger) {
            try {
                deleteTree(dir)
            } catch (e: IOException) {
                logger.debug("Cannot clean temporary import directory $dir", e)
            }
        }

        internal fun moveReplacing(source: File, target: File) {
            target.parentFile?.mkdirs()
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        internal fun writeTextAtomically(target: File, content: String) {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(temp).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                moveReplacing(temp, target)
            } finally {
                temp.delete()
            }
        }

        internal fun readCurrentSettingsRevisions(): SettingsRevisions {
            val snapshot = runCatching { JuggSettings.snapshot() }.getOrNull() ?: JsonObject()
            return SettingsRevisions(
                backupClasspathRevision = snapshot["backupClasspathRevision"]?.asLong ?: 0L,
                deviceCompatRevision = snapshot["deviceCompatRevision"]?.asLong ?: 0L,
                nativeSandboxRevision = snapshot["nativeSandboxRevision"]?.asLong ?: 0L,
            )
        }

        internal fun readAppliedSettingsRevisions(pathManager: JuggPathManager): SettingsRevisions {
            val file = pathManager.settingsAppliedFile
            if (!file.isFile) {
                return SettingsRevisions(0L, 0L, 0L)
            }
            return try {
                val obj = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
                SettingsRevisions(
                    backupClasspathRevision = obj["backupClasspathRevision"]?.asLong ?: 0L,
                    deviceCompatRevision = obj["deviceCompatRevision"]?.asLong ?: 0L,
                    nativeSandboxRevision = obj["nativeSandboxRevision"]?.asLong ?: 0L,
                )
            } catch (_: Exception) {
                SettingsRevisions(0L, 0L, 0L)
            }
        }

        internal fun isSettingsRevisionCompatible(
            baselineRevisions: SettingsRevisions,
            currentRevisions: SettingsRevisions,
        ): Boolean {
            if (currentRevisions.backupClasspathRevision > baselineRevisions.backupClasspathRevision) {
                return false
            }
            if (currentRevisions.nativeSandboxRevision > baselineRevisions.nativeSandboxRevision &&
                !JuggSettings.isEnableNativeSandboxDeploy
            ) {
                return false
            }
            return true
        }

        internal fun writeAppliedSettingsRevisions(pathManager: JuggPathManager, revisions: SettingsRevisions) {
            val next = JsonObject().apply {
                addProperty("backupClasspathRevision", revisions.backupClasspathRevision)
                addProperty("deviceCompatRevision", revisions.deviceCompatRevision)
                addProperty("nativeSandboxRevision", revisions.nativeSandboxRevision)
            }
            writeTextAtomically(pathManager.settingsAppliedFile, next.toString())
        }

        internal fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun sha256String(text: String): String {
            return MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        internal fun isGradleProjectDir(dir: File): Boolean {
            return dir.isDirectory && (
                File(dir, "settings.gradle").isFile ||
                    File(dir, "settings.gradle.kts").isFile ||
                    File(dir, "build.gradle").isFile ||
                    File(dir, "build.gradle.kts").isFile
                )
        }
    }

    /** Copies the current incremental compilation cache from [sourceProjectDir] into [targetHost]. */
    fun copyProjectCache(
        sourceProjectDir: File,
        targetHost: ICompileCacheHostBridge,
    ): CacheOperationResult {
        val startMs = System.currentTimeMillis()
        val targetProjectDir = runCatching { targetHost.pathManager.projectDir.canonicalFile }
            .getOrElse { targetHost.pathManager.projectDir.absoluteFile.normalize() }

        if (!sourceProjectDir.exists() || !sourceProjectDir.isDirectory) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "sourceMissing",
                message = "Source project directory does not exist: ${sourceProjectDir.path}",
            )
        }
        val canonicalSource = runCatching { sourceProjectDir.canonicalFile }
            .getOrElse { sourceProjectDir.absoluteFile.normalize() }

        if (!isGradleProjectDir(canonicalSource)) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "sourceInvalid",
                message = "Source directory is not a Gradle project root: ${canonicalSource.path}",
            )
        }
        if (!isGradleProjectDir(targetProjectDir)) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "invalidTarget",
                message = "Target directory is not a Gradle project root: ${targetProjectDir.path}",
            )
        }

        val sourcePathManager = JuggPathManager(canonicalSource)
        if (canonicalSource == targetProjectDir ||
            canonicalSource.isSameOrChild(targetProjectDir) ||
            targetProjectDir.isSameOrChild(canonicalSource) ||
            sourcePathManager.juggRootDir.isSameOrChild(targetHost.pathManager.juggRootDir) ||
            targetHost.pathManager.juggRootDir.isSameOrChild(sourcePathManager.juggRootDir)
        ) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "invalidTarget",
                message = "Source and target project/cache directories must be distinct and non-overlapping.",
            )
        }

        // Step 1: Check target state under target lock, then release BEFORE touching source A.
        if (targetHost.isCompiling()) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "targetBusy",
                message = "Target project is currently compiling.",
            )
        }
        val targetPrecheck = targetHost.tryWithProjectWriteLocked("Check target cache before copy") {
            inspectTargetReadiness(targetHost)
        } ?: return CacheOperationResult(
            isSuccess = false,
            outcome = "failed",
            reason = "targetBusy",
            message = "Target project is busy with another Jugg operation.",
        )

        if (targetPrecheck.state == TargetReadiness.READY) {
            return CacheOperationResult(
                isSuccess = true,
                outcome = "targetReady",
                message = "Target project already has a usable compilation cache baseline.",
                data = mapOf(
                    "outcome" to "targetReady",
                    "targetProjectDir" to targetProjectDir.path,
                    "sourceProjectDir" to canonicalSource.path,
                    "costMs" to (System.currentTimeMillis() - startMs),
                ),
            )
        }
        if (targetPrecheck.state == TargetReadiness.CONFLICT) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "targetConflict",
                message = targetPrecheck.detail ?: "Target project has conflicting or damaged local Jugg state.",
                data = mapOf(
                    "reason" to "targetConflict",
                    "targetProjectDir" to targetProjectDir.path,
                ),
            )
        }

        // Step 2: Export source A into an independent temporary directory on target B's filesystem (NOT holding B's lock!).
        val txId = "copy_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val bundleDir = File(targetHost.pathManager.cacheImportTempDir, "$txId/bundle")
        val expectedTarget = targetHost.currentCompileTarget()
        try {
            val exportResult = exportFromSourceProject(
                sourceProjectDir = canonicalSource,
                bundleDir = bundleDir,
                targetHost = targetHost,
                useLogicalRoot = true,
                expectedTarget = expectedTarget,
            )
            if (!exportResult.isSuccess) {
                return exportResult.toFailureResult(startMs)
            }
            val manifest = requireNotNull(exportResult.manifest)
            if (expectedTarget != null &&
                (manifest.buildTarget != expectedTarget.first.name || manifest.compileCommand != expectedTarget.second)
            ) {
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "incompatible",
                    message = "Source active cache targets ${manifest.buildTarget} (${manifest.compileCommand}), " +
                        "which does not match target's selected ${expectedTarget.first.name} (${expectedTarget.second}).",
                    data = mapOf(
                        "reason" to "incompatible",
                        "sourceProjectDir" to canonicalSource.path,
                        "targetProjectDir" to targetProjectDir.path,
                        "sourceBuildTarget" to manifest.buildTarget,
                        "sourceCompileCommand" to manifest.compileCommand,
                        "targetBuildTarget" to expectedTarget.first.name,
                        "targetCompileCommand" to expectedTarget.second,
                        "costMs" to (System.currentTimeMillis() - startMs),
                    ),
                )
            }

            // Step 3: Import exported bundle into target B with rollback protection.
            val importResult = importBundleIntoTarget(
                bundleDir = bundleDir,
                manifest = manifest,
                targetHost = targetHost,
                alreadyHoldsTargetLock = false,
                requireTargetEmpty = true,
                verifyBeforeCommit = {
                    val liveTarget = targetHost.currentCompileTarget()
                    if (liveTarget != null &&
                        (manifest.buildTarget != liveTarget.first.name || manifest.compileCommand != liveTarget.second)
                    ) {
                        "Target run configuration changed to ${liveTarget.first.name} (${liveTarget.second}) during cache copy."
                    } else {
                        null
                    }
                },
                postReloadValidator = null,
            )
            if (!importResult.isSuccess) {
                return importResult.toOperationResult(
                    mapOf(
                        "sourceProjectDir" to canonicalSource.path,
                        "costMs" to (System.currentTimeMillis() - startMs),
                    ),
                )
            }
            val outcome = importResult.outcome
            return CacheOperationResult(
                isSuccess = true,
                outcome = outcome,
                message = if (outcome == "targetReady") {
                    "Target project already has a usable compilation cache baseline."
                } else {
                    buildCopySuccessMessage(manifest, importResult.signingCredentialsStripped, System.currentTimeMillis() - startMs)
                },
                data = mapOf(
                    "outcome" to outcome,
                    "sourceProjectDir" to canonicalSource.path,
                    "targetProjectDir" to targetProjectDir.path,
                    "baseCommit" to manifest.fullBuildCommit,
                    "headCommit" to manifest.headCommit,
                    "fileCount" to manifest.fileCount,
                    "sizeBytes" to manifest.logicalSizeBytes,
                    "signingCredentialsStripped" to importResult.signingCredentialsStripped,
                    "forcedRecompileCount" to manifest.forcedRecompilePaths.size,
                    "costMs" to (System.currentTimeMillis() - startMs),
                ),
            )
        } finally {
            bundleDir.parentFile?.let { discardTemporaryTree(it, logger) }
        }
    }

    /**
     * Metadata-only inspection of the current active baseline inside an already-locked project.
     * Returns [SwitchBaselineInspectionOutcome.NoSwitch] when neither branch nor same-target compile command changed,
     * [SwitchBaselineInspectionOutcome.NotExportable] when the baseline cannot be exported cleanly,
     * or [SwitchBaselineInspectionOutcome.Ready] with snapshot ownership and size metadata.
     */
    internal fun inspectActiveBaselineForSwitchBackup(
        host: ICompileCacheHostBridge,
        nextBuildTarget: BuildTarget,
        nextCompileCommand: String,
    ): SwitchBaselineInspectionOutcome {
        val sourcePathManager = host.pathManager
        val sourceProjectDir = runCatching { sourcePathManager.projectDir.canonicalFile }
            .getOrElse { sourcePathManager.projectDir.absoluteFile.normalize() }
        val sourceCompileContextDb = CompileContextDb(
            juggRootDir = sourcePathManager.juggRootDir,
            dbDir = sourcePathManager.compileContextDbDir,
            logger = logger,
        )
        if (File(sourcePathManager.juggRootDir, ".dirty").exists()) {
            return SwitchBaselineInspectionOutcome.NotExportable
        }
        if (sourceCompileContextDb.isLastFullCompileFailed || !sourceCompileContextDb.hasBeenFullCompiled) {
            return SwitchBaselineInspectionOutcome.NotExportable
        }
        val fullBuildInfo = sourceCompileContextDb.getFullBuildInfoFromDb()
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        val compileCommand = fullBuildInfo.compileCommand?.takeIf { it.isNotBlank() }
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        val sourceHistoryDb = DeployHistoryDb(
            projectDir = sourceProjectDir,
            dbDir = sourcePathManager.deployHistoryDbDir,
            fileChangesHandler = FileChangesHandler(sourceProjectDir, sourcePathManager.juggRootDir, logger),
            logger = logger,
        )
        val deployHistoryData = sourceHistoryDb.readDeployHistoryDataReadOnly()
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        if (!deployHistoryData.hasValidGitHistory || deployHistoryData.fullCompileGitCommitHash.isNullOrBlank()) {
            return SwitchBaselineInspectionOutcome.NotExportable
        }
        val gitManager = GitManager.createGitManagerAndTrySearchParent(sourceProjectDir) as? GitManager
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        if (!gitManager.hasInitGit) return SwitchBaselineInspectionOutcome.NotExportable
        val currentHead = gitManager.getLastCommitHash()
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        val currentBranch = gitManager.getCurrentBranchName()

        val baselineBranch = deployHistoryData.gitBranch?.takeIf { it.isNotBlank() }
        val isBuildTargetChanged = fullBuildInfo.buildTarget != nextBuildTarget
        val isCompileCommandChanged = !isBuildTargetChanged && compileCommand != nextCompileCommand
        val isBranchChanged = baselineBranch != null && baselineBranch != currentBranch
        if (!isCompileCommandChanged && !isBranchChanged) {
            return SwitchBaselineInspectionOutcome.NoSwitch
        }

        if (hasSensitiveArguments(compileCommand)) return SwitchBaselineInspectionOutcome.NotExportable
        val compileContextInfo = sourceCompileContextDb.readCompileContextReadOnly()
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        if (!hasAnyModuleBuildOutput(compileContextInfo)) {
            return SwitchBaselineInspectionOutcome.NotExportable
        }
        val currentSettingsRevisions = readCurrentSettingsRevisions()
        if (!isSettingsRevisionCompatible(readAppliedSettingsRevisions(sourcePathManager), currentSettingsRevisions)) {
            return SwitchBaselineInspectionOutcome.NotExportable
        }
        val primaryProjectInfo = ProjectInfoSerializer(sourcePathManager.gradleProjectInfoFile, logger)
            .loadPreservingFile(isSkipVersionCheck = false)
            ?: return SwitchBaselineInspectionOutcome.NotExportable
        if (primaryProjectInfo.modules.isEmpty()) return SwitchBaselineInspectionOutcome.NotExportable
        val includedFiles = resolveIncludedBuildSnapshotFiles(sourcePathManager.gradleIncludeBuildsFile)
        val allSourceModules = linkedMapOf<String, ModuleInfo>().apply { putAll(primaryProjectInfo.modules) }
        for (snapshotFile in includedFiles) {
            val info = ProjectInfoSerializer(snapshotFile, logger).loadPreservingFile(isSkipVersionCheck = false)
                ?: return SwitchBaselineInspectionOutcome.NotExportable
            info.modules.forEach { (k, v) -> allSourceModules.putIfAbsent(k, v) }
        }
        val liveState = LiveCacheSourceState(
            pathManager = sourcePathManager,
            ownsPendingCompileLog = host.deployHistoryManager.ownsPendingCompileLog,
            compiledSinceLastDeployPaths = host.deployFileManager.getCompiledSinceLastDeployPaths(),
            forcedRecompileRelativePaths = host.deployHistoryManager.getForcedRecompilePaths(),
            hasPendingStagingOutputs = host.deployFileManager.getStagingFiles().isNotEmpty(),
        )
        val forcedPaths = resolveSourceForcedRecompilePaths(sourceProjectDir, sourceHistoryDb, liveState)
        if (!forcedPaths.isSuccess) return SwitchBaselineInspectionOutcome.NotExportable

        val appModule = selectPrimaryModule(allSourceModules, fullBuildInfo.buildTarget)
        val baselineStateKey = computeBaselineStateKey(
            compileCommand = fullBuildInfo.compileCommand,
            buildTarget = fullBuildInfo.buildTarget.name,
            fullBuildCreatedAt = fullBuildInfo.createdAt,
            fullCompileGitCommitHash = deployHistoryData.fullCompileGitCommitHash,
            buildFileChecksums = computeBuildFilesChecksums(File(sourcePathManager.deployHistoryDbDir, "build_files")),
            settingsRevisions = currentSettingsRevisions,
        )
        val quickStateKey = computeQuickStateKey(
            baselineStateKey = baselineStateKey,
            deployHistoryData = deployHistoryData,
            forcedRecompilePaths = forcedPaths.relativePaths,
        )
        // For cross-branch backup, attribute the snapshot to the baseline's original branch and full-build commit
        // rather than the newly checked-out branch/HEAD so recovery matches the original branch and never false-matches the new branch.
        val snapshotBranchName = if (isBranchChanged) {
            baselineBranch!!
        } else {
            currentBranch ?: "detached/$currentHead"
        }
        val snapshotHeadCommitOverride = if (isBranchChanged) deployHistoryData.fullCompileGitCommitHash else null

        return SwitchBaselineInspectionOutcome.Ready(
            ActiveBaselineSwitchInspection(
                compileCommand = compileCommand,
                buildTarget = fullBuildInfo.buildTarget.name,
                appModuleName = appModule?.name.orEmpty(),
                buildVariant = appModule?.buildVariant.orEmpty(),
                branchName = snapshotBranchName,
                gitCommonDir = gitManager.commonGitDir.path,
                quickStateKey = quickStateKey,
                baselineStateKey = baselineStateKey,
                currentBranch = baselineBranch,
                nextBranch = currentBranch,
                isBranchChanged = isBranchChanged,
                isCompileCommandChanged = isCompileCommandChanged,
                snapshotHeadCommitOverride = snapshotHeadCommitOverride,
            ),
        )
    }

    /**
     * Metadata-only read-only inspection of the current active baseline for manual snapshot save preview.
     * Does not require a branch or compile-command switch and never mutates project files or locks.
     */
    internal fun inspectActiveBaselineForManualSave(
        host: ICompileCacheHostBridge,
    ): ManualSaveBaselineInspectionOutcome {
        if (host.isCompiling()) {
            return ManualSaveBaselineInspectionOutcome.NotExportable("Project is currently compiling.")
        }
        val sourcePathManager = host.pathManager
        val sourceProjectDir = runCatching { sourcePathManager.projectDir.canonicalFile }
            .getOrElse { sourcePathManager.projectDir.absoluteFile.normalize() }
        val sourceCompileContextDb = CompileContextDb(
            juggRootDir = sourcePathManager.juggRootDir,
            dbDir = sourcePathManager.compileContextDbDir,
            logger = logger,
        )
        if (File(sourcePathManager.juggRootDir, ".dirty").exists()) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Current build cache is dirty; run a full Gradle build first.",
            )
        }
        if (sourceCompileContextDb.isLastFullCompileFailed || !sourceCompileContextDb.hasBeenFullCompiled) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "No valid full Gradle build baseline found.",
            )
        }
        val fullBuildInfo = sourceCompileContextDb.getFullBuildInfoFromDb()
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable("No valid full Gradle build baseline found.")
        val compileCommand = fullBuildInfo.compileCommand?.takeIf { it.isNotBlank() }
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable("No valid full Gradle build baseline found.")
        val sourceHistoryDb = DeployHistoryDb(
            projectDir = sourceProjectDir,
            dbDir = sourcePathManager.deployHistoryDbDir,
            fileChangesHandler = FileChangesHandler(sourceProjectDir, sourcePathManager.juggRootDir, logger),
            logger = logger,
        )
        val deployHistoryData = sourceHistoryDb.readDeployHistoryDataReadOnly()
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Deployment history is unavailable for the current baseline.",
            )
        if (!deployHistoryData.hasValidGitHistory || deployHistoryData.fullCompileGitCommitHash.isNullOrBlank()) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Current baseline does not have valid Git history.",
            )
        }
        val gitManager = GitManager.createGitManagerAndTrySearchParent(sourceProjectDir) as? GitManager
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Current project is not inside a valid Git repository.",
            )
        if (!gitManager.hasInitGit) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Current project is not inside a valid Git repository.",
            )
        }
        val currentHead = gitManager.getLastCommitHash()
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable("Unable to resolve current Git HEAD.")
        val currentBranch = gitManager.getCurrentBranchName()

        if (hasSensitiveArguments(compileCommand)) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Compile command contains sensitive arguments that cannot be saved.",
            )
        }
        val compileContextInfo = sourceCompileContextDb.readCompileContextReadOnly()
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable("Compile context is unavailable.")
        if (!hasAnyModuleBuildOutput(compileContextInfo)) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Module build outputs are missing; run a full Gradle build first.",
            )
        }
        val currentSettingsRevisions = readCurrentSettingsRevisions()
        if (!isSettingsRevisionCompatible(readAppliedSettingsRevisions(sourcePathManager), currentSettingsRevisions)) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Settings changed since the last full build; run a full Gradle build first.",
            )
        }
        val primaryProjectInfo = ProjectInfoSerializer(sourcePathManager.gradleProjectInfoFile, logger)
            .loadPreservingFile(isSkipVersionCheck = false)
            ?: return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Project model is unavailable; sync or run a full Gradle build first.",
            )
        if (primaryProjectInfo.modules.isEmpty()) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                "Project model has no modules; sync or run a full Gradle build first.",
            )
        }
        val includedFiles = resolveIncludedBuildSnapshotFiles(sourcePathManager.gradleIncludeBuildsFile)
        val allSourceModules = linkedMapOf<String, ModuleInfo>().apply { putAll(primaryProjectInfo.modules) }
        for (snapshotFile in includedFiles) {
            val info = ProjectInfoSerializer(snapshotFile, logger).loadPreservingFile(isSkipVersionCheck = false)
                ?: return ManualSaveBaselineInspectionOutcome.NotExportable(
                    "Included build model is unavailable; run a full Gradle build first.",
                )
            info.modules.forEach { (k, v) -> allSourceModules.putIfAbsent(k, v) }
        }
        val liveState = LiveCacheSourceState(
            pathManager = sourcePathManager,
            ownsPendingCompileLog = host.deployHistoryManager.ownsPendingCompileLog,
            compiledSinceLastDeployPaths = host.deployFileManager.getCompiledSinceLastDeployPaths(),
            forcedRecompileRelativePaths = host.deployHistoryManager.getForcedRecompilePaths(),
            hasPendingStagingOutputs = host.deployFileManager.getStagingFiles().isNotEmpty(),
        )
        val forcedPaths = resolveSourceForcedRecompilePaths(sourceProjectDir, sourceHistoryDb, liveState)
        if (!forcedPaths.isSuccess) {
            return ManualSaveBaselineInspectionOutcome.NotExportable(
                forcedPaths.errorMessage ?: "Pending incremental compilation inputs cannot be exported cleanly.",
            )
        }

        val appModule = selectPrimaryModule(allSourceModules, fullBuildInfo.buildTarget)
        return ManualSaveBaselineInspectionOutcome.Ready(
            ActiveBaselineManualSaveInspection(
                compileCommand = compileCommand,
                buildTarget = fullBuildInfo.buildTarget.name,
                appModuleName = appModule?.name.orEmpty(),
                buildVariant = appModule?.buildVariant.orEmpty(),
                branchName = currentBranch,
                headCommit = currentHead,
                gitCommonDir = gitManager.commonGitDir.path,
            ),
        )
    }

    private fun hasAnyModuleBuildOutput(compileContextInfo: CompileContextInfo): Boolean {
        return compileContextInfo.moduleBuildPathInfos.values.any { info ->
            info.allBuildPaths.any { it.isFile || (it.isDirectory && it.list()?.isNotEmpty() == true) }
        }
    }

    /** Exports the current project's compilation cache into [bundleDir] using logical root placeholders. */
    internal fun exportCurrentProjectToBundle(
        host: ICompileCacheHostBridge,
        bundleDir: File,
        alreadyHoldsLock: Boolean = false,
        ignoreHostCompilingCheck: Boolean = false,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
        overrideSnapshotBranch: String? = null,
        overrideSnapshotHeadCommit: String? = null,
    ): ExportBundleResult {
        val action: () -> ExportBundleResult = {
            if (!ignoreHostCompilingCheck && host.isCompiling()) {
                ExportBundleResult.failure("sourceBusy", "Project is currently compiling.")
            } else {
                val liveState = LiveCacheSourceState(
                    pathManager = host.pathManager,
                    ownsPendingCompileLog = host.deployHistoryManager.ownsPendingCompileLog,
                    compiledSinceLastDeployPaths = host.deployFileManager.getCompiledSinceLastDeployPaths(),
                    forcedRecompileRelativePaths = host.deployHistoryManager.getForcedRecompilePaths(),
                    hasPendingStagingOutputs = host.deployFileManager.getStagingFiles().isNotEmpty(),
                )
                exportFromLockedSource(
                    sourcePathManager = host.pathManager,
                    liveState = liveState,
                    bundleDir = bundleDir,
                    useLogicalRoot = true,
                    progress = progress,
                    overrideSnapshotBranch = overrideSnapshotBranch,
                    overrideSnapshotHeadCommit = overrideSnapshotHeadCommit,
                )
            }
        }
        return if (alreadyHoldsLock) {
            action()
        } else {
            host.tryWithProjectWriteLocked("Export compile cache snapshot", claimRuntimeOwner = false, action = action)
                ?: ExportBundleResult.failure("sourceBusy", "Project is busy with another Jugg operation.")
        }
    }

    /** Reads and validates a snapshot/bundle manifest without mutating any project state. */
    internal fun readBundleManifest(bundleDir: File): CacheBundleManifest? {
        val manifestFile = File(bundleDir, "manifest.json")
        if (!manifestFile.isFile) return null
        return try {
            gson.fromJson(manifestFile.readText(Charsets.UTF_8), CacheBundleManifest::class.java)
        } catch (e: Exception) {
            logger.debug("Failed to read cache bundle manifest from ${manifestFile.path}", e)
            null
        }
    }

    /**
     * Imports a validated bundle into [targetHost] with staging, atomic commit, host reload, and full rollback on failure.
     *
     * When [alreadyHoldsTargetLock] is true (used by pre-fallback auto-recovery), runs inside the caller's project write transaction.
     * When [postReloadValidator] returns false, rolls back to the exact previous active cache and reloads it.
     */
    internal fun importBundleIntoTarget(
        bundleDir: File,
        manifest: CacheBundleManifest,
        targetHost: ICompileCacheHostBridge,
        alreadyHoldsTargetLock: Boolean,
        requireTargetEmpty: Boolean,
        verifyBeforeCommit: (() -> String?)?,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
        postReloadValidator: (() -> Boolean)? = null,
    ): ImportBundleResult {
        val targetPathManager = targetHost.pathManager
        val targetProjectDir = runCatching { targetPathManager.projectDir.canonicalFile }
            .getOrElse { targetPathManager.projectDir.absoluteFile.normalize() }

        // Validate manifest schema, model version, and file integrity before touching target.
        checkNotCanceled(progress)
        progress.update("Verifying cache snapshot...", 0.05)
        val integrityError = try {
            verifyBundleIntegrity(bundleDir, manifest, progress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ImportBundleResult.failure("sourceInvalid", "Cannot verify cache bundle: ${e.message}")
        }
        if (integrityError != null) {
            return ImportBundleResult.failure("sourceInvalid", integrityError)
        }
        if (manifest.projectInfoModelVersion != CURRENT_PROJECT_INFO_MODEL_VERSION) {
            return ImportBundleResult.failure(
                "incompatible",
                "Cache model version (${manifest.projectInfoModelVersion}) does not match current Jugg model version ($CURRENT_PROJECT_INFO_MODEL_VERSION).",
            )
        }
        val currentSettingsRevisions = readCurrentSettingsRevisions()
        if (!isSettingsRevisionCompatible(manifest.settingsRevisions, currentSettingsRevisions)) {
            return ImportBundleResult.failure(
                "incompatible",
                "Cache baseline was created before a global Jugg setting change that invalidates incremental caches.",
            )
        }

        // Prepare target-relocated staging directory on target's own volume (outside lock when possible).
        val txId = "import_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val txWorkDir = File(targetPathManager.cacheImportTempDir, txId)
        val readyDir = File(txWorkDir, "ready")
        val backupDir = File(txWorkDir, "backup")
        try {
            val requiredDiskBytes = manifest.logicalSizeBytes + DISK_SAFETY_MARGIN_BYTES
            val targetVolume = existingAncestor(targetPathManager.juggRootDir)
            if (targetVolume.usableSpace < requiredDiskBytes) {
                return ImportBundleResult.failure(
                    "insufficientDiskSpace",
                    "Not enough free disk space on target volume to stage cache import (need ${requiredDiskBytes / (1024 * 1024)} MiB, available ${targetVolume.usableSpace / (1024 * 1024)} MiB).",
                )
            }

            checkNotCanceled(progress)
            progress.update("Preparing cache snapshot...", 0.55)
            val prepared = prepareTargetReadyDirectory(
                bundleDir = bundleDir,
                manifest = manifest,
                targetPathManager = targetPathManager,
                targetProjectDir = targetProjectDir,
                readyDir = readyDir,
                progress = progress,
            )
            if (!prepared.isSuccess) {
                return prepared
            }

            checkNotCanceled(progress)
            progress.update("Applying cache snapshot...", 0.90)

            val commitAction: () -> ImportBundleResult = {
                commitPreparedToTarget(
                    targetHost = targetHost,
                    manifest = manifest,
                    readyDir = readyDir,
                    backupDir = backupDir,
                    requireTargetEmpty = requireTargetEmpty,
                    verifyBeforeCommit = {
                        verifyBeforeCommit?.invoke() ?: if (currentSettingsRevisions != readCurrentSettingsRevisions()) {
                            "Global settings changed during cache preparation."
                        } else {
                            requireNotNull(prepared.verifyInputs).invoke()
                        }
                    },
                    postReloadValidator = postReloadValidator,
                    currentSettingsRevisions = currentSettingsRevisions,
                    signingCredentialsStripped = prepared.signingCredentialsStripped,
                )
            }
            return if (alreadyHoldsTargetLock) {
                commitAction()
            } else {
                if (targetHost.isCompiling()) {
                    ImportBundleResult.failure("targetBusy", "Target project is currently compiling.")
                } else {
                    targetHost.tryWithProjectWriteLocked("Import compile cache", action = commitAction)
                        ?: ImportBundleResult.failure("targetBusy", "Target project is busy with another Jugg operation.")
                }
            }
        } finally {
            discardTemporaryTree(txWorkDir, logger)
        }
    }

    private fun exportFromSourceProject(
        sourceProjectDir: File,
        bundleDir: File,
        targetHost: ICompileCacheHostBridge,
        useLogicalRoot: Boolean,
        expectedTarget: Pair<BuildTarget, String>? = null,
    ): ExportBundleResult {
        val liveSourceHost = targetHost.findLiveSourceHost(sourceProjectDir)
        if (liveSourceHost != null) {
            if (liveSourceHost.isCompiling()) {
                return ExportBundleResult.failure("sourceBusy", "Source project is currently compiling.")
            }
            // Retry briefly if a short background index task (e.g. DeployFileManager#updateSourceFiles) holds the source lock.
            val deadlineMs = System.currentTimeMillis() + LIVE_SOURCE_LOCK_RETRY_MS
            while (true) {
                if (liveSourceHost.isCompiling()) {
                    return ExportBundleResult.failure("sourceBusy", "Source project is currently compiling.")
                }
                val result = liveSourceHost.tryWithReadSnapshotLocked("Export compile cache") { liveState ->
                    if (liveSourceHost.isCompiling()) {
                        ExportBundleResult.failure("sourceBusy", "Source project is currently compiling.")
                    } else {
                        exportFromLockedSource(
                            liveState.pathManager,
                            liveState,
                            bundleDir,
                            useLogicalRoot,
                            expectedTarget = expectedTarget,
                        )
                    }
                }
                if (result != null) {
                    return result
                }
                if (System.currentTimeMillis() >= deadlineMs) {
                    return ExportBundleResult.failure("sourceBusy", "Source project is busy with another Jugg operation.")
                }
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ExportBundleResult.failure("sourceBusy", "Interrupted while waiting for source project lock.")
                }
            }
        }

        // Offline source: acquire non-blocking independent file lease on source without touching source runtime owner.
        val sourcePathManager = JuggPathManager(sourceProjectDir)
        val sourceLockManager = FileExecutionLockManager(
            pathManager = sourcePathManager,
            runtimeIdentity = RuntimeIdentity("cache-copy", PluginInfoReader.getPluginVersion()),
            logger = logger,
        )
        return sourceLockManager.tryWithProjectLock("Export compile cache") {
            exportFromLockedSource(
                sourcePathManager,
                liveState = null,
                bundleDir = bundleDir,
                useLogicalRoot = useLogicalRoot,
                expectedTarget = expectedTarget,
            )
        } ?: ExportBundleResult.failure("sourceBusy", "Source project is locked by another Jugg process.")
    }

    private fun exportFromLockedSource(
        sourcePathManager: JuggPathManager,
        liveState: LiveCacheSourceState?,
        bundleDir: File,
        useLogicalRoot: Boolean,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
        expectedTarget: Pair<BuildTarget, String>? = null,
        overrideSnapshotBranch: String? = null,
        overrideSnapshotHeadCommit: String? = null,
    ): ExportBundleResult {
        val exportStartMs = System.currentTimeMillis()
        checkNotCanceled(progress)
        progress.update("Preparing cache backup...", 0.02)
        val sourceProjectDir = runCatching { sourcePathManager.projectDir.canonicalFile }
            .getOrElse { sourcePathManager.projectDir.absoluteFile.normalize() }

        val sourceCompileContextDb = CompileContextDb(
            juggRootDir = sourcePathManager.juggRootDir,
            dbDir = sourcePathManager.compileContextDbDir,
            logger = logger,
        )
        if (File(sourcePathManager.juggRootDir, ".dirty").exists()) {
            return ExportBundleResult.failure("sourceInvalid", "Source has a consumed CI baseline.")
        }
        if (sourceCompileContextDb.isLastFullCompileFailed) {
            return ExportBundleResult.failure("sourceInvalid", "Source project's last Gradle full build failed.")
        }
        if (!sourceCompileContextDb.hasBeenFullCompiled) {
            return ExportBundleResult.failure("sourceMissing", "Source project does not have a completed full-build baseline.")
        }

        val fullBuildInfo = sourceCompileContextDb.getFullBuildInfoFromDb()
            ?: return ExportBundleResult.failure("sourceInvalid", "Source full_build_info.json is missing or unreadable.")
        if (expectedTarget != null) {
            val sourceCmd = fullBuildInfo.compileCommand.orEmpty()
            if (fullBuildInfo.buildTarget != expectedTarget.first || sourceCmd != expectedTarget.second) {
                return ExportBundleResult.failure(
                    "incompatible",
                    "Source active cache targets ${fullBuildInfo.buildTarget.name} ($sourceCmd), " +
                        "which does not match target's selected ${expectedTarget.first.name} (${expectedTarget.second}).",
                )
            }
        }
        if (hasSensitiveArguments(fullBuildInfo.compileCommand.orEmpty())) {
            return ExportBundleResult.failure("sourceInvalid", "Cannot export a Gradle command with potentially sensitive arguments.")
        }
        val compileContextInfo = sourceCompileContextDb.readCompileContextReadOnly()
            ?: return ExportBundleResult.failure("sourceInvalid", "Source compile context (APKs or module build paths) is incomplete or unreadable.")
        if (!hasAnyModuleBuildOutput(compileContextInfo)) {
            return ExportBundleResult.failure("sourceInvalid", "Source module build outputs are missing (likely cleaned externally).")
        }

        val sourceFileChangesHandler = FileChangesHandler(sourceProjectDir, sourcePathManager.juggRootDir, logger)
        val sourceHistoryDb = DeployHistoryDb(
            projectDir = sourceProjectDir,
            dbDir = sourcePathManager.deployHistoryDbDir,
            fileChangesHandler = sourceFileChangesHandler,
            logger = logger,
        )
        val deployHistoryData = sourceHistoryDb.readDeployHistoryDataReadOnly()
            ?: return ExportBundleResult.failure("sourceInvalid", "Source deploy_history.json is missing or unreadable.")
        if (!deployHistoryData.hasValidGitHistory || deployHistoryData.fullCompileGitCommitHash.isNullOrBlank()) {
            return ExportBundleResult.failure("sourceInvalid", "Source deploy history has no valid Git base commit.")
        }

        val currentSettingsRevisions = readCurrentSettingsRevisions()
        val sourceAppliedRevisions = readAppliedSettingsRevisions(sourcePathManager)
        if (!isSettingsRevisionCompatible(sourceAppliedRevisions, currentSettingsRevisions)) {
            return ExportBundleResult.failure(
                "sourceInvalid",
                "Source cache was invalidated by a newer global Jugg setting; rebuild the source project first.",
            )
        }

        // Load primary and included-build project info strictly read-only (loadPreservingFile).
        val primaryProjectInfo = ProjectInfoSerializer(sourcePathManager.gradleProjectInfoFile, logger)
            .loadPreservingFile(isSkipVersionCheck = false)
            ?: return ExportBundleResult.failure("sourceInvalid", "Source gradle_project_infos.json is missing, incompatible, or unreadable.")
        if (primaryProjectInfo.modules.isEmpty()) {
            return ExportBundleResult.failure("sourceInvalid", "Source gradle_project_infos.json contains no modules.")
        }

        val includedSnapshots = mutableListOf<Pair<String, JuggProjectInfo>>()
        val includedFiles = resolveIncludedBuildSnapshotFiles(sourcePathManager.gradleIncludeBuildsFile)
        for (snapshotFile in includedFiles) {
            val info = ProjectInfoSerializer(snapshotFile, logger).loadPreservingFile(isSkipVersionCheck = false)
                ?: return ExportBundleResult.failure(
                    "sourceInvalid",
                    "Source included-build snapshot is missing or unreadable: ${snapshotFile.name}",
                )
            includedSnapshots += snapshotFile.name to info
        }
        val allSourceModules = linkedMapOf<String, ModuleInfo>().apply {
            putAll(primaryProjectInfo.modules)
            includedSnapshots.forEach { (_, info) ->
                info.modules.forEach { (k, v) -> putIfAbsent(k, v) }
            }
        }

        val gitManager = GitManager.createGitManagerAndTrySearchParent(sourceProjectDir) as? GitManager
        if (gitManager == null || !gitManager.hasInitGit) {
            return ExportBundleResult.failure("sourceInvalid", "Source project is not inside a valid Git repository.")
        }
        val observedHead = gitManager.getLastCommitHash()
            ?: return ExportBundleResult.failure("sourceInvalid", "Source Git repository has no resolvable HEAD commit.")
        val observedBranch = gitManager.getCurrentBranchName()
        val headCommit = overrideSnapshotHeadCommit ?: observedHead
        val branchName = overrideSnapshotBranch ?: observedBranch
        val gitCommonDir = gitManager.commonGitDir.path

        // Resolve compiled-but-undeployed and forced recompile paths.
        val forcedPathsResolution = resolveSourceForcedRecompilePaths(
            sourceProjectDir = sourceProjectDir,
            sourceHistoryDb = sourceHistoryDb,
            liveState = liveState,
        )
        if (!forcedPathsResolution.isSuccess) {
            return ExportBundleResult.failure("sourceInvalid", forcedPathsResolution.errorMessage!!)
        }
        val forcedRecompileRelativePaths = forcedPathsResolution.relativePaths

        // Capture source state markers before copying to detect concurrent external Gradle overwrites.
        val preCopyWatchlist = captureSourceConsistencyMarkers(sourcePathManager, compileContextInfo)

        // O(1) free disk space pre-check (APKs + safety margin) without walking tens of thousands of classpath files.
        var apkBytes = 0L
        compileContextInfo.apkInfos.forEach { apk -> apk.files.forEach { apkBytes += it.apkFile.length() } }
        val bundleVolume = existingAncestor(bundleDir)
        val minRequiredBytes = apkBytes + DISK_SAFETY_MARGIN_BYTES
        if (bundleVolume.usableSpace < minRequiredBytes) {
            return ExportBundleResult.failure(
                "insufficientDiskSpace",
                "Not enough free disk space to export cache (need at least ${minRequiredBytes / (1024 * 1024)} MiB, available ${bundleVolume.usableSpace / (1024 * 1024)} MiB).",
            )
        }
        val prepCostMs = System.currentTimeMillis() - exportStartMs

        // Begin clean export into bundleDir.
        bundleDir.deleteRecursively()
        bundleDir.mkdirs()

        val copyStats = CopyStats()
        val metadataChecksums = linkedMapOf<String, String>()

        // 1. Copy APKs.
        val apkStartMs = System.currentTimeMillis()
        checkNotCanceled(progress)
        progress.update("Backing up baseline APKs...", 0.10)
        val apkMappings = mutableListOf<ApkBundleEntry>()
        compileContextInfo.apkInfos.forEachIndexed { apkIdx, apkInfo ->
            apkInfo.files.forEachIndexed { unitIdx, unit ->
                checkNotCanceled(progress)
                val srcApk = unit.apkFile
                if (!srcApk.isFile || Files.isSymbolicLink(srcApk.toPath())) {
                    return ExportBundleResult.failure("sourceInvalid", "Source APK is missing or is a symbolic link: ${srcApk.name}")
                }
                val relTarget = "apks/${apkIdx}_${unitIdx}/${srcApk.name}"
                val dstApk = File(bundleDir, relTarget)
                val hash = copySingleFileIndependent(srcApk, dstApk, copyStats, computeHash = true)
                metadataChecksums[relTarget] = hash
                apkMappings += ApkBundleEntry(
                    apkLogicalIndex = apkIdx,
                    apkUnitIndex = unitIdx,
                    applicationId = apkInfo.applicationId,
                    instrumentationTargetPackage = apkInfo.instrumentationTargetPackage,
                    instrumentationRunner = apkInfo.instrumentationRunner,
                    moduleName = unit.moduleName,
                    debuggable = unit.debuggable,
                    storedRelativePath = relTarget,
                    fileName = srcApk.name,
                )
            }
        }
        val apkCostMs = System.currentTimeMillis() - apkStartMs

        // 2. Copy module build paths (from backed-up classpath or real module build dirs via allBuildPaths).
        val modulesStartMs = System.currentTimeMillis()
        checkNotCanceled(progress)
        progress.update("Backing up module build outputs...", 0.25)
        val classpathRootDst = File(bundleDir, "classpath/root")
        classpathRootDst.mkdirs()
        val moduleBuildSpecs = linkedMapOf<String, ModuleBuildBundleSpec>()
        val copiedSourceDirs = mutableSetOf<String>()
        val filesBeforeClasspath = copyStats.fileCount
        val bytesBeforeClasspath = copyStats.totalBytes
        val totalModules = compileContextInfo.moduleBuildPathInfos.size.coerceAtLeast(1)
        var moduleIndex = 0
        for ((moduleName, buildPathInfo) in compileContextInfo.moduleBuildPathInfos) {
            checkNotCanceled(progress)
            moduleIndex++
            if (moduleIndex == 1 || moduleIndex % 10 == 0 || moduleIndex == totalModules) {
                progress.update(
                    "Backing up module outputs ($moduleIndex/$totalModules)...",
                    0.25 + 0.60 * (moduleIndex.toDouble() / totalModules),
                )
            }
            val moduleRelPath = safeRelativePath(buildPathInfo.projectRootDir, buildPathInfo.moduleRootDir)
                ?: return ExportBundleResult.failure(
                    "sourceInvalid",
                    "Module build path escapes its project root for module $moduleName.",
                )
            if (buildPathInfo.buildDirRelativePath.isNotEmpty() && containsParentTraversal(buildPathInfo.buildDirRelativePath)) {
                return ExportBundleResult.failure(
                    "incompatible",
                    "Module $moduleName uses a build directory outside the project root (${buildPathInfo.buildDirRelativePath}).",
                )
            }
            for (buildPath in buildPathInfo.allBuildPaths) {
                if (!buildPath.exists()) continue
                val rel = safeRelativePath(buildPathInfo.projectRootDir, buildPath)
                    ?: return ExportBundleResult.failure(
                        "incompatible",
                        "Build path ${buildPath.name} for module $moduleName escapes its project root.",
                    )
                val dedupKey = "${buildPath.absoluteFile.normalize().path}->$rel"
                if (!copiedSourceDirs.add(dedupKey)) continue
                val dst = File(classpathRootDst, rel)
                try {
                    copyTreeIndependent(buildPath, dst, copyStats, progress)
                } catch (e: SymlinkRejectedException) {
                    return ExportBundleResult.failure("sourceInvalid", e.message ?: "Symbolic link rejected in source build output.")
                }
            }
            moduleBuildSpecs[moduleName] = ModuleBuildBundleSpec(
                moduleRelativePath = moduleRelPath,
                buildVariant = buildPathInfo.buildVariant,
                buildDirRelativePath = buildPathInfo.buildDirRelativePath,
            )
        }
        if (copyStats.fileCount == filesBeforeClasspath) {
            bundleDir.deleteRecursively()
            return ExportBundleResult.failure("sourceInvalid", "Source module build outputs are missing or empty (likely cleaned externally).")
        }

        // Copy optional backed-up libraries and native_strip baseline.
        val sourceLibrariesBackupDir = sourcePathManager.localClasspathStoragePathManager.librariesBackupDir
        var hasLibrariesBackup = false
        if (sourceLibrariesBackupDir.isDirectory && sourceLibrariesBackupDir.listFiles()?.isNotEmpty() == true) {
            try {
                copyTreeIndependent(sourceLibrariesBackupDir, File(bundleDir, "classpath/libraries"), copyStats, progress)
                hasLibrariesBackup = true
            } catch (e: SymlinkRejectedException) {
                return ExportBundleResult.failure("sourceInvalid", e.message ?: "Symbolic link rejected in libraries backup.")
            }
        }
        val sourceNativeStripDir = sourcePathManager.localClasspathStoragePathManager.nativeStripDir
        var hasNativeStrip = false
        if (sourceNativeStripDir.isDirectory && sourceNativeStripDir.listFiles()?.isNotEmpty() == true) {
            try {
                copyTreeIndependent(sourceNativeStripDir, File(bundleDir, "classpath/native_strip"), copyStats, progress)
                hasNativeStrip = true
            } catch (e: SymlinkRejectedException) {
                return ExportBundleResult.failure("sourceInvalid", e.message ?: "Symbolic link rejected in native_strip cache.")
            }
        }
        val classpathFileCount = copyStats.fileCount - filesBeforeClasspath
        val classpathTotalBytes = copyStats.totalBytes - bytesBeforeClasspath
        val modulesCostMs = System.currentTimeMillis() - modulesStartMs

        // 3. Copy committed deployed artifacts mapped by logical APK identity.
        val deployedEntries = sourceCompileContextDb.readDeployedEntriesReadOnly(compileContextInfo.apkInfos)
        val deployedBundleEntries = mutableListOf<DeployedBundleEntry>()
        for (entry in deployedEntries) {
            if (Files.isSymbolicLink(entry.file.toPath())) {
                return ExportBundleResult.failure("sourceInvalid", "Symbolic link rejected in deployed artifacts: ${entry.file.name}")
            }
            val subPrefix = if (entry.type == CompileOutput.Type.Dex) {
                "deployed/dex"
            } else {
                val typeDir = when (entry.type) {
                    CompileOutput.Type.Asset -> "asset"
                    CompileOutput.Type.NativeLib -> "native"
                    else -> "res"
                }
                "deployed/apk_${entry.apkLogicalIndex}_${entry.apkUnitIndex}/$typeDir"
            }
            val relTarget = "$subPrefix/${entry.relativePath.replace('\\', '/')}"
            val dstFile = File(bundleDir, relTarget)
            val hash = copySingleFileIndependent(entry.file, dstFile, copyStats, computeHash = true)
            metadataChecksums[relTarget] = hash
            deployedBundleEntries += DeployedBundleEntry(
                type = entry.type.name,
                apkLogicalIndex = entry.apkLogicalIndex,
                apkUnitIndex = entry.apkUnitIndex,
                relativePath = entry.relativePath,
                storedRelativePath = relTarget,
            )
        }

        // 4. Copy stashed build_files/ for build-file diffing.
        val metadataStartMs = System.currentTimeMillis()
        checkNotCanceled(progress)
        progress.update("Saving cache metadata...", 0.88)
        val sourceBuildFilesDir = File(sourcePathManager.deployHistoryDbDir, "build_files")
        if (sourceBuildFilesDir.isDirectory) {
            try {
                copyTreeIndependent(sourceBuildFilesDir, File(bundleDir, "build_files"), copyStats, progress)
            } catch (e: SymlinkRejectedException) {
                return ExportBundleResult.failure("sourceInvalid", e.message ?: "Symbolic link rejected in build_files.")
            }
        }

        // 5. Serialize relocated & sanitized project infos using logical root tokens.
        val logicalProjectRoot = File(LOGICAL_PROJECT_ROOT)
        val logicalJuggRoot = File(LOGICAL_JUGG_ROOT)
        val logicalClasspathRoot = File(logicalJuggRoot, "classpath/root")

        // Collect equivalent non-canonical root aliases (e.g., macOS /var <-> /private/var) that resolve to sourceProjectDir.
        val sourceRootAliases = collectEquivalentSourceAliases(sourceProjectDir, sourcePathManager, primaryProjectInfo)
        val sourceJuggAliases = sourceRootAliases.map { JuggPathManager(it).juggRootDir }

        var anySigningStripped = false
        val relocatedPrimary = ProjectInfoRelocator.relocate(
            projectInfo = primaryProjectInfo,
            sourceProjectDir = sourceProjectDir,
            targetProjectDir = if (useLogicalRoot) logicalProjectRoot else sourceProjectDir,
            sourceJuggRootDir = sourcePathManager.juggRootDir,
            targetJuggRootDir = if (useLogicalRoot) logicalJuggRoot else sourcePathManager.juggRootDir,
            relocateProjectDeps = true,
            sanitizeCredentials = true,
            additionalSourceProjectDirs = sourceRootAliases,
            additionalSourceJuggRootDirs = sourceJuggAliases,
            buildPathOverride = { module ->
                val spec = moduleBuildSpecs[module.name]
                if (spec != null) {
                    ModuleBuildPathInfo(
                        projectRootDir = logicalClasspathRoot,
                        moduleRootDir = if (spec.moduleRelativePath.isEmpty()) logicalClasspathRoot else File(logicalClasspathRoot, spec.moduleRelativePath),
                        buildVariant = spec.buildVariant,
                        customClasspath = module.buildPathInfo.customClasspath,
                        customSyncFilePath = module.buildPathInfo.customSyncFilePath,
                        buildDirRelativePath = spec.buildDirRelativePath,
                    )
                } else {
                    module.buildPathInfo.copy(
                        projectRootDir = relocateAnyAlias(module.buildPathInfo.projectRootDir, listOf(sourceProjectDir) + sourceRootAliases, logicalProjectRoot),
                        moduleRootDir = relocateAnyAlias(module.buildPathInfo.moduleRootDir, listOf(sourceProjectDir) + sourceRootAliases, logicalProjectRoot),
                    )
                }
            },
        )
        anySigningStripped = anySigningStripped || relocatedPrimary.signingCredentialsStripped
        val primaryInfoDst = File(bundleDir, "project_infos/gradle_project_infos.json")
        ProjectInfoSerializer(primaryInfoDst, logger).save(relocatedPrimary.projectInfo)
        copyStats.recordWrittenFile(primaryInfoDst)
        metadataChecksums["project_infos/gradle_project_infos.json"] = sha256File(primaryInfoDst)

        val includedSnapshotNames = mutableListOf<String>()
        for ((fileName, info) in includedSnapshots) {
            val relocatedInc = ProjectInfoRelocator.relocate(
                projectInfo = info,
                sourceProjectDir = sourceProjectDir,
                targetProjectDir = if (useLogicalRoot) logicalProjectRoot else sourceProjectDir,
                sourceJuggRootDir = sourcePathManager.juggRootDir,
                targetJuggRootDir = if (useLogicalRoot) logicalJuggRoot else sourcePathManager.juggRootDir,
                relocateProjectDeps = true,
                sanitizeCredentials = true,
                additionalSourceProjectDirs = sourceRootAliases,
                additionalSourceJuggRootDirs = sourceJuggAliases,
                buildPathOverride = { module ->
                    val spec = moduleBuildSpecs[module.name]
                    if (spec != null) {
                        ModuleBuildPathInfo(
                            projectRootDir = logicalClasspathRoot,
                            moduleRootDir = if (spec.moduleRelativePath.isEmpty()) logicalClasspathRoot else File(logicalClasspathRoot, spec.moduleRelativePath),
                            buildVariant = spec.buildVariant,
                            customClasspath = module.buildPathInfo.customClasspath,
                            customSyncFilePath = module.buildPathInfo.customSyncFilePath,
                            buildDirRelativePath = spec.buildDirRelativePath,
                        )
                    } else {
                        module.buildPathInfo.copy(
                            projectRootDir = relocateAnyAlias(module.buildPathInfo.projectRootDir, listOf(sourceProjectDir) + sourceRootAliases, logicalProjectRoot),
                            moduleRootDir = relocateAnyAlias(module.buildPathInfo.moduleRootDir, listOf(sourceProjectDir) + sourceRootAliases, logicalProjectRoot),
                        )
                    }
                },
            )
            anySigningStripped = anySigningStripped || relocatedInc.signingCredentialsStripped
            val relName = "project_infos/$fileName"
            val dstFile = File(bundleDir, relName)
            ProjectInfoSerializer(dstFile, logger).save(relocatedInc.projectInfo)
            copyStats.recordWrittenFile(dstFile)
            metadataChecksums[relName] = sha256File(dstFile)
            includedSnapshotNames += fileName
        }

        // 6. Save deploy history with submodule roots stored relative to source project root when inside it.
        val normalizedSubmoduleCommits = linkedMapOf<String, String>()
        deployHistoryData.subModulesFullCompileGitCommitHash?.forEach { (subRoot, commit) ->
            if (commit != null) {
                val subDir = File(subRoot)
                val key = safeRelativePath(sourceProjectDir, subDir)
                    ?: return ExportBundleResult.failure("incompatible", "Cannot relocate an external Git root.")
                normalizedSubmoduleCommits[key] = commit
            }
        }
        val historyForBundle = deployHistoryData.copy(
            subModulesFullCompileGitCommitHash = normalizedSubmoduleCommits,
        )
        val historyDst = File(bundleDir, "deploy_history.json")
        writeTextAtomically(historyDst, gson.toJson(historyForBundle))
        copyStats.recordWrittenFile(historyDst)
        metadataChecksums["deploy_history.json"] = sha256File(historyDst)

        val fullBuildDst = File(bundleDir, "full_build_info.json")
        writeTextAtomically(fullBuildDst, gson.toJson(fullBuildInfo))
        copyStats.recordWrittenFile(fullBuildDst)
        metadataChecksums["full_build_info.json"] = sha256File(fullBuildDst)

        // Hash stashed build_files/ for baselineStateKey and integrity checks; classpath/ uses lightweight
        // file-count + total-byte verification in v2 bundles to avoid reading tens of thousands of .class files.
        checkNotCanceled(progress)
        val exportedBuildFilesDir = File(bundleDir, "build_files")
        if (exportedBuildFilesDir.isDirectory) {
            collectBuildFilesChecksums(exportedBuildFilesDir, bundleDir, metadataChecksums, progress)
        }

        // 7. Re-verify source markers AFTER copying to detect concurrent external Gradle or Git mutation.
        val postCopyWatchlist = captureSourceConsistencyMarkers(sourcePathManager, compileContextInfo)
        if (preCopyWatchlist != postCopyWatchlist || observedHead != gitManager.getLastCommitHash() ||
            observedBranch != gitManager.getCurrentBranchName() || currentSettingsRevisions != readCurrentSettingsRevisions()
        ) {
            bundleDir.deleteRecursively()
            return ExportBundleResult.failure(
                "sourceBusy",
                "Source project build artifacts changed during export (likely an external Gradle build).",
            )
        }

        val appModule = selectPrimaryModule(allSourceModules, fullBuildInfo.buildTarget)
        val appModuleName = appModule?.name.orEmpty()
        val buildVariant = appModule?.buildVariant.orEmpty()
        val contentFingerprint = computeContentFingerprint(
            fullBuildInfo = fullBuildInfo,
            deployHistoryData = historyForBundle,
            forcedRecompilePaths = forcedRecompileRelativePaths,
            metadataChecksums = metadataChecksums,
            copyStats = copyStats,
            settingsRevisions = currentSettingsRevisions,
        )
        val baselineStateKey = computeBaselineStateKey(
            compileCommand = fullBuildInfo.compileCommand,
            buildTarget = fullBuildInfo.buildTarget.name,
            fullBuildCreatedAt = fullBuildInfo.createdAt,
            fullCompileGitCommitHash = deployHistoryData.fullCompileGitCommitHash,
            buildFileChecksums = extractBuildFileChecksums(metadataChecksums),
            settingsRevisions = currentSettingsRevisions,
        )
        val quickStateKey = computeQuickStateKey(
            baselineStateKey = baselineStateKey,
            deployHistoryData = deployHistoryData,
            forcedRecompilePaths = forcedRecompileRelativePaths,
        )

        val manifest = CacheBundleManifest(
            formatVersion = BUNDLE_FORMAT_VERSION,
            projectInfoModelVersion = CURRENT_PROJECT_INFO_MODEL_VERSION,
            gitCommonDir = gitCommonDir,
            branchName = branchName,
            headCommit = headCommit,
            fullBuildCommit = deployHistoryData.fullCompileGitCommitHash,
            submoduleFullBuildCommits = normalizedSubmoduleCommits,
            appModuleName = appModuleName,
            buildVariant = buildVariant,
            buildTarget = fullBuildInfo.buildTarget.name,
            compileCommand = fullBuildInfo.compileCommand.orEmpty(),
            fullBuildCreatedAt = fullBuildInfo.createdAt,
            settingsRevisions = currentSettingsRevisions,
            apkMappings = apkMappings,
            moduleBuildSpecs = moduleBuildSpecs,
            deployedEntries = deployedBundleEntries,
            includedBuildSnapshotNames = includedSnapshotNames,
            hasLibrariesBackup = hasLibrariesBackup,
            hasNativeStrip = hasNativeStrip,
            forcedRecompilePaths = forcedRecompileRelativePaths.sorted(),
            signingCredentialsStripped = anySigningStripped,
            contentFingerprint = contentFingerprint,
            fileCount = copyStats.fileCount,
            logicalSizeBytes = copyStats.totalBytes,
            metadataChecksums = metadataChecksums,
            quickStateKey = quickStateKey,
            baselineStateKey = baselineStateKey,
            classpathFileCount = classpathFileCount,
            classpathTotalBytes = classpathTotalBytes,
        )
        val manifestFile = File(bundleDir, "manifest.json")
        writeTextAtomically(manifestFile, gson.toJson(manifest))
        val metadataCostMs = System.currentTimeMillis() - metadataStartMs
        val totalCostMs = System.currentTimeMillis() - exportStartMs
        logger.debug("exportFromLockedSource completed in ${totalCostMs}ms " +
                "(prep=${prepCostMs}ms, apks=${apkCostMs}ms, modules=${modulesCostMs}ms, " +
                "metadata=${metadataCostMs}ms, files=${copyStats.fileCount}, " +
                "classpathFiles=$classpathFileCount, bytes=${copyStats.totalBytes})")
        return ExportBundleResult.success(manifest)
    }

    private fun prepareTargetReadyDirectory(
        bundleDir: File,
        manifest: CacheBundleManifest,
        targetPathManager: JuggPathManager,
        targetProjectDir: File,
        readyDir: File,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
    ): ImportBundleResult {
        checkNotCanceled(progress)
        readyDir.mkdirs()
        val targetGitManager = GitManager.createGitManagerAndTrySearchParent(targetProjectDir) as? GitManager
        if (targetGitManager == null || !targetGitManager.hasInitGit) {
            return ImportBundleResult.failure("incompatible", "Target project is not inside a valid Git repository.")
        }
        val targetBranch = targetGitManager.getCurrentBranchName()
        val targetHead = targetGitManager.getLastCommitHash()
            ?: return ImportBundleResult.failure("incompatible", "Target Git repository has no resolvable HEAD commit.")
        if (!targetGitManager.isCommitResolvable(manifest.fullBuildCommit)) {
            return ImportBundleResult.failure(
                "incompatible",
                "Cache base commit ${manifest.fullBuildCommit.take(8)} is not resolvable in target Git repository.",
            )
        }

        // Load bundle project infos & deploy history.
        val logicalProjectRoot = File(LOGICAL_PROJECT_ROOT)
        val logicalJuggRoot = File(LOGICAL_JUGG_ROOT)
        val targetClasspathRoot = targetPathManager.localClasspathStoragePathManager.classpathDir

        val bundlePrimaryInfo = ProjectInfoSerializer(File(bundleDir, "project_infos/gradle_project_infos.json"), logger)
            .loadPreservingFile(isSkipVersionCheck = false)
            ?: return ImportBundleResult.failure("sourceInvalid", "Bundle gradle_project_infos.json could not be loaded.")

        val relocatedPrimary = ProjectInfoRelocator.relocate(
            projectInfo = bundlePrimaryInfo,
            sourceProjectDir = logicalProjectRoot,
            targetProjectDir = targetProjectDir,
            sourceJuggRootDir = logicalJuggRoot,
            targetJuggRootDir = targetPathManager.juggRootDir,
            relocateProjectDeps = true,
            sanitizeCredentials = false,
            buildPathOverride = { module ->
                val spec = manifest.moduleBuildSpecs[module.name]
                if (spec != null) {
                    ModuleBuildPathInfo(
                        projectRootDir = targetClasspathRoot,
                        moduleRootDir = if (spec.moduleRelativePath.isEmpty()) targetClasspathRoot else File(targetClasspathRoot, spec.moduleRelativePath),
                        buildVariant = spec.buildVariant,
                        customClasspath = module.buildPathInfo.customClasspath,
                        customSyncFilePath = module.buildPathInfo.customSyncFilePath,
                        buildDirRelativePath = spec.buildDirRelativePath,
                    )
                } else {
                    module.buildPathInfo.copy(
                        projectRootDir = ProjectInfoRelocator.run { module.buildPathInfo.projectRootDir.relocateBaseDir(logicalProjectRoot, targetProjectDir) },
                        moduleRootDir = ProjectInfoRelocator.run { module.buildPathInfo.moduleRootDir.relocateBaseDir(logicalProjectRoot, targetProjectDir) },
                    )
                }
            },
        )
        val allRelocatedModules = linkedMapOf<String, ModuleInfo>().apply {
            putAll(relocatedPrimary.projectInfo.modules)
        }
        val relocatedIncludedInfos = mutableListOf<Pair<String, JuggProjectInfo>>()
        for (fileName in manifest.includedBuildSnapshotNames) {
            val incFile = File(bundleDir, "project_infos/$fileName")
            val incInfo = ProjectInfoSerializer(incFile, logger).loadPreservingFile(isSkipVersionCheck = false)
                ?: return ImportBundleResult.failure("sourceInvalid", "Bundle included-build snapshot $fileName is unreadable.")
            val relocatedInc = ProjectInfoRelocator.relocate(
                projectInfo = incInfo,
                sourceProjectDir = logicalProjectRoot,
                targetProjectDir = targetProjectDir,
                sourceJuggRootDir = logicalJuggRoot,
                targetJuggRootDir = targetPathManager.juggRootDir,
                relocateProjectDeps = true,
                sanitizeCredentials = false,
                buildPathOverride = { module ->
                    val spec = manifest.moduleBuildSpecs[module.name]
                    if (spec != null) {
                        ModuleBuildPathInfo(
                            projectRootDir = targetClasspathRoot,
                            moduleRootDir = if (spec.moduleRelativePath.isEmpty()) targetClasspathRoot else File(targetClasspathRoot, spec.moduleRelativePath),
                            buildVariant = spec.buildVariant,
                            customClasspath = module.buildPathInfo.customClasspath,
                            customSyncFilePath = module.buildPathInfo.customSyncFilePath,
                            buildDirRelativePath = spec.buildDirRelativePath,
                        )
                    } else {
                        module.buildPathInfo.copy(
                            projectRootDir = ProjectInfoRelocator.run { module.buildPathInfo.projectRootDir.relocateBaseDir(logicalProjectRoot, targetProjectDir) },
                            moduleRootDir = ProjectInfoRelocator.run { module.buildPathInfo.moduleRootDir.relocateBaseDir(logicalProjectRoot, targetProjectDir) },
                        )
                    }
                },
            )
            relocatedIncludedInfos += fileName to relocatedInc.projectInfo
            relocatedInc.projectInfo.modules.forEach { (k, v) -> allRelocatedModules.putIfAbsent(k, v) }
        }

        // Verify modeled modules exist in target project.
        val missingModuleRoots = allRelocatedModules.values
            .filter { it.moduleRootDir.isSameOrChild(targetProjectDir) && !it.moduleRootDir.isDirectory }
            .map { it.name }
        if (missingModuleRoots.isNotEmpty()) {
            return ImportBundleResult.failure(
                "incompatible",
                "Target project is missing modeled module director(ies): ${missingModuleRoots.take(5).joinToString(", ")}",
            )
        }

        // Verify external dependencies exist on this machine (after relocation).
        val mergedForDepCheck = JuggProjectInfo(allRelocatedModules, relocatedPrimary.projectInfo.agpR8Classpath)
        if (mergedForDepCheck.hasMissingDependencies("cache-import", logger)) {
            return ImportBundleResult.failure(
                "incompatible",
                "Some required library dependencies referenced by the cache do not exist in the local environment.",
            )
        }

        val bundleHistory = gson.fromJson(File(bundleDir, "deploy_history.json").readText(Charsets.UTF_8), DeployHistoryData::class.java)
            ?: return ImportBundleResult.failure("sourceInvalid", "Bundle deploy_history.json is unreadable.")

        // Run this at the commit boundary, after potentially long copies and under the target lock.
        val verifyInputs = {
            if (targetGitManager.getLastCommitHash() != targetHead || targetGitManager.getCurrentBranchName() != targetBranch) {
                "Git HEAD or branch changed during cache preparation."
            } else {
                checkResidualOrDeletedInputs(
                    targetProjectDir, targetGitManager, targetHead, manifest, bundleHistory, allRelocatedModules,
                )
            }
        }

        // Stage files into readyDir.
        val readyProjectInfosDir = File(readyDir, "project_infos.db")
        val readyCompileContextDir = File(readyDir, "compile_context.db")
        val readyDeployHistoryDir = File(readyDir, "deploy_history.db")
        val readyClasspathDir = File(readyDir, "classpath")
        val readyApkDir = File(readyClasspathDir, "apk")
        val readyClasspathRootDir = File(readyClasspathDir, "root")
        readyProjectInfosDir.mkdirs()
        readyCompileContextDir.mkdirs()
        readyDeployHistoryDir.mkdirs()
        readyApkDir.mkdirs()
        readyClasspathRootDir.mkdirs()

        // 1. Write relocated project infos and included-build manifest.
        ProjectInfoSerializer(File(readyProjectInfosDir, "gradle_project_infos.json"), logger)
            .save(relocatedPrimary.projectInfo)
        if (relocatedIncludedInfos.isNotEmpty()) {
            val includeLines = mutableListOf<String>()
            for ((fileName, incInfo) in relocatedIncludedInfos) {
                ProjectInfoSerializer(File(readyProjectInfosDir, fileName), logger).save(incInfo)
                includeLines += File(targetPathManager.projectInfosDir, fileName).absolutePath
            }
            writeTextAtomically(File(readyProjectInfosDir, "gradle_include_builds.txt"), includeLines.joinToString("\n"))
        }
        writeTextAtomically(File(readyProjectInfosDir, "history_project_dir.txt"), targetProjectDir.path)

        // 2. Copy APKs and rebuild target ApkInfos.
        val copyStats = CopyStats()
        val apkInfosByIndex = linkedMapOf<Int, MutableList<Pair<Int, ApkFileUnit>>>()
        val apkMetaByIndex = linkedMapOf<Int, ApkBundleEntry>()
        val targetApkPathByLogicalKey = linkedMapOf<Pair<Int, Int>, String>()

        for (entry in manifest.apkMappings) {
            val srcApk = File(bundleDir, entry.storedRelativePath)
            if (!srcApk.isFile) {
                return ImportBundleResult.failure("sourceInvalid", "Bundle is missing APK: ${entry.storedRelativePath}")
            }
            val relInsideApkDir = "${entry.apkLogicalIndex}_${entry.apkUnitIndex}/${entry.fileName}"
            val stagedApk = File(readyApkDir, relInsideApkDir)
            copySingleFileIndependent(srcApk, stagedApk, copyStats, computeHash = false)
            val finalTargetApk = File(targetPathManager.localClasspathStoragePathManager.apkDir, relInsideApkDir)
            targetApkPathByLogicalKey[entry.apkLogicalIndex to entry.apkUnitIndex] = finalTargetApk.path
            apkMetaByIndex.putIfAbsent(entry.apkLogicalIndex, entry)
            apkInfosByIndex.getOrPut(entry.apkLogicalIndex) { mutableListOf() }.add(
                entry.apkUnitIndex to ApkFileUnit(entry.applicationId, entry.moduleName, entry.debuggable, finalTargetApk),
            )
        }
        val targetApkInfos = apkInfosByIndex.entries.sortedBy { it.key }.map { (idx, units) ->
            val meta = apkMetaByIndex.getValue(idx)
            ApkInfo(
                files = units.sortedBy { it.first }.map { it.second },
                applicationId = meta.applicationId,
                instrumentationTargetPackage = meta.instrumentationTargetPackage,
                instrumentationRunner = meta.instrumentationRunner,
            )
        }

        // 3. Copy classpath/root, optional libraries, and optional native_strip.
        checkNotCanceled(progress)
        progress.update("Restoring module build outputs...", 0.72)
        val bundleClasspathRoot = File(bundleDir, "classpath/root")
        if (bundleClasspathRoot.isDirectory) {
            copyTreeIndependent(bundleClasspathRoot, readyClasspathRootDir, copyStats, progress)
        }
        if (manifest.hasLibrariesBackup) {
            val srcLibs = File(bundleDir, "classpath/libraries")
            if (srcLibs.isDirectory) {
                copyTreeIndependent(srcLibs, File(readyClasspathDir, "libraries"), copyStats, progress)
            }
        }
        if (manifest.hasNativeStrip) {
            val srcStrip = File(bundleDir, "classpath/native_strip")
            if (srcStrip.isDirectory) {
                copyTreeIndependent(srcStrip, File(readyClasspathDir, "native_strip"), copyStats, progress)
            }
        }

        // 4. Rebuild target ModuleBuildPathInfos and CompileContextDb (WITHOUT complete_flag yet).
        val targetModuleBuildPaths = manifest.moduleBuildSpecs.mapValues { (_, spec) ->
            ModuleBuildPathInfo(
                projectRootDir = targetClasspathRoot,
                moduleRootDir = if (spec.moduleRelativePath.isEmpty()) targetClasspathRoot else File(targetClasspathRoot, spec.moduleRelativePath),
                buildVariant = spec.buildVariant,
                buildDirRelativePath = spec.buildDirRelativePath,
            )
        }
        val fullBuildInfo = FullBuildInfo(
            compileCommand = manifest.compileCommand.ifEmpty { null },
            buildTarget = runCatching { BuildTarget.valueOf(manifest.buildTarget) }.getOrDefault(BuildTarget.APP),
            createdAt = manifest.fullBuildCreatedAt,
        )
        val readyCompileContextDb = CompileContextDb(
            juggRootDir = targetPathManager.juggRootDir,
            dbDir = readyCompileContextDir,
            logger = logger,
        )
        readyCompileContextDb.writeCompileContextMetadataWithoutCompleteFlag(
            fullBuildInfo = fullBuildInfo,
            apkInfos = targetApkInfos,
            moduleBuildPathInfos = targetModuleBuildPaths,
        )

        // 5. Rebuild deployed/ artifacts mapped to target APK path keys.
        for (entry in manifest.deployedEntries) {
            val srcFile = File(bundleDir, entry.storedRelativePath)
            if (!srcFile.isFile) {
                return ImportBundleResult.failure("sourceInvalid", "Bundle is missing deployed artifact: ${entry.storedRelativePath}")
            }
            val type = runCatching { CompileOutput.Type.valueOf(entry.type) }.getOrNull()
                ?: return ImportBundleResult.failure("sourceInvalid", "Unknown deployed artifact type: ${entry.type}")
            val targetApkPath = if (entry.apkLogicalIndex != null && entry.apkUnitIndex != null) {
                targetApkPathByLogicalKey[entry.apkLogicalIndex to entry.apkUnitIndex]
                    ?: return ImportBundleResult.failure("sourceInvalid", "Deployed artifact references missing logical APK.")
            } else {
                null
            }
            val storageDir = readyCompileContextDb.resolveDeployedStorageDir(targetApkPath, type, targetApkInfos)
            val dstFile = File(storageDir, entry.relativePath)
            copySingleFileIndependent(srcFile, dstFile, copyStats, computeHash = false)
        }

        // 6. Rebuild deploy_history.db (remapping submodule git roots, copying build_files, writing forced_recompile_paths).
        val remappedSubmoduleCommits = linkedMapOf<String, String?>()
        manifest.submoduleFullBuildCommits.forEach { (key, commit) ->
            val resolvedDir = if (File(key).isAbsolute) File(key) else File(targetProjectDir, key)
            remappedSubmoduleCommits[resolvedDir.absoluteFile.normalize().path] = commit
        }
        val targetDeployHistory = bundleHistory.copy(
            subModulesFullCompileGitCommitHash = remappedSubmoduleCommits,
            gitBranch = targetBranch,
        )
        writeTextAtomically(File(readyDeployHistoryDir, "deploy_history.json"), gson.toJson(targetDeployHistory))
        val bundleBuildFiles = File(bundleDir, "build_files")
        if (bundleBuildFiles.isDirectory) {
            copyTreeIndependent(bundleBuildFiles, File(readyDeployHistoryDir, "build_files"), copyStats, progress)
        }
        if (manifest.forcedRecompilePaths.isNotEmpty()) {
            val readyHistoryDb = DeployHistoryDb(
                projectDir = targetProjectDir,
                dbDir = readyDeployHistoryDir,
                fileChangesHandler = FileChangesHandler(targetProjectDir, targetPathManager.juggRootDir, logger),
                logger = logger,
            )
            readyHistoryDb.setForcedRecompilePaths(manifest.forcedRecompilePaths)
        }

        return ImportBundleResult.success(
            outcome = "copied",
            signingCredentialsStripped = manifest.signingCredentialsStripped,
        ).copy(verifyInputs = verifyInputs)
    }

    private fun commitPreparedToTarget(
        targetHost: ICompileCacheHostBridge,
        manifest: CacheBundleManifest,
        readyDir: File,
        backupDir: File,
        requireTargetEmpty: Boolean,
        verifyBeforeCommit: (() -> String?)?,
        postReloadValidator: (() -> Boolean)?,
        currentSettingsRevisions: SettingsRevisions,
        signingCredentialsStripped: Boolean,
    ): ImportBundleResult {
        val targetPathManager = targetHost.pathManager
        if (requireTargetEmpty) {
            val readiness = inspectTargetReadiness(targetHost)
            if (readiness.state == TargetReadiness.READY) {
                return ImportBundleResult.success(outcome = "targetReady", signingCredentialsStripped = false)
            }
            if (readiness.state == TargetReadiness.CONFLICT) {
                return ImportBundleResult.failure("targetConflict", readiness.detail ?: "Target has conflicting local Jugg state.")
            }
        }
        verifyBeforeCommit?.invoke()?.let { abortReason ->
            return ImportBundleResult.failure("incompatible", abortReason)
        }

        val hadExistingBaseline = targetHost.deployHistoryManager.hasBeenFullCompiled
        val pending = targetHost.deployFileManager.getCompiledSinceLastDeployPaths().map { path ->
            safeRelativePath(targetPathManager.projectDir, File(path))
                ?: return ImportBundleResult.failure("targetConflict", "Cannot preserve pending inputs outside the project.")
        }
        val preservedPending = (targetHost.deployHistoryManager.getForcedRecompilePaths() + pending).toList()
        val ideInfo = targetPathManager.ideProjectInfoFile
        if (ideInfo.isFile) {
            ideInfo.copyTo(File(readyDir, "project_infos.db/${ideInfo.name}"), overwrite = true)
        }
        backupDir.parentFile?.let { currentWorkDir ->
            cleanStaleImportWorkDirs(targetPathManager, currentWorkDir, logger)
        }
        check(backupDir.mkdirs()) { "Cannot create cache rollback directory" }
        var reloadStarted = false
        try {
            // Move compile_context.db (and its complete_flag) out FIRST so an interrupted import
            // can never leave a torn cache marked complete.
            for (target in transactionPaths(targetPathManager)) {
                if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    check(!Files.isSymbolicLink(target.toPath())) { "Unexpected link in active cache: $target" }
                    moveReplacing(target, File(backupDir, target.name))
                } else {
                    Files.createFile(File(backupDir, ".absent-${target.name}").toPath())
                }
            }

            // Move ready directories into place.
            moveReplacing(File(readyDir, "compile_context.db"), targetPathManager.compileContextDbDir)
            moveReplacing(File(readyDir, "deploy_history.db"), targetPathManager.deployHistoryDbDir)
            moveReplacing(File(readyDir, "project_infos.db"), targetPathManager.projectInfosDir)
            moveReplacing(File(readyDir, "classpath"), targetPathManager.localClasspathStoragePathManager.rootDir)
            // Write complete_flag LAST.
            CompileContextDb(
                juggRootDir = targetPathManager.juggRootDir,
                dbDir = targetPathManager.compileContextDbDir,
                logger = logger,
            ).writeCompleteFlag()

            // Invalidate in-memory static/instance caches before Host reload.
            targetHost.deployHistoryManager.invalidateCache()
            DeployHistoryData.invalidateCache(File(targetPathManager.deployHistoryDbDir, "deploy_history.json"))

            // Reload Host runtime state (model, compile context, compiler, APKs, file monitor/changes).
            reloadStarted = true
            val reloaded = targetHost.reloadAfterCacheImport(manifest.forcedRecompilePaths.toSet())
            if (!reloaded) {
                throw IllegalStateException("Host failed to reload imported compilation cache.")
            }

            // Optional post-reload validation (used by automatic pre-fallback recovery).
            if (postReloadValidator != null && !postReloadValidator.invoke()) {
                throw PostReloadRejectedException("Restored snapshot did not resolve the fallback condition.")
            }

            // Synchronize settings_applied.json so JuggSettingsProjectEffects won't wipe the freshly imported baseline.
            writeAppliedSettingsRevisions(targetPathManager, currentSettingsRevisions)
        } catch (e: Throwable) {
            logger.warn("Cache import failed, rolling back target state", e)
            try {
                restoreBackupDirectories(targetPathManager, backupDir, preservedPending)
                if (reloadStarted) {
                    targetHost.deployHistoryManager.invalidateCache()
                    if (!hadExistingBaseline ||
                        !targetHost.reloadAfterCacheImport(targetHost.deployHistoryManager.getForcedRecompilePaths())
                    ) {
                        targetHost.clearRuntimeStateAfterCacheRollback()
                    }
                }
            } catch (rollbackError: Throwable) {
                e.addSuppressed(rollbackError)
                throw CacheRollbackException(e)
            }
            if (e !is Exception || e is java.util.concurrent.CancellationException) throw e
            val reason = if (e is PostReloadRejectedException) "incompatible" else "copyFailed"
            return ImportBundleResult.failure(reason, e.message ?: "Failed to import compilation cache.")
        }
        return ImportBundleResult.success(outcome = "copied", signingCredentialsStripped = signingCredentialsStripped)
    }

    private fun checkResidualOrDeletedInputs(
        targetProjectDir: File,
        targetGitManager: GitManager,
        targetHead: String,
        manifest: CacheBundleManifest,
        bundleHistory: DeployHistoryData,
        allRelocatedModules: Map<String, ModuleInfo>,
    ): String? {
        val isAppOnlyTarget = manifest.buildTarget == BuildTarget.APP.name
        val activeModules = allRelocatedModules.values.filter { module ->
            !isAppOnlyTarget || (!module.isAndroidTestModule && !module.name.endsWith(".androidTest"))
        }
        val activeModuleRoots = activeModules.map { it.moduleRootDir.absoluteFile.normalize() }
        val excludedBuildDirs = (activeModules.flatMap { m ->
            val localBuildDir = m.buildPathInfo.copy(
                projectRootDir = m.projectRootDir,
                moduleRootDir = m.moduleRootDir,
            ).buildDir
            listOf(localBuildDir, File(m.moduleRootDir, "build"))
        } + listOf(
            File(targetProjectDir, "build"),
            JuggPathManager(targetProjectDir).stableGradleDir,
        )).map { it.absoluteFile.normalize() }.distinctBy { it.path }
        val compilableDirs = activeModules.flatMap { m ->
            val filteredSources = if (isAppOnlyTarget) {
                m.sourceDirs.filterNot { isAndroidTestPath(it, targetProjectDir) }
            } else {
                m.sourceDirs
            }
            val filteredResources = if (isAppOnlyTarget) {
                m.resourceDirs.filterNot { isAndroidTestPath(it, targetProjectDir) }
            } else {
                m.resourceDirs
            }
            val filteredAssets = if (isAppOnlyTarget) {
                m.assetsDirs.filterNot { isAndroidTestPath(it, targetProjectDir) }
            } else {
                m.assetsDirs
            }
            filteredSources + filteredResources + filteredAssets +
                m.composeResourceInfo?.resourceDirectories.orEmpty().map { it.directory } +
                m.externalBuildInfos.flatMap { it.inputDirs.map { d -> d.directory } }
        }
        val manifestFiles = activeModules.mapNotNull { it.manifestFile }
        val abiFolders = setOf("armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64")

        fun isBuildConfigInput(file: File): Boolean {
            val name = file.name.lowercase()
            if (name.endsWith(".gradle") || name.endsWith(".gradle.kts") ||
                name.endsWith(".aidl") || name.endsWith(".jar") || name.endsWith(".aar") ||
                name.endsWith(".versions.toml") || name == "gradle.properties" || name == "local.properties"
            ) {
                return true
            }
            val rel = runCatching { file.relativeTo(targetProjectDir).invariantSeparatorsPath }.getOrNull() ?: return false
            return (rel.startsWith("buildSrc/") || rel.startsWith("gradle/")) &&
                file.extension.lowercase() in setOf("kt", "java", "gradle", "kts", "toml", "properties")
        }

        fun isNativeLibInput(file: File): Boolean {
            return file.extension.lowercase() == "so" && file.parentFile?.name in abiFolders
        }

        fun isCompilableProjectInput(file: File): Boolean {
            if (excludedBuildDirs.any { file.isSameOrChild(it) }) return false
            if (isAppOnlyTarget && isAndroidTestPath(file, targetProjectDir)) return false
            if (manifestFiles.any { file.isSameOrChild(it) }) return true
            if (file.name == "AndroidManifest.xml" && activeModuleRoots.any { file.isSameOrChild(it) }) return true
            if (compilableDirs.any { file.isSameOrChild(it) }) return true
            if (isNativeLibInput(file)) return true
            return isBuildConfigInput(file)
        }

        // 1. Any file incrementally modified/deployed in source (or compiled-undeployed) that does NOT exist in target
        //    would leave residual classes/resources in the copied classpath or deployed DEX/arsc.
        val sourceTouchedRelPaths = (bundleHistory.changedFiles?.keys.orEmpty() + manifest.forcedRecompilePaths).distinct()
        val missingSourceTouched = mutableListOf<String>()
        for (relPath in sourceTouchedRelPaths) {
            val targetFile = File(targetProjectDir, relPath).absoluteFile.normalize()
            if (!targetFile.exists() && isCompilableProjectInput(targetFile)) {
                missingSourceTouched += relPath
            }
        }
        if (missingSourceTouched.isNotEmpty()) {
            return "Source cache contains incremental classes/resources absent in target: ${missingSourceTouched.take(5).joinToString(", ")}"
        }

        // 2. Any compilable file deleted or renamed away between fullBuildCommit and target working tree.
        val deletedInTarget = try {
            val deleted = targetGitManager.getDeletedOrRenamedOldPaths(manifest.fullBuildCommit, targetHead).toMutableList()
            for ((relative, base) in manifest.submoduleFullBuildCommits) {
                val root = File(targetProjectDir, relative)
                val submodule = GitManager(root)
                val head = submodule.getLastCommitHash() ?: return "Cannot resolve nested Git history."
                deleted += submodule.getDeletedOrRenamedOldPaths(base, head)
            }
            deleted
        } catch (e: Exception) {
            logger.debug("Cannot verify deleted cache inputs", e)
            return "Cannot verify deleted or renamed cache inputs."
        }
        val incompatibleDeletions = deletedInTarget.filter { deletedFile ->
            !deletedFile.exists() && isCompilableProjectInput(deletedFile)
        }
        if (incompatibleDeletions.isNotEmpty()) {
            val samples = incompatibleDeletions.take(5).map { it.relativeToOrSelf(targetProjectDir).path }
            return "Target deleted or renamed inputs present in baseline commit: ${samples.joinToString(", ")}"
        }
        return null
    }

    private fun resolveSourceForcedRecompilePaths(
        sourceProjectDir: File,
        sourceHistoryDb: DeployHistoryDb,
        liveState: LiveCacheSourceState?,
    ): ForcedPathsResolution {
        val result = sourceHistoryDb.getForcedRecompilePaths().toMutableSet()
        val compiled = liveState?.compiledSinceLastDeployPaths.orEmpty()
        // The first-round diagnostic log cannot identify later rounds or ambiguous source sets.
        // Do not inspect stagingDir on disk directly: successful deploys commit pending logs and clear
        // in-memory stagingFiles without deleting historical files under stagingDir.
        val pending = sourceHistoryDb.findPendingIncrementalCompileLogFiles()
        val inherited = pending.isNotEmpty() && (liveState?.ownsPendingCompileLog != true || pending.size != 1)
        val untrackedOutputs = compiled.isEmpty() && (
            pending.any { it.length() > 0 } ||
                liveState?.hasPendingStagingOutputs == true
            )
        if (inherited || untrackedOutputs) {
            return ForcedPathsResolution.failure("Uncommitted incremental outputs have no complete live input record. Finish deployment first.")
        }
        result += liveState?.forcedRecompileRelativePaths.orEmpty()
        for (path in compiled) {
            result += safeRelativePath(sourceProjectDir, File(path))
                ?: return ForcedPathsResolution.failure("Compiled input is outside the project root.")
        }
        return ForcedPathsResolution.success(result)
    }

    private fun inspectTargetReadiness(targetHost: ICompileCacheHostBridge): TargetReadinessReport {
        val pathManager = targetHost.pathManager
        val compileContextDb = CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger)
        if (compileContextDb.isLastFullCompileFailed) {
            // A failed Gradle full build leaves no usable baseline; let explicit cache copy replace it transactionally.
            return TargetReadinessReport(TargetReadiness.EMPTY, null)
        }
        val historyDb = DeployHistoryDb(
            pathManager.projectDir,
            pathManager.deployHistoryDbDir,
            FileChangesHandler(pathManager.projectDir, pathManager.juggRootDir, logger),
            logger,
        )
        val hasCompleteFlag = compileContextDb.hasBeenFullCompiled
        val hasHistoryFile = File(pathManager.deployHistoryDbDir, "deploy_history.json").isFile
        if (!hasCompleteFlag && !hasHistoryFile) {
            return TargetReadinessReport(TargetReadiness.EMPTY, null)
        }
        val contextInfo = compileContextDb.readCompileContextReadOnly()
        val historyData = historyDb.readDeployHistoryDataReadOnly()
        val primaryModel = ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).loadPreservingFile()
        if (hasCompleteFlag && contextInfo != null && historyData?.hasValidGitHistory == true && primaryModel != null) {
            val currentRev = readCurrentSettingsRevisions()
            val appliedRev = readAppliedSettingsRevisions(pathManager)
            val currentTarget = targetHost.currentCompileTarget()
            val fullBuildInfo = compileContextDb.getFullBuildInfoFromDb()
            val targetIdentityMatches = currentTarget == null ||
                (fullBuildInfo != null &&
                    fullBuildInfo.buildTarget == currentTarget.first &&
                    fullBuildInfo.compileCommand == currentTarget.second)
            if (isSettingsRevisionCompatible(appliedRev, currentRev) && targetIdentityMatches) {
                return TargetReadinessReport(TargetReadiness.READY, null)
            }
        }
        // Incomplete, settings-invalidated, or mismatched-target derived cache can be safely replaced
        // inside importBundleIntoTarget's atomic transaction with full rollback protection.
        return TargetReadinessReport(TargetReadiness.EMPTY, null)
    }

    private fun isAndroidTestPath(file: File, projectRoot: File): Boolean {
        val rel = runCatching { file.relativeTo(projectRoot).invariantSeparatorsPath }
            .getOrElse { file.invariantSeparatorsPath }
        return rel == "src/androidTest" ||
            rel.startsWith("src/androidTest/") ||
            rel.contains("/src/androidTest/") ||
            rel.endsWith("/src/androidTest")
    }

    internal fun verifyBundleIntegrity(
        bundleDir: File,
        manifest: CacheBundleManifest,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
    ): String? {
        val isLegacyV1 = manifest.formatVersion == LEGACY_BUNDLE_FORMAT_VERSION
        val isV2 = manifest.formatVersion == BUNDLE_FORMAT_VERSION
        if (!isV2 && !isLegacyV1) {
            return "Unsupported cache bundle format version: ${manifest.formatVersion}"
        }
        if (manifest.apkMappings.isEmpty()) {
            return "Cache bundle contains no APK entries."
        }
        if (manifest.moduleBuildSpecs.isEmpty()) {
            return "Cache bundle contains no module build paths."
        }
        if (isV2) {
            val expectedCount = manifest.classpathFileCount
            val expectedBytes = manifest.classpathTotalBytes
            if (expectedCount == null || expectedCount <= 0 || expectedBytes == null || expectedBytes < 0L) {
                return "Missing classpath integrity stats in cache bundle manifest."
            }
        }
        val referenced = manifest.apkMappings.map { it.storedRelativePath } +
            manifest.deployedEntries.map { it.storedRelativePath } +
            manifest.includedBuildSnapshotNames.map { "project_infos/$it" } +
            listOf("project_infos/gradle_project_infos.json", "deploy_history.json", "full_build_info.json")
        if (!manifest.metadataChecksums.keys.containsAll(referenced) ||
            manifest.apkMappings.any { it.fileName != File(it.fileName).name || !isSafeRelative(it.fileName) } ||
            manifest.includedBuildSnapshotNames.any { it != File(it).name || !isSafeRelative(it) } ||
            manifest.moduleBuildSpecs.values.any {
                (it.moduleRelativePath.isNotEmpty() && !isSafeRelative(it.moduleRelativePath)) ||
                    (it.buildDirRelativePath.isNotEmpty() && !isSafeRelative(it.buildDirRelativePath))
            } ||
            manifest.deployedEntries.any { !isSafeRelative(it.relativePath) } ||
            manifest.forcedRecompilePaths.any { !isSafeRelative(it) } ||
            manifest.submoduleFullBuildCommits.keys.any { !isSafeRelative(it) }
        ) return "Unverified cache bundle paths."

        progress.update("Verifying cache files...", 0.05)
        val bundleRootPath = bundleDir.toPath()
        if (Files.isSymbolicLink(bundleRootPath)) {
            return "Unexpected link in cache bundle."
        }
        var walkError: String? = null
        var observedClasspathFiles = 0
        var observedClasspathBytes = 0L
        var visitedCount = 0
        Files.walkFileTree(bundleRootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    walkError = "Unexpected link in cache bundle."
                    return FileVisitResult.TERMINATE
                }
                if (++visitedCount % CANCEL_CHECK_INTERVAL == 0) {
                    checkNotCanceled(progress)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    walkError = "Unexpected link in cache bundle."
                    return FileVisitResult.TERMINATE
                }
                if (++visitedCount % CANCEL_CHECK_INTERVAL == 0) {
                    checkNotCanceled(progress)
                }
                if (!attrs.isRegularFile) {
                    return FileVisitResult.CONTINUE
                }
                val rel = bundleRootPath.relativize(file).toString().replace('\\', '/')
                if (rel == "manifest.json") {
                    return FileVisitResult.CONTINUE
                }
                if (isV2 && rel.startsWith("classpath/")) {
                    observedClasspathFiles++
                    observedClasspathBytes += attrs.size()
                    return FileVisitResult.CONTINUE
                }
                if (rel !in manifest.metadataChecksums) {
                    walkError = "Unexpected file in cache bundle."
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }
        })
        if (walkError != null) return walkError

        if (isV2 &&
            (observedClasspathFiles != manifest.classpathFileCount || observedClasspathBytes != manifest.classpathTotalBytes)
        ) {
            return "Classpath integrity mismatch in cache bundle " +
                "(expected ${manifest.classpathFileCount} files / ${manifest.classpathTotalBytes} bytes, " +
                "found $observedClasspathFiles files / $observedClasspathBytes bytes)."
        }

        return verifyMetadataChecksums(bundleDir, manifest.metadataChecksums, progress)
    }

    private fun verifyMetadataChecksums(
        bundleDir: File,
        checksums: Map<String, String>,
        progress: CacheProgressReporter,
    ): String? {
        val entries = checksums.entries.toList()
        if (entries.isEmpty()) return null
        val totalVerify = entries.size
        // Validate paths upfront before spawning workers.
        for ((relPath, _) in entries) {
            if (!isSafeRelative(relPath)) {
                return "Unsafe path in cache bundle manifest: $relPath"
            }
        }
        if (totalVerify < PARALLEL_VERIFY_MIN_FILES) {
            for ((idx, entry) in entries.withIndex()) {
                checkNotCanceled(progress)
                verifySingleChecksum(bundleDir, entry.key, entry.value)?.let { return it }
                val done = idx + 1
                if (done % 10 == 0 || done == totalVerify) {
                    progress.update(
                        "Verifying cache files ($done/$totalVerify)...",
                        0.25 + 0.25 * (done.toDouble() / totalVerify),
                    )
                }
            }
            return null
        }

        // Parallelize large legacy v1 checksum sets across a bounded pool while preserving cancel responsiveness.
        val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val firstError = AtomicReference<String?>(null)
        val cancelFailure = AtomicReference<CancellationException?>(null)
        val verifiedCount = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(workerCount)
        try {
            val futures = (0 until workerCount).map {
                executor.submit {
                    while (firstError.get() == null && cancelFailure.get() == null) {
                        if (progress.isCanceled) {
                            cancelFailure.compareAndSet(null, CancellationException("Cache operation canceled."))
                            return@submit
                        }
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= totalVerify) return@submit
                        val entry = entries[idx]
                        val err = verifySingleChecksum(bundleDir, entry.key, entry.value)
                        if (err != null) {
                            firstError.compareAndSet(null, err)
                            return@submit
                        }
                        val done = verifiedCount.incrementAndGet()
                        if (done % 50 == 0 || done == totalVerify) {
                            progress.update(
                                "Verifying cache files ($done/$totalVerify)...",
                                0.05 + 0.45 * (done.toDouble() / totalVerify),
                            )
                        }
                    }
                }
            }
            for (future in futures) {
                try {
                    future.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw (e.cause ?: e)
                }
            }
        } finally {
            executor.shutdownNow()
        }
        cancelFailure.get()?.let { throw it }
        checkNotCanceled(progress)
        return firstError.get()
    }

    private fun verifySingleChecksum(bundleDir: File, relPath: String, expectedSha: String): String? {
        val file = File(bundleDir, relPath)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            return "Missing or invalid file in cache bundle: $relPath"
        }
        if (sha256File(file) != expectedSha) {
            return "Checksum mismatch for $relPath in cache bundle."
        }
        return null
    }

    private fun checkNotCanceled(progress: CacheProgressReporter) {
        if (progress.isCanceled) {
            throw CancellationException("Cache operation canceled.")
        }
    }

    private fun captureSourceConsistencyMarkers(
        pathManager: JuggPathManager,
        contextInfo: CompileContextInfo,
    ): Map<String, String> {
        val files = mutableListOf(
            File(pathManager.compileContextDbDir, "complete_flag"),
            File(pathManager.compileContextDbDir, "full_build_info.json"),
            File(pathManager.compileContextDbDir, "apks/apks.json"),
            File(pathManager.compileContextDbDir, "module_builds.json"),
            File(pathManager.deployHistoryDbDir, "deploy_history.json"),
            pathManager.gradleProjectInfoFile,
        )
        contextInfo.apkInfos.forEach { apk -> apk.files.forEach { files += it.apkFile } }
        return files.associate { file ->
            file.path to if (file.exists()) "${file.length()}:${file.lastModified()}" else "missing"
        }
    }

    private fun copyTreeIndependent(
        source: File,
        target: File,
        stats: CopyStats,
        progress: CacheProgressReporter,
    ) {
        val sourcePath = source.toPath()
        if (Files.isSymbolicLink(sourcePath)) {
            throw SymlinkRejectedException("Symbolic link is not allowed in cache artifacts: ${source.path}")
        }
        if (source.isFile) {
            copySingleFileIndependent(source, target, stats, computeHash = false)
            return
        }
        if (!source.isDirectory) return

        // Single walkFileTree pass: reuse BasicFileAttributes to reject symlinks and collect counts/bytes
        // without issuing repeated per-file stat syscalls.
        val regularFiles = mutableListOf<File>()
        var treeBytes = 0L
        var visitedCount = 0
        Files.walkFileTree(sourcePath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    throw SymlinkRejectedException("Symbolic link is not allowed in cache artifacts: $dir")
                }
                if (++visitedCount % CANCEL_CHECK_INTERVAL == 0) {
                    checkNotCanceled(progress)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    throw SymlinkRejectedException("Symbolic link is not allowed in cache artifacts: $file")
                }
                if (++visitedCount % CANCEL_CHECK_INTERVAL == 0) {
                    checkNotCanceled(progress)
                }
                if (attrs.isRegularFile) {
                    regularFiles += file.toFile()
                    treeBytes += attrs.size()
                }
                return FileVisitResult.CONTINUE
            }
        })
        if (regularFiles.isEmpty()) {
            target.mkdirs()
            return
        }

        // Try APFS CoW clone on macOS when source and target share the same FileStore.
        if (isMac && tryApfsCloneDirectory(source, target)) {
            stats.fileCount += regularFiles.size
            stats.totalBytes += treeBytes
            return
        }

        // Standard independent copy fallback (single write pass).
        target.mkdirs()
        for ((idx, srcFile) in regularFiles.withIndex()) {
            if (idx % CANCEL_CHECK_INTERVAL == 0) {
                checkNotCanceled(progress)
            }
            val rel = srcFile.relativeTo(source).path
            val dstFile = File(target, rel)
            copySingleFileIndependent(srcFile, dstFile, stats, computeHash = false)
        }
    }

    private fun tryApfsCloneDirectory(source: File, target: File): Boolean {
        return try {
            target.parentFile?.mkdirs()
            if (target.exists()) {
                target.deleteRecursively()
            }
            val srcStore = Files.getFileStore(source.toPath())
            val dstStore = Files.getFileStore(target.parentFile.toPath())
            if (srcStore != dstStore) {
                return false
            }
            val process = ProcessBuilder("cp", "-c", "-R", source.absolutePath, target.absolutePath)
                .redirectErrorStream(true)
                .start()
            val exitCode = process.waitFor()
            if (exitCode != 0 || !target.isDirectory) {
                target.deleteRecursively()
                return false
            }
            true
        } catch (_: Exception) {
            target.deleteRecursively()
            false
        }
    }

    private fun copySingleFileIndependent(
        source: File,
        target: File,
        stats: CopyStats,
        computeHash: Boolean,
    ): String {
        if (Files.isSymbolicLink(source.toPath())) {
            throw SymlinkRejectedException("Symbolic link is not allowed in cache artifacts: ${source.path}")
        }
        target.parentFile?.mkdirs()
        // Use APFS CoW clone for large single files (e.g. APKs) to avoid duplicating disk blocks;
        // compute SHA-256 on the cloned file when requested instead of rewriting all bytes in Java.
        val sourceLength = source.length()
        if (isMac && sourceLength >= APFS_SINGLE_FILE_CLONE_MIN_BYTES && tryApfsCloneSingleFile(source, target)) {
            stats.fileCount++
            stats.totalBytes += sourceLength
            return if (computeHash) sha256File(target) else ""
        }
        val digest = if (computeHash) MessageDigest.getInstance("SHA-256") else null
        var copiedBytes = 0L
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    digest?.update(buffer, 0, read)
                    copiedBytes += read
                }
            }
        }
        target.setLastModified(source.lastModified())
        stats.fileCount++
        stats.totalBytes += copiedBytes
        return digest?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty()
    }

    private fun tryApfsCloneSingleFile(source: File, target: File): Boolean {
        return try {
            target.delete()
            val srcStore = Files.getFileStore(source.toPath())
            val dstStore = Files.getFileStore(target.parentFile.toPath())
            if (srcStore != dstStore) return false
            val exitCode = ProcessBuilder("cp", "-c", source.absolutePath, target.absolutePath)
                .redirectErrorStream(true)
                .start()
                .waitFor()
            exitCode == 0 && target.isFile && target.length() == source.length()
        } catch (_: Exception) {
            target.delete()
            false
        }
    }

    private fun computeContentFingerprint(
        fullBuildInfo: FullBuildInfo,
        deployHistoryData: DeployHistoryData,
        forcedRecompilePaths: Set<String>,
        metadataChecksums: Map<String, String>,
        copyStats: CopyStats,
        settingsRevisions: SettingsRevisions,
    ): String {
        val sb = StringBuilder()
        sb.append("cmd=").append(fullBuildInfo.compileCommand).append('\n')
        sb.append("target=").append(fullBuildInfo.buildTarget.name).append('\n')
        sb.append("createdAt=").append(fullBuildInfo.createdAt).append('\n')
        sb.append("incDeployTimes=").append(deployHistoryData.incDeployTimes).append('\n')
        sb.append("fullCommit=").append(deployHistoryData.fullCompileGitCommitHash).append('\n')
        deployHistoryData.changedFiles.orEmpty().toSortedMap().forEach { (k, v) ->
            sb.append("changed=").append(k).append(':').append(v).append('\n')
        }
        forcedRecompilePaths.sorted().forEach { p ->
            sb.append("forced=").append(p).append('\n')
        }
        metadataChecksums.toSortedMap().forEach { (k, v) ->
            sb.append("meta=").append(k).append(':').append(v).append('\n')
        }
        sb.append("files=").append(copyStats.fileCount).append(':').append(copyStats.totalBytes).append('\n')
        sb.append("revisions=").append(settingsRevisions.backupClasspathRevision)
            .append(':').append(settingsRevisions.deviceCompatRevision)
            .append(':').append(settingsRevisions.nativeSandboxRevision).append('\n')
        return sha256String(sb.toString())
    }

    private fun computeQuickStateKey(
        baselineStateKey: String,
        deployHistoryData: DeployHistoryData,
        forcedRecompilePaths: Set<String>,
    ): String {
        val sb = StringBuilder()
        sb.append("baseline=").append(baselineStateKey).append('\n')
        deployHistoryData.changedFiles.orEmpty().toSortedMap().forEach { (k, v) ->
            sb.append("changed=").append(k).append(':').append(v).append('\n')
        }
        forcedRecompilePaths.sorted().forEach { p ->
            sb.append("forced=").append(p).append('\n')
        }
        return sha256String(sb.toString())
    }

    /**
     * Lightweight key identifying the full-build baseline plus stashed build_files (dependency incremental state),
     * intentionally excluding ordinary source/resource incremental deploys so IDE ask prompts do not nag on every edit.
     */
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

    private fun computeBaselineStateKey(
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
        return sha256String(sb.toString())
    }

    private fun collectBuildFilesChecksums(
        buildFilesDir: File,
        bundleDir: File,
        targetChecksums: MutableMap<String, String>,
        progress: CacheProgressReporter,
    ) {
        val rootPath = buildFilesDir.toPath()
        val bundleRootPath = bundleDir.toPath()
        if (Files.isSymbolicLink(rootPath)) {
            throw IllegalStateException("Unexpected link in exported cache")
        }
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkNotCanceled(progress)
                check(!attrs.isSymbolicLink) { "Unexpected link in exported cache" }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkNotCanceled(progress)
                check(!attrs.isSymbolicLink) { "Unexpected link in exported cache" }
                if (attrs.isRegularFile) {
                    val rel = bundleRootPath.relativize(file).toString().replace('\\', '/')
                    targetChecksums[rel] = sha256File(file.toFile())
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun computeBuildFilesChecksums(buildFilesDir: File): Map<String, String> {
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
                    result[rel] = sha256File(file.toFile())
                }
                return FileVisitResult.CONTINUE
            }
        })
        return result
    }

    private fun extractBuildFileChecksums(metadataChecksums: Map<String, String>): Map<String, String> {
        return metadataChecksums
            .filterKeys { it.startsWith("build_files/") }
            .mapKeys { (k, _) -> k.removePrefix("build_files/") }
    }

    private fun selectPrimaryModule(modules: Map<String, ModuleInfo>, buildTarget: BuildTarget): ModuleInfo? {
        if (buildTarget == BuildTarget.ANDROID_TEST) {
            modules.values.firstOrNull { it.isAndroidTestModule }?.let { return it }
        }
        return modules.values.firstOrNull { it.moduleType == ModuleInfo.Type.Application && !it.isAndroidTestModule }
            ?: modules.values.firstOrNull()
    }

    private fun collectEquivalentSourceAliases(
        canonicalSourceDir: File,
        sourcePathManager: JuggPathManager,
        primaryProjectInfo: JuggProjectInfo,
    ): List<File> {
        val candidates = mutableListOf<File>()
        candidates += sourcePathManager.projectDir.absoluteFile.normalize()
        if (sourcePathManager.historyProjectDirFile.isFile) {
            runCatching { sourcePathManager.historyProjectDirFile.readText(Charsets.UTF_8).trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?.let { candidates += File(it).absoluteFile.normalize() }
        }
        primaryProjectInfo.modules.values.firstOrNull()?.projectRootDir?.let {
            candidates += it.absoluteFile.normalize()
        }
        val canonicalNorm = ProjectInfoRelocator.normalizeSlashPath(canonicalSourceDir)
        return candidates
            .filter { candidate ->
                val norm = ProjectInfoRelocator.normalizeSlashPath(candidate)
                if (norm.equals(canonicalNorm, ignoreCase = isMac || com.sickworm.intellij.jugg.compiler.isWindows)) {
                    false
                } else {
                    val resolved = runCatching { candidate.canonicalFile }.getOrNull()
                    resolved != null && ProjectInfoRelocator.normalizeSlashPath(resolved)
                        .equals(canonicalNorm, ignoreCase = isMac || com.sickworm.intellij.jugg.compiler.isWindows)
                }
            }
            .distinctBy { ProjectInfoRelocator.normalizeSlashPath(it) }
    }

    private fun relocateAnyAlias(file: File, sourceRoots: List<File>, targetRoot: File): File {
        for (srcRoot in sourceRoots) {
            if (file.isSameOrChild(srcRoot)) {
                return ProjectInfoRelocator.run { file.relocateBaseDir(srcRoot, targetRoot) }
            }
        }
        return file
    }

    private fun safeRelativePath(baseDir: File, target: File): String? {
        computeRelativeIfChild(baseDir, target)?.let { return it }
        // Handle OS root symlink aliases (such as macOS /var <-> /private/var) without letting symlinks escape baseDir.
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
        val canonicalTarget = resolveCanonicalPreservingMissingTail(target) ?: return null
        return computeRelativeIfChild(canonicalBase, canonicalTarget)
    }

    private fun computeRelativeIfChild(baseDir: File, target: File): String? {
        if (!target.isSameOrChild(baseDir)) return null
        val baseNorm = ProjectInfoRelocator.normalizeSlashPath(baseDir)
        val targetNorm = ProjectInfoRelocator.normalizeSlashPath(target)
        val rel = if (targetNorm.equals(baseNorm, ignoreCase = isMac || com.sickworm.intellij.jugg.compiler.isWindows)) {
            ""
        } else {
            val prefix = if (baseNorm.endsWith("/")) baseNorm else "$baseNorm/"
            targetNorm.substring(prefix.length)
        }
        if (containsParentTraversal(rel)) return null
        return rel
    }

    private fun resolveCanonicalPreservingMissingTail(file: File): File? {
        val abs = file.absoluteFile.normalize()
        if (abs.exists()) {
            return runCatching { abs.canonicalFile }.getOrNull()
        }
        val tail = mutableListOf<String>()
        var cur: File? = abs
        while (cur != null && !cur.exists()) {
            tail += cur.name
            cur = cur.parentFile
        }
        val existing = cur ?: return null
        var resolved = runCatching { existing.canonicalFile }.getOrNull() ?: return null
        for (segment in tail.asReversed()) {
            resolved = File(resolved, segment)
        }
        return resolved
    }

    private fun containsParentTraversal(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        return normalized.split('/').any { it == ".." }
    }

    private fun existingAncestor(file: File): File {
        var cur: File? = file.absoluteFile
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur ?: File(".")
    }

    private fun buildCopySuccessMessage(
        manifest: CacheBundleManifest,
        signingCredentialsStripped: Boolean,
        costMs: Long,
    ): String {
        val suffix = if (signingCredentialsStripped) {
            " Custom signing credentials were omitted; configure signing in the target project if APK re-signing is needed."
        } else {
            ""
        }
        return "Copied compilation cache (base commit ${manifest.fullBuildCommit.take(8)}, ${manifest.fileCount} files, " +
            "${manifest.logicalSizeBytes} bytes, ${costMs}ms).$suffix"
    }

    private class CopyStats {
        var fileCount: Int = 0
        var totalBytes: Long = 0L

        fun recordWrittenFile(file: File) {
            if (file.isFile) {
                fileCount++
                totalBytes += file.length()
            }
        }
    }

    private class SymlinkRejectedException(message: String) : IOException(message)
    private class PostReloadRejectedException(message: String) : RuntimeException(message)

    private enum class TargetReadiness { EMPTY, READY, CONFLICT }
    private data class TargetReadinessReport(val state: TargetReadiness, val detail: String?)

    private data class ForcedPathsResolution(
        val isSuccess: Boolean,
        val relativePaths: Set<String>,
        val errorMessage: String? = null,
    ) {
        companion object {
            fun success(paths: Set<String>) = ForcedPathsResolution(true, paths)
            fun failure(message: String) = ForcedPathsResolution(false, emptySet(), message)
        }
    }

    internal data class ExportBundleResult(
        val isSuccess: Boolean,
        val manifest: CacheBundleManifest? = null,
        val reason: String? = null,
        val message: String = "",
    ) {
        fun toFailureResult(startMs: Long): CacheOperationResult {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = reason ?: "copyFailed",
                message = message,
                data = mapOf(
                    "reason" to (reason ?: "copyFailed"),
                    "costMs" to (System.currentTimeMillis() - startMs),
                ),
            )
        }

        companion object {
            fun success(manifest: CacheBundleManifest) = ExportBundleResult(true, manifest = manifest)
            fun failure(reason: String, message: String) = ExportBundleResult(false, reason = reason, message = message)
        }
    }

    internal data class ImportBundleResult(
        val isSuccess: Boolean,
        val outcome: String = "failed",
        val reason: String? = null,
        val message: String = "",
        val signingCredentialsStripped: Boolean = false,
        val verifyInputs: (() -> String?)? = null,
        val data: Map<String, Any?> = emptyMap(),
    ) {
        fun toOperationResult(extraData: Map<String, Any?> = emptyMap()): CacheOperationResult {
            return CacheOperationResult(
                isSuccess = isSuccess,
                outcome = outcome,
                reason = reason,
                message = message,
                data = data + extraData + listOfNotNull(reason?.let { "reason" to it }),
            )
        }

        companion object {
            fun success(outcome: String, signingCredentialsStripped: Boolean) = ImportBundleResult(
                isSuccess = true,
                outcome = outcome,
                signingCredentialsStripped = signingCredentialsStripped,
            )

            fun failure(reason: String, message: String) = ImportBundleResult(
                isSuccess = false,
                outcome = "failed",
                reason = reason,
                message = message,
                data = mapOf("reason" to reason),
            )
        }
    }
}

data class SettingsRevisions(
    val backupClasspathRevision: Long = 0L,
    val deviceCompatRevision: Long = 0L,
    val nativeSandboxRevision: Long = 0L,
)

data class ApkBundleEntry(
    val apkLogicalIndex: Int,
    val apkUnitIndex: Int,
    val applicationId: String,
    val instrumentationTargetPackage: String?,
    val instrumentationRunner: String?,
    val moduleName: String,
    val debuggable: Boolean,
    val storedRelativePath: String,
    val fileName: String,
)

data class ModuleBuildBundleSpec(
    val moduleRelativePath: String,
    val buildVariant: String,
    val buildDirRelativePath: String,
)

data class DeployedBundleEntry(
    val type: String,
    val apkLogicalIndex: Int?,
    val apkUnitIndex: Int?,
    val relativePath: String,
    val storedRelativePath: String,
)

data class CacheBundleManifest(
    val formatVersion: Int,
    val projectInfoModelVersion: Int,
    val gitCommonDir: String,
    val branchName: String?,
    val headCommit: String,
    val fullBuildCommit: String,
    val submoduleFullBuildCommits: Map<String, String>,
    val appModuleName: String,
    val buildVariant: String,
    val buildTarget: String,
    val compileCommand: String,
    val fullBuildCreatedAt: Long,
    val settingsRevisions: SettingsRevisions,
    val apkMappings: List<ApkBundleEntry>,
    val moduleBuildSpecs: Map<String, ModuleBuildBundleSpec>,
    val deployedEntries: List<DeployedBundleEntry>,
    val includedBuildSnapshotNames: List<String>,
    val hasLibrariesBackup: Boolean,
    val hasNativeStrip: Boolean,
    val forcedRecompilePaths: List<String>,
    val signingCredentialsStripped: Boolean,
    val contentFingerprint: String,
    val fileCount: Int,
    val logicalSizeBytes: Long,
    val metadataChecksums: Map<String, String>,
    val quickStateKey: String? = null,
    val baselineStateKey: String? = null,
    val classpathFileCount: Int? = null,
    val classpathTotalBytes: Long? = null,
)

internal sealed class SwitchBaselineInspectionOutcome {
    object NoSwitch : SwitchBaselineInspectionOutcome()
    object NotExportable : SwitchBaselineInspectionOutcome()
    data class Ready(val inspection: ActiveBaselineSwitchInspection) : SwitchBaselineInspectionOutcome()
}

internal data class ActiveBaselineSwitchInspection(
    val compileCommand: String,
    val buildTarget: String,
    val appModuleName: String,
    val buildVariant: String,
    val branchName: String,
    val gitCommonDir: String,
    val quickStateKey: String,
    val baselineStateKey: String,
    val currentBranch: String?,
    val nextBranch: String?,
    val isBranchChanged: Boolean,
    val isCompileCommandChanged: Boolean,
    val snapshotHeadCommitOverride: String?,
)

internal sealed class ManualSaveBaselineInspectionOutcome {
    data class NotExportable(val reason: String) : ManualSaveBaselineInspectionOutcome()
    data class Ready(val inspection: ActiveBaselineManualSaveInspection) : ManualSaveBaselineInspectionOutcome()
}

internal data class ActiveBaselineManualSaveInspection(
    val compileCommand: String,
    val buildTarget: String,
    val appModuleName: String,
    val buildVariant: String,
    val branchName: String?,
    val headCommit: String,
    val gitCommonDir: String,
)

internal class CacheRollbackException(cause: Throwable) : IllegalStateException("Cache rollback incomplete", cause)
