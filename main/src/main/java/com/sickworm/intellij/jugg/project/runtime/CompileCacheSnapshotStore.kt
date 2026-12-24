package com.sickworm.intellij.jugg.project.runtime

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CacheProgressReporter
import com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.DeployHistoryData
import com.sickworm.intellij.jugg.deploy.DeployHistoryDb
import com.sickworm.intellij.jugg.git.FileMatcher
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator.isSameOrChild
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.hasMissingDependencies
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages bounded, independently restorable compilation cache snapshots under `<globalRoot>/cache-snapshots/`
 * and implements [ICompileCacheManager] for copy, save, restore, list, drop, and automatic pre-fallback recovery.
 */
class CompileCacheSnapshotStore(
    private val host: ICompileCacheHostBridge,
    private val logger: Logger,
    private val snapshotsRootDir: File = host.pathManager.cacheSnapshotsDir,
    private val copier: CompileCacheCopier = CompileCacheCopier(logger),
) : ICompileCacheManager {

    companion object {
        private const val INDEX_VERSION = 1
        private const val LOGICAL_PROJECT_ROOT = "/__jugg_logical_project_root__"
        private const val LOGICAL_JUGG_ROOT = "/__jugg_logical_project_root__/build/jugg"
        private val PREFLIGHT_BUILD_FILE_RULES = listOf(
            "*.gradle",
            "*.gradle.kts",
            "*.jar",
            "*.aar",
            "*.aidl",
            "local.properties",
            "gradle.properties",
            "libs.versions.toml",
        )
        private val ABI_FOLDERS = setOf("armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        private const val BYTES_PER_GIB = 1024L * 1024L * 1024L
        private const val MAX_NAME_LENGTH = 128
        private val VALID_SNAPSHOT_ID = Regex("""^snap_[0-9]{14}_[0-9a-f]{8}$""")
        private val VALID_STAGING_ID = Regex("""^save_[0-9a-f]{12}$""")
        private val VALID_PATH_SEGMENT = Regex("""^[A-Za-z0-9._-]+$""")
        private val RESERVED_ROOT_ENTRIES = setOf(".staging", "in_use", "index.json")
        private val COPY_SNAPSHOT_FALLBACK_REASONS = setOf("sourceBusy", "sourceInvalid", "sourceMissing", "incompatible")
        private val TARGET_SIDE_COPY_FAILURE_REASONS = setOf(
            "targetBusy",
            "targetConflict",
            "insufficientDiskSpace",
            "invalidTarget",
        )
        private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

        /**
         * Coordinates in-JVM shared snapshot leases and exclusive staging locks so probing never opens/closes
         * a probe FD on an inode currently locked by this JVM (which would release POSIX fcntl locks).
         */
        private val jvmLeaseMonitor = Any()
        private val activeJvmSnapshotLeases = HashMap<String, ActiveJvmLease>()
        private val activeJvmStagingKeys = HashSet<String>()

        internal fun computeProjectKey(canonicalProjectDir: File, gitCommonDir: File?): String {
            val safeName = canonicalProjectDir.name
                .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                .trim('_')
                .ifBlank { "project" }
            val commonPath = gitCommonDir?.let { dir ->
                runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            }.orEmpty()
            val hash = CompileCacheCopier.sha256String("$commonPath\n${canonicalProjectDir.path}").take(16)
            return "${safeName}_$hash"
        }

        internal fun computeDefaultSlotKey(
            branchName: String,
            moduleName: String,
            buildVariant: String,
            buildTarget: String,
            compileCommand: String,
        ): String {
            val hash = CompileCacheCopier.sha256String(
                "$branchName\n$moduleName\n$buildVariant\n$buildTarget\n$compileCommand",
            ).take(16)
            return "default_$hash"
        }

        internal fun computeNamedSlotKey(name: String): String {
            val hash = CompileCacheCopier.sha256String(name).take(16)
            return "named_$hash"
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= BYTES_PER_GIB -> String.format(Locale.ROOT, "%.2f GiB", bytes.toDouble() / BYTES_PER_GIB)
                bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MiB", bytes.toDouble() / (1024L * 1024L))
                bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KiB", bytes.toDouble() / 1024L)
                else -> "$bytes B"
            }
        }
    }

    private class ActiveJvmLease(
        val channel: FileChannel,
        val fileLock: FileLock,
        var refCount: Int,
    )

    private class CorruptSnapshotIndexException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    private val indexFile: File get() = File(snapshotsRootDir, "index.json")
    private val stagingRootDir: File get() = File(snapshotsRootDir, ".staging")
    private val inUseLocksDir: File get() = File(snapshotsRootDir, "in_use")

    override fun copyFrom(sourceProjectDir: String): CacheOperationResult {
        val startMs = System.currentTimeMillis()
        val trimmed = sourceProjectDir.trim()
        if (trimmed.isEmpty()) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "sourceMissing",
                message = "sourceProjectDir is required.",
            )
        }
        val sourceDir = File(trimmed)
        val liveResult = copier.copyProjectCache(sourceDir, host)
        if (liveResult.isSuccess || liveResult.reason !in COPY_SNAPSHOT_FALLBACK_REASONS) {
            return liveResult
        }
        val snapshotFallback = tryCopyFromSourceSnapshot(
            sourceDir = sourceDir,
            fallbackReason = liveResult.reason!!,
            startMs = startMs,
        )
        return snapshotFallback ?: liveResult
    }

    override fun saveSnapshot(name: String?): CacheOperationResult {
        return saveSnapshotInternal(
            name = name,
            alreadyHoldsLock = false,
            ignoreHostCompilingCheck = false,
            protectedFromEvictionSnapshotId = null,
            progress = CacheProgressReporter.NOOP,
        )
    }

    /**
     * Metadata-only assessment before switching branch or compile command in an already-locked compile transaction.
     * Detects whether a switch occurred, whether the active baseline is exportable, already backed up identically,
     * or would evict/hit quotas.
     */
    internal fun assessSwitchBackup(
        nextBuildTarget: BuildTarget,
        nextCompileCommand: String,
        protectedFromEvictionSnapshotId: String? = null,
        skipOnSameBaseline: Boolean = false,
    ): SwitchBackupAssessment {
        val startMs = System.currentTimeMillis()
        val inspectionOutcome = try {
            copier.inspectActiveBaselineForSwitchBackup(host, nextBuildTarget, nextCompileCommand)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Skipping switch backup assessment due to inspection failure", e)
            SwitchBaselineInspectionOutcome.NotExportable
        }
        val inspection = when (inspectionOutcome) {
            is SwitchBaselineInspectionOutcome.NoSwitch -> return SwitchBackupAssessment.Skip("noSwitchDetected")
            is SwitchBaselineInspectionOutcome.NotExportable -> return SwitchBackupAssessment.Skip("baselineNotExportable")
            is SwitchBaselineInspectionOutcome.Ready -> inspectionOutcome.inspection
        }

        val index = try {
            readIndexStrict()
        } catch (e: CorruptSnapshotIndexException) {
            logger.warn("Skipping switch backup assessment because index is corrupted: ${e.message}", e)
            return SwitchBackupAssessment.Skip("indexCorrupted")
        } catch (e: Exception) {
            logger.debug("Skipping switch backup assessment because index could not be read", e)
            return SwitchBackupAssessment.Skip("indexUnreadable")
        }

        val canonicalProject = canonicalProjectDir()
        val projectKey = computeProjectKey(canonicalProject, File(inspection.gitCommonDir))
        val slotKey = computeDefaultSlotKey(
            branchName = inspection.branchName,
            moduleName = inspection.appModuleName,
            buildVariant = inspection.buildVariant,
            buildTarget = inspection.buildTarget,
            compileCommand = inspection.compileCommand,
        )
        val existingInSlot = findExistingSlotEntry(
            snapshots = index.snapshots,
            projectKey = projectKey,
            slotKey = slotKey,
            isNamed = false,
            branchName = inspection.branchName,
            appModuleName = inspection.appModuleName,
            buildVariant = inspection.buildVariant,
            buildTarget = inspection.buildTarget,
            compileCommand = inspection.compileCommand,
        )

        if (existingInSlot != null) {
            val safeDir = resolveSafeSnapshotDir(existingInSlot.relativeDir)
            val manifestFile = safeDir?.let { File(it, "manifest.json") }
            val hasValidManifest = manifestFile != null && manifestFile.isFile

            // Fast dedup skip: if the matching default snapshot has the exact same lightweight state key
            // and its manifest still exists on disk, skip prompting and copying completely.
            if (hasValidManifest &&
                existingInSlot.quickStateKey != null &&
                existingInSlot.quickStateKey == inspection.quickStateKey
            ) {
                return SwitchBackupAssessment.AlreadyBackedUp(
                    snapshotId = existingInSlot.id,
                    isCompileCommandChanged = inspection.isCompileCommandChanged,
                )
            }

            // In ask mode, skip re-prompting when the existing slot already backs up the same full-build
            // baseline (plus build_files/ dependency-incremental state), ignoring ordinary source/resource deploys.
            if (skipOnSameBaseline && hasValidManifest) {
                val existingBaselineKey = existingInSlot.baselineStateKey
                    ?: readBaselineStateKeyFromManifest(manifestFile!!)
                if (existingBaselineKey != null && existingBaselineKey == inspection.baselineStateKey) {
                    return SwitchBackupAssessment.AlreadyBackedUp(
                        snapshotId = existingInSlot.id,
                        isCompileCommandChanged = inspection.isCompileCommandChanged,
                    )
                }
            }
        }

        // Never replace the exact snapshot about to be auto-recovered (e.g. detached HEAD matching an older same-slot snapshot).
        if (existingInSlot != null && existingInSlot.id == protectedFromEvictionSnapshotId) {
            return SwitchBackupAssessment.Skip("targetSnapshotOccupiesSlot")
        }

        val projection = evaluateQuotaProjection(
            index = index,
            projectKey = projectKey,
            existingInSlot = existingInSlot,
            protectedFromEvictionSnapshotId = protectedFromEvictionSnapshotId,
        )

        val labelMode = selectSwitchLabelMode(inspection.isBranchChanged, inspection.isCompileCommandChanged)
        logger.debug("assessSwitchBackup ready in ${System.currentTimeMillis() - startMs}ms " +
                "(count=${projection.currentProjectCount}/${projection.maxPerProject}, " +
                "globalBytes=${projection.currentGlobalBytes}/${projection.maxTotalBytes}, " +
                "willEvictByCount=${projection.willEvictByCount}, willEvictBySize=${projection.willEvictBySize}, " +
                "quotaBlocked=${projection.quotaBlocked})")
        return SwitchBackupAssessment.Eligible(
            promptInfo = CacheSwitchBackupPromptInfo(
                currentCompileCommand = inspection.compileCommand,
                nextCompileCommand = nextCompileCommand,
                currentProjectSnapshotCount = projection.currentProjectCount,
                maxSnapshotsPerProject = projection.maxPerProject,
                currentGlobalSizeBytes = projection.currentGlobalBytes,
                maxTotalSizeBytes = projection.maxTotalBytes,
                willEvictByCount = projection.willEvictByCount,
                willEvictBySize = projection.willEvictBySize,
                evictedSnapshotLabels = projection.toEvict.map { formatSnapshotLabel(it, labelMode) },
                quotaBlocked = projection.quotaBlocked,
                quotaBlockedReason = projection.quotaBlockedReason,
                currentBranch = inspection.currentBranch,
                nextBranch = inspection.nextBranch,
                isBranchChanged = inspection.isBranchChanged,
                isCompileCommandChanged = inspection.isCompileCommandChanged,
                hasIncomingRecoveryCandidate = protectedFromEvictionSnapshotId != null,
            ),
            snapshotBranchOverride = if (inspection.isBranchChanged) inspection.currentBranch else null,
            snapshotHeadCommitOverride = inspection.snapshotHeadCommitOverride,
            buildVariant = inspection.buildVariant,
        )
    }

    /**
     * Metadata-only assessment before a manual snapshot save from the IDE.
     * Reports whether the baseline is exportable, whether the target slot already exists,
     * which older snapshots would be evicted, or whether quotas block saving.
     */
    fun assessManualSave(name: String?): ManualSaveAssessment {
        val maxPerProject = JuggSettings.maxCacheSnapshotsPerProject.coerceAtLeast(1)
        val maxTotalBytes = JuggSettings.maxCacheSnapshotSizeGiB.coerceAtLeast(1).toLong() * BYTES_PER_GIB
        val normalizedName = normalizeSnapshotName(name)
        if (name != null && normalizedName == null) {
            return ManualSaveAssessment(
                isExportable = false,
                notExportableReason = "Snapshot name must be 1..$MAX_NAME_LENGTH printable characters without control characters or path separators.",
                maxSnapshotsPerProject = maxPerProject,
                maxTotalSizeBytes = maxTotalBytes,
            )
        }

        val inspectionOutcome = try {
            copier.inspectActiveBaselineForManualSave(host)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Manual save assessment failed during baseline inspection", e)
            ManualSaveBaselineInspectionOutcome.NotExportable(e.message ?: e.javaClass.simpleName)
        }
        val inspection = when (inspectionOutcome) {
            is ManualSaveBaselineInspectionOutcome.NotExportable -> {
                return ManualSaveAssessment(
                    isExportable = false,
                    notExportableReason = inspectionOutcome.reason,
                    maxSnapshotsPerProject = maxPerProject,
                    maxTotalSizeBytes = maxTotalBytes,
                )
            }
            is ManualSaveBaselineInspectionOutcome.Ready -> inspectionOutcome.inspection
        }

        val index = try {
            readIndexStrict()
        } catch (e: CorruptSnapshotIndexException) {
            return ManualSaveAssessment(
                isExportable = false,
                notExportableReason = "Cache snapshot index is corrupted: ${e.message}",
                currentBranch = inspection.branchName,
                buildVariant = inspection.buildVariant,
                maxSnapshotsPerProject = maxPerProject,
                maxTotalSizeBytes = maxTotalBytes,
            )
        } catch (e: Exception) {
            return ManualSaveAssessment(
                isExportable = false,
                notExportableReason = "Unable to read cache snapshot index: ${e.message ?: e.javaClass.simpleName}",
                currentBranch = inspection.branchName,
                buildVariant = inspection.buildVariant,
                maxSnapshotsPerProject = maxPerProject,
                maxTotalSizeBytes = maxTotalBytes,
            )
        }

        val canonicalProject = canonicalProjectDir()
        val projectKey = computeProjectKey(canonicalProject, File(inspection.gitCommonDir))
        val isNamed = normalizedName != null
        val slotBranchKey = inspection.branchName ?: "detached/${inspection.headCommit}"
        val slotKey = if (isNamed) {
            computeNamedSlotKey(normalizedName!!)
        } else {
            computeDefaultSlotKey(
                branchName = slotBranchKey,
                moduleName = inspection.appModuleName,
                buildVariant = inspection.buildVariant,
                buildTarget = inspection.buildTarget,
                compileCommand = inspection.compileCommand,
            )
        }
        val existingInSlot = findExistingSlotEntry(
            snapshots = index.snapshots,
            projectKey = projectKey,
            slotKey = slotKey,
            isNamed = isNamed,
            branchName = inspection.branchName,
            appModuleName = inspection.appModuleName,
            buildVariant = inspection.buildVariant,
            buildTarget = inspection.buildTarget,
            compileCommand = inspection.compileCommand,
        )

        val projection = evaluateQuotaProjection(
            index = index,
            projectKey = projectKey,
            existingInSlot = existingInSlot,
            protectedFromEvictionSnapshotId = null,
        )

        return ManualSaveAssessment(
            isExportable = true,
            currentBranch = inspection.branchName,
            buildVariant = inspection.buildVariant,
            willOverwriteExistingSlot = existingInSlot != null,
            existingSlotLabel = existingInSlot?.let { formatSnapshotLabel(it) },
            currentProjectSnapshotCount = projection.currentProjectCount,
            maxSnapshotsPerProject = projection.maxPerProject,
            currentGlobalSizeBytes = projection.currentGlobalBytes,
            maxTotalSizeBytes = projection.maxTotalBytes,
            willEvictByCount = projection.willEvictByCount,
            willEvictBySize = projection.willEvictBySize,
            evictedSnapshotLabels = projection.toEvict.map { formatSnapshotLabel(it) },
            quotaBlocked = projection.quotaBlocked,
            quotaBlockedReason = projection.quotaBlockedReason,
        )
    }

    private fun evaluateQuotaProjection(
        index: SnapshotIndex,
        projectKey: String,
        existingInSlot: SnapshotIndexEntry?,
        protectedFromEvictionSnapshotId: String?,
    ): QuotaProjection {
        val maxPerProject = JuggSettings.maxCacheSnapshotsPerProject.coerceAtLeast(1)
        val maxTotalBytes = JuggSettings.maxCacheSnapshotSizeGiB.coerceAtLeast(1).toLong() * BYTES_PER_GIB
        val pendingBytes = index.pendingCleanup.sumOf { rel -> index.pendingCleanupSizes[rel] ?: 0L }

        val existingInSlotInUse = existingInSlot != null && isSnapshotInUseLocked(existingInSlot.id)
        val inUseReplacedBytes = if (existingInSlotInUse) existingInSlot!!.logicalSizeBytes else 0L

        val otherSnapshots = index.snapshots.filterNot { it.id == existingInSlot?.id }
        val otherProjectSnapshots = otherSnapshots.filter { it.projectKey == projectKey }
        val currentProjectCount = index.snapshots.count { it.projectKey == projectKey }
        val currentGlobalBytes = index.snapshots.sumOf { it.logicalSizeBytes } + pendingBytes
        val baseProjectCount = otherProjectSnapshots.size + 1
        // Evaluate global size against already-stored snapshots only so pre-dialog assessment stays O(1).
        // When already over maxTotalBytes, evict oldest snapshots back below maxTotalBytes on this save.
        val baseGlobalBytes = otherSnapshots.sumOf { it.logicalSizeBytes } +
            pendingBytes + inUseReplacedBytes

        val evictCandidates = otherProjectSnapshots
            .filter {
                it.id != protectedFromEvictionSnapshotId &&
                    !isSnapshotInUseLocked(it.id)
            }
            .sortedWith(compareBy<SnapshotIndexEntry>({ it.lastUsedAt }, { it.savedAt }, { it.id }))

        val toEvict = mutableListOf<SnapshotIndexEntry>()
        var projectedProjectCount = baseProjectCount
        var projectedGlobalBytes = baseGlobalBytes
        for (candidate in evictCandidates) {
            if (projectedProjectCount <= maxPerProject && projectedGlobalBytes <= maxTotalBytes) {
                break
            }
            toEvict += candidate
            projectedProjectCount--
            projectedGlobalBytes -= candidate.logicalSizeBytes
        }

        val quotaBlocked = projectedProjectCount > maxPerProject || projectedGlobalBytes > maxTotalBytes
        val quotaBlockedReason = if (quotaBlocked) {
            val parts = mutableListOf<String>()
            if (projectedProjectCount > maxPerProject) {
                parts += "per-project snapshot limit ($maxPerProject) is full with active snapshots"
            }
            if (projectedGlobalBytes > maxTotalBytes) {
                parts += "global cache size limit (${formatBytes(maxTotalBytes)}) is exceeded"
            }
            parts.joinToString("; ")
        } else {
            null
        }

        return QuotaProjection(
            currentProjectCount = currentProjectCount,
            maxPerProject = maxPerProject,
            currentGlobalBytes = currentGlobalBytes,
            maxTotalBytes = maxTotalBytes,
            willEvictByCount = baseProjectCount > maxPerProject,
            willEvictBySize = baseGlobalBytes > maxTotalBytes,
            toEvict = toEvict,
            quotaBlocked = quotaBlocked,
            quotaBlockedReason = quotaBlockedReason,
        )
    }

    /**
     * Saves the active baseline into its default slot inside an already-locked compile transaction,
     * preserving [protectedFromEvictionSnapshotId] (e.g. the incoming snapshot about to be restored).
     */
    internal fun saveSnapshotForSwitch(
        protectedFromEvictionSnapshotId: String? = null,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
        overrideSnapshotBranch: String? = null,
        overrideSnapshotHeadCommit: String? = null,
        isBranchChanged: Boolean = false,
        isCompileCommandChanged: Boolean = false,
    ): CacheOperationResult {
        return saveSnapshotInternal(
            name = null,
            alreadyHoldsLock = true,
            ignoreHostCompilingCheck = true,
            protectedFromEvictionSnapshotId = protectedFromEvictionSnapshotId,
            progress = progress,
            overrideSnapshotBranch = overrideSnapshotBranch,
            overrideSnapshotHeadCommit = overrideSnapshotHeadCommit,
            labelMode = selectSwitchLabelMode(isBranchChanged, isCompileCommandChanged),
        )
    }

    private fun saveSnapshotInternal(
        name: String?,
        alreadyHoldsLock: Boolean,
        ignoreHostCompilingCheck: Boolean,
        protectedFromEvictionSnapshotId: String?,
        progress: CacheProgressReporter,
        overrideSnapshotBranch: String? = null,
        overrideSnapshotHeadCommit: String? = null,
        labelMode: SnapshotLabelMode = SnapshotLabelMode.COMPACT,
    ): CacheOperationResult {
        val startMs = System.currentTimeMillis()
        val normalizedName = normalizeSnapshotName(name)
        if (name != null && normalizedName == null) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "INVALID_PARAMS",
                message = "Snapshot name must be 1..$MAX_NAME_LENGTH printable characters without control characters or path separators.",
            )
        }

        val canonicalProject = canonicalProjectDir()
        val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProject) as? GitManager
        if (gitManager == null || !gitManager.hasInitGit) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "sourceInvalid",
                message = "Current project is not inside a valid Git repository; cannot save cache snapshot.",
            )
        }

        ensureSnapshotsRootPermissions()

        // Fail fast before staging if the snapshot index is already corrupted; never overwrite it as empty.
        try {
            readIndexStrict()
        } catch (e: CorruptSnapshotIndexException) {
            logger.warn("Refusing to save snapshot because index is corrupted: ${e.message}", e)
            return indexCorruptedResult(e, startMs)
        }

        // Acquire an exclusive staging lease before creating stagedDir so leaked-staging cleanup never touches active saves.
        val stagingId = "save_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val stagedDir = File(stagingRootDir, stagingId)
        val stagingLockFile = stagingLockFileFor(stagingId)
        val stagingLease = tryAcquireExclusiveStagingLease(stagingId)
            ?: return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "saveFailed",
                message = "Failed to initialize staging lock under ${stagingRootDir.path}.",
                data = mapOf("reason" to "saveFailed", "costMs" to (System.currentTimeMillis() - startMs)),
            )

        var published = false
        var unindexedPublishedDir: File? = null
        var unindexedTargetRelativeDir: String? = null
        try {
            cleanupMaintenanceOutsideLock()

            // Stage snapshot outside global lock so copying and hashing never block global operations.
            val exportResult = copier.exportCurrentProjectToBundle(
                host = host,
                bundleDir = stagedDir,
                alreadyHoldsLock = alreadyHoldsLock,
                ignoreHostCompilingCheck = ignoreHostCompilingCheck,
                progress = progress,
                overrideSnapshotBranch = overrideSnapshotBranch,
                overrideSnapshotHeadCommit = overrideSnapshotHeadCommit,
            )
            if (!exportResult.isSuccess) {
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = exportResult.reason ?: "saveFailed",
                    message = exportResult.message,
                    data = mapOf(
                        "reason" to (exportResult.reason ?: "saveFailed"),
                        "costMs" to (System.currentTimeMillis() - startMs),
                    ),
                )
            }
            val manifest = requireNotNull(exportResult.manifest)
            val effectiveBranch = manifest.branchName
            val slotBranchKey = effectiveBranch ?: "detached/${manifest.headCommit}"

            val projectKey = computeProjectKey(canonicalProject, File(manifest.gitCommonDir))
            val isNamed = normalizedName != null
            val slotKey = if (isNamed) {
                computeNamedSlotKey(normalizedName!!)
            } else {
                computeDefaultSlotKey(
                    branchName = slotBranchKey,
                    moduleName = manifest.appModuleName,
                    buildVariant = manifest.buildVariant,
                    buildTarget = manifest.buildTarget,
                    compileCommand = manifest.compileCommand,
                )
            }

            // Phase 1 (short global lock): check dedup candidate and acquire its active lease, plus list any legacy unmeasured cleanup paths.
            val precheck = try {
                withGlobalResourceLock("Check cache snapshot dedup candidate") {
                    val index = readIndexStrict()
                    val unmeasuredPending = index.pendingCleanup.filter { it !in index.pendingCleanupSizes }
                    val existingInSlot = findExistingSlotEntry(
                        snapshots = index.snapshots,
                        projectKey = projectKey,
                        slotKey = slotKey,
                        isNamed = isNamed,
                        branchName = effectiveBranch,
                        appModuleName = manifest.appModuleName,
                        buildVariant = manifest.buildVariant,
                        buildTarget = manifest.buildTarget,
                        compileCommand = manifest.compileCommand,
                    )
                    val dedupCandidate = if (existingInSlot != null &&
                        existingInSlot.contentFingerprint == manifest.contentFingerprint &&
                        existingInSlot.headCommit == manifest.headCommit
                    ) {
                        val safeDir = resolveSafeSnapshotDir(existingInSlot.relativeDir)
                        val lease = if (safeDir != null) tryAcquireSnapshotUseLeaseLocked(existingInSlot.id) else null
                        if (safeDir != null && lease != null) {
                            AcquiredSnapshotLease(existingInSlot, safeDir, lease)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                    DedupPrecheck(dedupCandidate, unmeasuredPending)
                }
            } catch (e: CorruptSnapshotIndexException) {
                logger.warn("Refusing to save snapshot because index is corrupted: ${e.message}", e)
                return indexCorruptedResult(e, startMs)
            }

            // Phase 2 (outside global lock): verify dedup candidate integrity under its active lease and measure any legacy pending dirs.
            val verifiedDedupEntry: SnapshotIndexEntry? = precheck.dedupCandidate?.let { acquired ->
                acquired.lease.use {
                    val existingManifest = runCatching { copier.readBundleManifest(acquired.bundleDir) }.getOrNull()
                    val integrityOk = existingManifest != null &&
                        existingManifest.contentFingerprint == manifest.contentFingerprint &&
                        runCatching { copier.verifyBundleIntegrity(acquired.bundleDir, existingManifest) }
                            .getOrElse { "Integrity check threw: ${it.message}" } == null
                    if (integrityOk) {
                        acquired.entry
                    } else {
                        logger.info("Existing snapshot ${acquired.entry.id} failed integrity verification during save dedup; publishing a fresh generation.")
                        null
                    }
                }
            }
            val preMeasuredPendingSizes = measureSafePendingDirsOutsideLock(precheck.unmeasuredPending)

            val maxPerProject = JuggSettings.maxCacheSnapshotsPerProject.coerceAtLeast(1)
            val maxTotalBytes = JuggSettings.maxCacheSnapshotSizeGiB.coerceAtLeast(1).toLong() * BYTES_PER_GIB
            val newSnapshotId = generateSnapshotId()
            val targetRelativeDir = "$projectKey/$slotKey/$newSnapshotId"
            val targetDir = resolveSafeSnapshotDir(targetRelativeDir)
                ?: return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "saveFailed",
                    message = "Cannot publish snapshot to unsafe target directory: $targetRelativeDir",
                    data = mapOf("reason" to "saveFailed", "costMs" to (System.currentTimeMillis() - startMs)),
                )
            val now = System.currentTimeMillis()

            // Phase 3 (short atomic publish under Global Resource Lock): recheck dedup identity, check quotas without tree walks, move staged dir, update index.
            if (progress.isCanceled) throw CancellationException("Cache operation canceled.")
            progress.update("Publishing cache snapshot...", 0.96)
            val publishOutcome = try {
                withGlobalResourceLock("Publish cache snapshot") {
                    val index = readIndexStrict()
                    val existingInSlot = findExistingSlotEntry(
                        snapshots = index.snapshots,
                        projectKey = projectKey,
                        slotKey = slotKey,
                        isNamed = isNamed,
                        branchName = effectiveBranch,
                        appModuleName = manifest.appModuleName,
                        buildVariant = manifest.buildVariant,
                        buildTarget = manifest.buildTarget,
                        compileCommand = manifest.compileCommand,
                    )
                    val pendingBytes = computePendingCleanupBytesLocked(index, preMeasuredPendingSizes)

                    // Reuse existing snapshot only after outside-lock integrity verification AND publish-lock identity recheck.
                    if (verifiedDedupEntry != null &&
                        existingInSlot != null &&
                        isSameSnapshotIdentity(existingInSlot, verifiedDedupEntry) &&
                        existingInSlot.contentFingerprint == manifest.contentFingerprint &&
                        existingInSlot.headCommit == manifest.headCommit
                    ) {
                        val updatedEntry = existingInSlot.copy(
                            lastUsedAt = now,
                            quickStateKey = existingInSlot.quickStateKey ?: manifest.quickStateKey,
                            baselineStateKey = existingInSlot.baselineStateKey ?: manifest.baselineStateKey,
                        )
                        val updatedSnapshots = index.snapshots.map { if (it.id == existingInSlot.id) updatedEntry else it }
                        writeIndexLocked(index.copy(snapshots = updatedSnapshots))
                        return@withGlobalResourceLock PublishDecision.Unchanged(
                            entry = updatedEntry,
                            maxPerProject = maxPerProject,
                            maxTotalBytes = maxTotalBytes,
                            remainingSlots = (maxPerProject - updatedSnapshots.count { it.projectKey == projectKey }).coerceAtLeast(0),
                            remainingBytes = (maxTotalBytes - updatedSnapshots.sumOf { it.logicalSizeBytes } - pendingBytes).coerceAtLeast(0L),
                        )
                    }

                    // Never replace the protected incoming recovery snapshot occupying this same slot.
                    if (existingInSlot != null && existingInSlot.id == protectedFromEvictionSnapshotId) {
                        return@withGlobalResourceLock PublishDecision.ProtectedSlotConflict(existingInSlot.id)
                    }

                    // MVCC replacement: if an existing snapshot in this slot is still being read by another
                    // worktree, publish the new immutable generation and defer deletion via pendingCleanup.
                    val existingInSlotInUse = existingInSlot != null && isSnapshotInUseLocked(existingInSlot.id)
                    val inUseReplacedBytes = if (existingInSlotInUse) existingInSlot!!.logicalSizeBytes else 0L

                    val otherSnapshots = index.snapshots.filterNot { it.id == existingInSlot?.id }
                    val otherProjectSnapshots = otherSnapshots.filter { it.projectKey == projectKey }
                    val baseProjectCount = otherProjectSnapshots.size + 1
                    // Match evaluateQuotaProjection: enforce maxTotalBytes against already-stored snapshots so
                    // prompt preview and publish evict the exact same LRU set without scanning source trees upfront.
                    val baseGlobalBytes = otherSnapshots.sumOf { it.logicalSizeBytes } +
                        pendingBytes + inUseReplacedBytes

                    val evictCandidates = otherProjectSnapshots
                        .filter {
                            it.id != protectedFromEvictionSnapshotId &&
                                !isSnapshotInUseLocked(it.id)
                        }
                        .sortedWith(compareBy<SnapshotIndexEntry>({ it.lastUsedAt }, { it.savedAt }, { it.id }))

                    val toEvict = mutableListOf<SnapshotIndexEntry>()
                    var projectedProjectCount = baseProjectCount
                    var projectedGlobalBytes = baseGlobalBytes

                    for (candidate in evictCandidates) {
                        if (projectedProjectCount <= maxPerProject && projectedGlobalBytes <= maxTotalBytes) {
                            break
                        }
                        toEvict += candidate
                        projectedProjectCount--
                        projectedGlobalBytes -= candidate.logicalSizeBytes
                    }

                    if (projectedProjectCount > maxPerProject || projectedGlobalBytes > maxTotalBytes) {
                        val droppableIds = otherSnapshots.map { it.id }
                        return@withGlobalResourceLock PublishDecision.QuotaExceeded(
                            deficitCount = (projectedProjectCount - maxPerProject).coerceAtLeast(0),
                            deficitBytes = (projectedGlobalBytes - maxTotalBytes).coerceAtLeast(0L),
                            maxPerProject = maxPerProject,
                            maxTotalBytes = maxTotalBytes,
                            currentProjectCount = index.snapshots.count { it.projectKey == projectKey },
                            currentTotalBytes = index.snapshots.sumOf { it.logicalSizeBytes } + pendingBytes,
                            requiredBytes = manifest.logicalSizeBytes,
                            pendingCleanupBytes = pendingBytes,
                            droppableSnapshotIds = droppableIds,
                        )
                    }

                    // Move staged generation into its immutable slot directory.
                    targetDir.parentFile?.mkdirs()
                    CompileCacheCopier.moveReplacing(stagedDir, targetDir)
                    published = true

                    val newEntry = SnapshotIndexEntry(
                        id = newSnapshotId,
                        projectKey = projectKey,
                        projectDir = canonicalProject.path,
                        gitCommonDir = manifest.gitCommonDir,
                        slotKey = slotKey,
                        slotType = if (isNamed) "named" else "default",
                        name = normalizedName,
                        isProtected = false,
                        branchName = effectiveBranch,
                        headCommit = manifest.headCommit,
                        fullBuildCommit = manifest.fullBuildCommit,
                        appModuleName = manifest.appModuleName,
                        buildVariant = manifest.buildVariant,
                        buildTarget = manifest.buildTarget,
                        compileCommand = manifest.compileCommand,
                        projectInfoModelVersion = manifest.projectInfoModelVersion,
                        settingsRevisions = manifest.settingsRevisions,
                        contentFingerprint = manifest.contentFingerprint,
                        logicalSizeBytes = manifest.logicalSizeBytes,
                        fileCount = manifest.fileCount,
                        savedAt = now,
                        lastUsedAt = now,
                        relativeDir = targetRelativeDir,
                        quickStateKey = manifest.quickStateKey,
                        baselineStateKey = manifest.baselineStateKey,
                    )

                    val evictedIds = toEvict.map { it.id }.toSet()
                    val removedEntries = listOfNotNull(existingInSlot) + toEvict
                    val nextSnapshots = otherSnapshots.filterNot { it.id in evictedIds } + newEntry
                    val nextPending = (index.pendingCleanup + removedEntries.map { it.relativeDir }).distinct()
                    val nextPendingSizes = linkedMapOf<String, Long>().apply {
                        for (rel in index.pendingCleanup) {
                            val size = index.pendingCleanupSizes[rel] ?: preMeasuredPendingSizes[rel]
                            if (size != null) put(rel, size)
                        }
                        for (removed in removedEntries) {
                            put(removed.relativeDir, removed.logicalSizeBytes)
                        }
                    }

                    try {
                        writeIndexLocked(
                            index.copy(
                                snapshots = nextSnapshots,
                                pendingCleanup = nextPending,
                                pendingCleanupSizes = nextPendingSizes,
                            ),
                        )
                    } catch (e: Throwable) {
                        // Index commit failed after rename; schedule outside-lock cleanup of the unindexed directory.
                        unindexedPublishedDir = targetDir
                        unindexedTargetRelativeDir = targetRelativeDir
                        throw e
                    }

                    removedEntries.forEach { reclaimUnusedLockFileLocked(it.id) }
                    pruneOrphanedLockFilesLocked(nextSnapshots.map { it.id }.toSet())

                    val immediateCleanupDirs = removedEntries
                        .filterNot { isSnapshotInUseLocked(it.id) }
                        .map { it.relativeDir }

                    PublishDecision.Published(
                        entry = newEntry,
                        replacedSnapshotId = existingInSlot?.id,
                        evictedSnapshots = toEvict,
                        cleanupRelativeDirs = immediateCleanupDirs,
                        remainingSlots = (maxPerProject - nextSnapshots.count { it.projectKey == projectKey }).coerceAtLeast(0),
                        remainingBytes = (maxTotalBytes - nextSnapshots.sumOf { it.logicalSizeBytes } - pendingBytes - inUseReplacedBytes).coerceAtLeast(0L),
                        maxPerProject = maxPerProject,
                        maxTotalBytes = maxTotalBytes,
                    )
                }
            } catch (e: CorruptSnapshotIndexException) {
                logger.warn("Refusing to publish snapshot because index is corrupted: ${e.message}", e)
                return indexCorruptedResult(e, startMs)
            }

            return when (publishOutcome) {
                is PublishDecision.Unchanged -> {
                    val costMs = System.currentTimeMillis() - startMs
                    CacheOperationResult(
                        isSuccess = true,
                        outcome = "unchanged",
                        message = "Snapshot ${publishOutcome.entry.id} already matches current compilation cache; reused without duplicating.",
                        data = buildSaveResultData(
                            outcome = "unchanged",
                            entry = publishOutcome.entry,
                            replacedId = null,
                            evictedSnapshots = emptyList(),
                            remainingSlots = publishOutcome.remainingSlots,
                            remainingBytes = publishOutcome.remainingBytes,
                            maxPerProject = publishOutcome.maxPerProject,
                            maxTotalBytes = publishOutcome.maxTotalBytes,
                            costMs = costMs,
                            reused = true,
                            labelMode = labelMode,
                        ),
                    )
                }
                is PublishDecision.ProtectedSlotConflict -> {
                    CacheOperationResult(
                        isSuccess = false,
                        outcome = "skipped",
                        reason = "targetSnapshotOccupiesSlot",
                        message = "Skipped backup to preserve the incoming recovery snapshot ${publishOutcome.snapshotId}.",
                        data = mapOf(
                            "reason" to "targetSnapshotOccupiesSlot",
                            "protectedSnapshotId" to publishOutcome.snapshotId,
                            "costMs" to (System.currentTimeMillis() - startMs),
                        ),
                    )
                }
                is PublishDecision.Busy -> {
                    CacheOperationResult(
                        isSuccess = false,
                        outcome = "failed",
                        reason = "snapshotBusy",
                        message = publishOutcome.message,
                        data = mapOf("reason" to "snapshotBusy", "costMs" to (System.currentTimeMillis() - startMs)),
                    )
                }
                is PublishDecision.QuotaExceeded -> {
                    val details = mutableListOf<String>().apply {
                        if (publishOutcome.deficitCount > 0) {
                            add("exceeds per-project limit (${publishOutcome.maxPerProject}) by ${publishOutcome.deficitCount}")
                        }
                        if (publishOutcome.deficitBytes > 0) {
                            add("exceeds global size limit (${formatBytes(publishOutcome.maxTotalBytes)}) by ${formatBytes(publishOutcome.deficitBytes)}")
                        }
                    }.joinToString("; ")
                    val hint = if (publishOutcome.droppableSnapshotIds.isNotEmpty()) {
                        " Run `jugg cache list --all` and `jugg cache drop <id>` (candidates: ${publishOutcome.droppableSnapshotIds.take(5).joinToString(", ")}) or raise settings."
                    } else {
                        " Raise maxCacheSnapshotsPerProject / maxCacheSnapshotSizeGiB via `jugg settings set`."
                    }
                    CacheOperationResult(
                        isSuccess = false,
                        outcome = "failed",
                        reason = "quotaExceeded",
                        message = "Cannot save snapshot because it $details. All existing snapshots were preserved.$hint",
                        data = mapOf(
                            "reason" to "quotaExceeded",
                            "deficitCount" to publishOutcome.deficitCount,
                            "deficitBytes" to publishOutcome.deficitBytes,
                            "maxSnapshotsPerProject" to publishOutcome.maxPerProject,
                            "maxTotalSizeBytes" to publishOutcome.maxTotalBytes,
                            "currentProjectCount" to publishOutcome.currentProjectCount,
                            "currentTotalSizeBytes" to publishOutcome.currentTotalBytes,
                            "requiredBytes" to publishOutcome.requiredBytes,
                            "pendingCleanupBytes" to publishOutcome.pendingCleanupBytes,
                            "droppableSnapshotIds" to publishOutcome.droppableSnapshotIds,
                            "costMs" to (System.currentTimeMillis() - startMs),
                        ),
                    )
                }
                is PublishDecision.Published -> {
                    // Delete replaced and evicted snapshot directories outside the global lock.
                    deletePendingRelativeDirs(publishOutcome.cleanupRelativeDirs)
                    val costMs = System.currentTimeMillis() - startMs
                    val evictedLabels = publishOutcome.evictedSnapshots.map { formatSnapshotLabel(it, labelMode) }
                    val evictionNote = when {
                        evictedLabels.isEmpty() -> ""
                        evictedLabels.size == 1 -> " Removed oldest snapshot: ${evictedLabels.first()}."
                        else -> {
                            val shown = evictedLabels.take(3).joinToString(", ")
                            val overflow = if (evictedLabels.size > 3) " (+${evictedLabels.size - 3} more)" else ""
                            " Removed ${evictedLabels.size} oldest snapshots: $shown$overflow."
                        }
                    }
                    CacheOperationResult(
                        isSuccess = true,
                        outcome = "saved",
                        message = "Saved snapshot ${publishOutcome.entry.id} (${publishOutcome.entry.fileCount} files, " +
                            "${formatBytes(publishOutcome.entry.logicalSizeBytes)}, ${costMs}ms).$evictionNote",
                        data = buildSaveResultData(
                            outcome = "saved",
                            entry = publishOutcome.entry,
                            replacedId = publishOutcome.replacedSnapshotId,
                            evictedSnapshots = publishOutcome.evictedSnapshots,
                            remainingSlots = publishOutcome.remainingSlots,
                            remainingBytes = publishOutcome.remainingBytes,
                            maxPerProject = publishOutcome.maxPerProject,
                            maxTotalBytes = publishOutcome.maxTotalBytes,
                            costMs = costMs,
                            reused = false,
                            labelMode = labelMode,
                        ),
                    )
                }
            }
        } finally {
            try {
                if (!published) {
                    runCatching { CompileCacheCopier.deleteTree(stagedDir) }
                }
                val orphanDir = unindexedPublishedDir
                val orphanRel = unindexedTargetRelativeDir
                if (orphanDir != null && orphanRel != null) {
                    runCatching {
                        if (resolveSafeSnapshotDir(orphanRel) == orphanDir) {
                            CompileCacheCopier.deleteTree(orphanDir)
                            pruneEmptySnapshotParents(orphanDir)
                        }
                    }
                }
            } finally {
                stagingLease.close()
                if (!Files.exists(stagedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { Files.deleteIfExists(stagingLockFile.toPath()) }
                }
            }
        }
    }

    override fun restoreSnapshot(name: String?, id: String?): CacheOperationResult {
        val startMs = System.currentTimeMillis()
        if (name != null && id != null) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "INVALID_PARAMS",
                message = "Specify either --name or --id for cache restore, not both.",
            )
        }
        val normalizedName = normalizeSnapshotName(name)
        if (name != null && normalizedName == null) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "INVALID_PARAMS",
                message = "Invalid snapshot name.",
            )
        }
        val trimmedId = id?.trim()
        if (id != null && (trimmedId.isNullOrEmpty() || !VALID_SNAPSHOT_ID.matches(trimmedId))) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "INVALID_PARAMS",
                message = "Invalid snapshot id '$id'.",
            )
        }
        val canonicalProject = canonicalProjectDir()
        val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProject) as? GitManager
        if (gitManager == null || !gitManager.hasInitGit) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "incompatible",
                message = "Current project is not inside a valid Git repository.",
            )
        }
        val currentBranch = gitManager.getCurrentBranchName()
        val initialHead = gitManager.getLastCommitHash()
        val initialSettingsRev = CompileCacheCopier.readCurrentSettingsRevisions()

        val ownProjectKey = computeProjectKey(canonicalProject, gitManager.commonGitDir)
        val readableProjectKeys = resolveReadableProjectKeys(canonicalProject, gitManager)
        val currentTarget = if (normalizedName == null && trimmedId == null) host.currentCompileTarget() else null

        // Select index entry and acquire its active lease inside the same global short lock used by drop/save.
        val leaseDecision = try {
            withGlobalResourceLock("Acquire cache snapshot lease for restore") {
                val index = readIndexStrict()
                val candidate = when {
                    trimmedId != null -> index.snapshots.firstOrNull {
                        it.id == trimmedId && it.projectKey in readableProjectKeys
                    }
                    normalizedName != null -> {
                        val slotKey = computeNamedSlotKey(normalizedName)
                        index.snapshots
                            .filter { it.projectKey in readableProjectKeys && it.slotKey == slotKey }
                            .sortedWith(
                                compareByDescending<SnapshotIndexEntry> { it.projectKey == ownProjectKey }
                                    .thenByDescending { it.savedAt },
                            )
                            .firstOrNull()
                    }
                    else -> {
                        val pool = index.snapshots.filter { entry ->
                            entry.projectKey in readableProjectKeys &&
                                entry.slotType == "default" &&
                                (currentTarget == null ||
                                    (entry.buildTarget == currentTarget.first.name && entry.compileCommand == currentTarget.second)) &&
                                ((initialHead != null && entry.headCommit == initialHead) ||
                                    (currentBranch != null && entry.branchName == currentBranch))
                        }
                        pool.sortedWith(
                            compareByDescending<SnapshotIndexEntry> { initialHead != null && it.headCommit == initialHead }
                                .thenByDescending { it.projectKey == ownProjectKey }
                                .thenByDescending { currentBranch != null && it.branchName == currentBranch }
                                .thenByDescending { it.savedAt },
                        ).firstOrNull()
                    }
                } ?: return@withGlobalResourceLock LeaseAcquisition.NotFound

                val safeDir = resolveSafeSnapshotDir(candidate.relativeDir)
                    ?: return@withGlobalResourceLock LeaseAcquisition.Invalid(
                        candidate.id,
                        "Snapshot ${candidate.id} path is invalid or unsafe.",
                    )
                val useLease = tryAcquireSnapshotUseLeaseLocked(candidate.id)
                    ?: return@withGlobalResourceLock LeaseAcquisition.Busy(candidate.id)
                LeaseAcquisition.Acquired(candidate, safeDir, useLease)
            }
        } catch (e: CorruptSnapshotIndexException) {
            logger.warn("Cannot restore snapshot because index is corrupted: ${e.message}", e)
            return indexCorruptedResult(e, startMs)
        }

        val acquired = when (leaseDecision) {
            is LeaseAcquisition.NotFound -> {
                val desc = when {
                    trimmedId != null -> "with id '$trimmedId'"
                    normalizedName != null -> "named '$normalizedName'"
                    currentBranch != null -> "for branch '$currentBranch'"
                    initialHead != null -> "for detached HEAD ${initialHead.take(8)}"
                    else -> "for current checkout"
                }
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "snapshotNotFound",
                    message = "No saved compilation cache snapshot found $desc.",
                    data = mapOf("reason" to "snapshotNotFound", "costMs" to (System.currentTimeMillis() - startMs)),
                )
            }
            is LeaseAcquisition.Busy -> {
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "snapshotBusy",
                    message = "Snapshot ${leaseDecision.snapshotId} is currently busy.",
                    data = mapOf("reason" to "snapshotBusy", "snapshotId" to leaseDecision.snapshotId),
                )
            }
            is LeaseAcquisition.Invalid -> {
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "sourceInvalid",
                    message = leaseDecision.message,
                    data = mapOf("reason" to "sourceInvalid", "snapshotId" to leaseDecision.snapshotId),
                )
            }
            is LeaseAcquisition.Acquired -> leaseDecision
        }

        val candidate = acquired.entry
        acquired.lease.use {
            val manifest = copier.readBundleManifest(acquired.bundleDir)
                ?: return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "sourceInvalid",
                    message = "Snapshot ${candidate.id} metadata is missing or damaged on disk.",
                    data = mapOf("reason" to "sourceInvalid", "snapshotId" to candidate.id),
                )
            if (manifest.contentFingerprint != candidate.contentFingerprint) {
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = "sourceInvalid",
                    message = "Snapshot ${candidate.id} manifest fingerprint does not match index.",
                    data = mapOf("reason" to "sourceInvalid", "snapshotId" to candidate.id),
                )
            }

            val importResult = copier.importBundleIntoTarget(
                bundleDir = acquired.bundleDir,
                manifest = manifest,
                targetHost = host,
                alreadyHoldsTargetLock = false,
                requireTargetEmpty = false,
                verifyBeforeCommit = {
                    val nowHead = gitManager.getLastCommitHash()
                    val nowBranch = gitManager.getCurrentBranchName()
                    val nowSettings = CompileCacheCopier.readCurrentSettingsRevisions()
                    when {
                        nowHead != initialHead || nowBranch != currentBranch ->
                            "Git HEAD or branch changed concurrently during restore; aborted without modifying active cache."
                        nowSettings != initialSettingsRev ->
                            "Global Jugg settings changed concurrently during restore; aborted without modifying active cache."
                        else -> null
                    }
                },
                postReloadValidator = null,
            )

            if (!importResult.isSuccess) {
                return CacheOperationResult(
                    isSuccess = false,
                    outcome = "failed",
                    reason = importResult.reason ?: "restoreFailed",
                    message = importResult.message,
                    data = mapOf(
                        "reason" to (importResult.reason ?: "restoreFailed"),
                        "snapshotId" to candidate.id,
                        "costMs" to (System.currentTimeMillis() - startMs),
                    ),
                )
            }

            touchLastUsedAt(candidate.id)
            val costMs = System.currentTimeMillis() - startMs
            return CacheOperationResult(
                isSuccess = true,
                outcome = "restored",
                message = "Restored snapshot ${candidate.id} (base commit ${manifest.fullBuildCommit.take(8)}, " +
                    "${manifest.fileCount} files, ${formatBytes(manifest.logicalSizeBytes)}, ${costMs}ms).",
                data = mapOf(
                    "outcome" to "restored",
                    "snapshotId" to candidate.id,
                    "name" to candidate.name,
                    "branch" to candidate.branchName,
                    "baseCommit" to manifest.fullBuildCommit,
                    "headCommit" to manifest.headCommit,
                    "fileCount" to manifest.fileCount,
                    "sizeBytes" to manifest.logicalSizeBytes,
                    "signingCredentialsStripped" to importResult.signingCredentialsStripped,
                    "forcedRecompileCount" to manifest.forcedRecompilePaths.size,
                    "costMs" to costMs,
                ),
            )
        }
    }

    override fun listSnapshots(all: Boolean): CacheOperationResult {
        val startMs = System.currentTimeMillis()
        val canonicalProject = canonicalProjectDir()
        val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProject) as? GitManager
        val projectKey = if (gitManager?.hasInitGit == true) {
            computeProjectKey(canonicalProject, gitManager.commonGitDir)
        } else {
            computeProjectKey(canonicalProject, null)
        }
        val index = try {
            readIndexStrict()
        } catch (e: CorruptSnapshotIndexException) {
            logger.warn("Cannot list snapshots because index is corrupted: ${e.message}", e)
            return indexCorruptedResult(e, startMs)
        }

        val maxPerProject = JuggSettings.maxCacheSnapshotsPerProject.coerceAtLeast(1)
        val maxTotalBytes = JuggSettings.maxCacheSnapshotSizeGiB.coerceAtLeast(1).toLong() * BYTES_PER_GIB
        val unmeasuredPending = index.pendingCleanup.filter { it !in index.pendingCleanupSizes }
        val measuredLegacySizes = measureSafePendingDirsOutsideLock(unmeasuredPending)
        val pendingCleanupBytes = computePendingCleanupBytesLocked(index, measuredLegacySizes)
        val globalTotalBytes = index.snapshots.sumOf { it.logicalSizeBytes } + pendingCleanupBytes

        val selected = if (all) {
            index.snapshots
        } else {
            index.snapshots.filter { it.projectKey == projectKey }
        }.sortedWith(
            compareByDescending<SnapshotIndexEntry> { it.lastUsedAt }
                .thenByDescending { it.savedAt },
        )

        val projectCount = index.snapshots.count { it.projectKey == projectKey }
        val items = selected.map { entry ->
            linkedMapOf<String, Any?>(
                "id" to entry.id,
                "name" to entry.name,
                "branch" to entry.branchName,
                "slotType" to entry.slotType,
                "isProtected" to false,
                "module" to entry.appModuleName,
                "variant" to entry.buildVariant,
                "buildTarget" to entry.buildTarget,
                "headCommit" to entry.headCommit,
                "fullBuildCommit" to entry.fullBuildCommit,
                "savedAt" to entry.savedAt,
                "lastUsedAt" to entry.lastUsedAt,
                "logicalSizeBytes" to entry.logicalSizeBytes,
                "fileCount" to entry.fileCount,
                "projectDir" to entry.projectDir,
                "projectExists" to File(entry.projectDir).isDirectory,
            )
        }

        val data = linkedMapOf<String, Any?>(
            "outcome" to "listed",
            "scope" to if (all) "all" else "project",
            "projectDir" to canonicalProject.path,
            "snapshots" to items,
            "count" to items.size,
            "quotas" to mapOf(
                "projectSnapshotCount" to projectCount,
                "maxSnapshotsPerProject" to maxPerProject,
                "globalTotalSizeBytes" to globalTotalBytes,
                "maxTotalSizeBytes" to maxTotalBytes,
                "pendingCleanupBytes" to pendingCleanupBytes,
            ),
        )
        return CacheOperationResult(
            isSuccess = true,
            outcome = "listed",
            message = "Found ${items.size} cache snapshot(s).",
            data = data,
        )
    }

    /**
     * Metadata-only snapshot inventory across all projects for IDE management UI.
     * Does not walk snapshot directories so callers can render the list first and compute folder sizes asynchronously.
     */
    fun loadManagedInventory(): ManagedCacheSnapshotInventory {
        val canonicalProject = canonicalProjectDir()
        val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProject) as? GitManager
        val currentProjectKey = if (gitManager?.hasInitGit == true) {
            computeProjectKey(canonicalProject, gitManager.commonGitDir)
        } else {
            computeProjectKey(canonicalProject, null)
        }
        val maxPerProject = JuggSettings.maxCacheSnapshotsPerProject.coerceAtLeast(1)
        val maxTotalGiB = JuggSettings.maxCacheSnapshotSizeGiB.coerceAtLeast(1)

        val index = try {
            readIndexStrict()
        } catch (e: CorruptSnapshotIndexException) {
            logger.warn("Cannot load managed snapshot inventory because index is corrupted: ${e.message}", e)
            return ManagedCacheSnapshotInventory(
                snapshotsRootDir = snapshotsRootDir,
                snapshots = emptyList(),
                pendingCleanupDirs = emptyList(),
                maxSnapshotsPerProject = maxPerProject,
                maxTotalSizeGiB = maxTotalGiB,
                indexError = e.message ?: "Cache snapshot index is corrupted.",
            )
        }

        val managedSnapshots = index.snapshots.map { entry ->
            ManagedCacheSnapshot(
                id = entry.id,
                projectKey = entry.projectKey,
                projectDir = entry.projectDir,
                gitCommonDir = entry.gitCommonDir,
                isCurrentProject = entry.projectKey == currentProjectKey,
                projectExists = File(entry.projectDir).isDirectory,
                name = entry.name,
                isProtected = false,
                branchName = entry.branchName,
                headCommit = entry.headCommit,
                fullBuildCommit = entry.fullBuildCommit,
                appModuleName = entry.appModuleName,
                buildVariant = entry.buildVariant,
                buildTarget = entry.buildTarget,
                compileCommand = entry.compileCommand,
                savedAt = entry.savedAt,
                lastUsedAt = entry.lastUsedAt,
                indexedSizeBytes = entry.logicalSizeBytes,
                snapshotDir = resolveSafeSnapshotDir(entry.relativeDir),
            )
        }.sortedWith(
            compareByDescending<ManagedCacheSnapshot> { it.isCurrentProject }
                .thenBy { it.projectDir }
                .thenByDescending { it.lastUsedAt }
                .thenByDescending { it.savedAt },
        )

        val pendingDirs = index.pendingCleanup.mapNotNull(::resolveSafeSnapshotDir)
        return ManagedCacheSnapshotInventory(
            snapshotsRootDir = snapshotsRootDir,
            snapshots = managedSnapshots,
            pendingCleanupDirs = pendingDirs,
            maxSnapshotsPerProject = maxPerProject,
            maxTotalSizeGiB = maxTotalGiB,
        )
    }

    /**
     * Measures the logical byte size of regular non-symlink files inside a managed directory under [snapshotsRootDir].
     * Returns `null` if the directory does not exist, is a symlink, or lies outside [snapshotsRootDir].
     */
    fun measureDirectorySizeBytes(dir: File): Long? {
        return try {
            val rootPath = snapshotsRootDir.toPath().toAbsolutePath().normalize()
            if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(rootPath)) {
                return null
            }
            val targetPath = dir.toPath().toAbsolutePath().normalize()
            if (!Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(targetPath)) {
                return null
            }
            val realRoot = rootPath.toRealPath()
            val realTarget = targetPath.toRealPath()
            if (!realTarget.startsWith(realRoot) || realTarget == realRoot) {
                return null
            }
            measureSafeTreeBytes(realTarget)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override fun dropSnapshot(id: String): CacheOperationResult {
        val trimmedId = id.trim()
        if (!VALID_SNAPSHOT_ID.matches(trimmedId)) {
            return CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "INVALID_PARAMS",
                message = "Invalid snapshot id '$id'. Use an exact immutable ID reported by `jugg cache list`.",
            )
        }

        val startMs = System.currentTimeMillis()
        val dropDecision = try {
            withGlobalResourceLock("Drop cache snapshot") {
                val index = readIndexStrict()
                val entry = index.snapshots.firstOrNull { it.id == trimmedId }
                    ?: return@withGlobalResourceLock DropDecision.NotFound
                if (isSnapshotInUseLocked(entry.id)) {
                    return@withGlobalResourceLock DropDecision.Busy
                }
                val nextSnapshots = index.snapshots.filterNot { it.id == entry.id }
                val nextPending = (index.pendingCleanup + entry.relativeDir).distinct()
                val nextPendingSizes = index.pendingCleanupSizes + (entry.relativeDir to entry.logicalSizeBytes)
                writeIndexLocked(
                    index.copy(
                        snapshots = nextSnapshots,
                        pendingCleanup = nextPending,
                        pendingCleanupSizes = nextPendingSizes,
                    ),
                )
                reclaimUnusedLockFileLocked(entry.id)
                pruneOrphanedLockFilesLocked(nextSnapshots.map { it.id }.toSet())
                DropDecision.Removed(entry)
            }
        } catch (e: CorruptSnapshotIndexException) {
            logger.warn("Cannot drop snapshot because index is corrupted: ${e.message}", e)
            return indexCorruptedResult(e, startMs)
        }

        return when (dropDecision) {
            DropDecision.NotFound -> CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "snapshotNotFound",
                message = "Snapshot '$trimmedId' was not found.",
                data = mapOf("reason" to "snapshotNotFound", "snapshotId" to trimmedId),
            )
            DropDecision.Busy -> CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "snapshotBusy",
                message = "Snapshot '$trimmedId' is currently being saved or restored.",
                data = mapOf("reason" to "snapshotBusy", "snapshotId" to trimmedId),
            )
            is DropDecision.Removed -> {
                deletePendingRelativeDirs(listOf(dropDecision.entry.relativeDir))
                val costMs = System.currentTimeMillis() - startMs
                CacheOperationResult(
                    isSuccess = true,
                    outcome = "dropped",
                    message = "Dropped snapshot ${dropDecision.entry.id} (${formatBytes(dropDecision.entry.logicalSizeBytes)}, ${costMs}ms).",
                    data = mapOf(
                        "outcome" to "dropped",
                        "snapshotId" to dropDecision.entry.id,
                        "name" to dropDecision.entry.name,
                        "branch" to dropDecision.entry.branchName,
                        "projectDir" to dropDecision.entry.projectDir,
                        "freedBytes" to dropDecision.entry.logicalSizeBytes,
                        "costMs" to costMs,
                    ),
                )
            }
        }
    }

    /**
     * Metadata-only fast candidate lookup for pre-fallback automatic recovery.
     * Never opens APKs, traverses classpaths, runs Gradle probes, or blocks normal compilation on corrupt metadata.
     */
    fun findAutoRecoveryCandidate(
        buildTarget: BuildTarget,
        compileCommand: String,
    ): SnapshotIndexEntry? {
        if (!Files.exists(indexFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            val canonicalProject = canonicalProjectDir()
            val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProject) as? GitManager
            if (gitManager == null || !gitManager.hasInitGit) return null
            val currentBranch = gitManager.getCurrentBranchName()
            val currentHead = gitManager.getLastCommitHash() ?: return null
            val currentSettingsRev = CompileCacheCopier.readCurrentSettingsRevisions()
            val ownProjectKey = computeProjectKey(canonicalProject, gitManager.commonGitDir)
            val readableProjectKeys = resolveReadableProjectKeys(canonicalProject, gitManager)

            val index = readIndexStrict()
            index.snapshots
                .asSequence()
                .filter { entry ->
                    entry.projectKey in readableProjectKeys &&
                        entry.buildTarget == buildTarget.name &&
                        entry.compileCommand == compileCommand &&
                        entry.projectInfoModelVersion == CompileCacheCopier.CURRENT_PROJECT_INFO_MODEL_VERSION &&
                        CompileCacheCopier.isSettingsRevisionCompatible(entry.settingsRevisions, currentSettingsRev) &&
                        resolveSafeSnapshotDir(entry.relativeDir) != null &&
                        (entry.headCommit == currentHead || (currentBranch != null && entry.branchName == currentBranch))
                }
                .sortedWith(
                    compareByDescending<SnapshotIndexEntry> { it.headCommit == currentHead }
                        .thenByDescending { it.projectKey == ownProjectKey }
                        .thenByDescending { currentBranch != null && it.branchName == currentBranch }
                        .thenByDescending { it.savedAt },
                )
                .firstOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Skipping auto-recovery candidate lookup due to unreadable or damaged snapshot metadata", e)
            null
        }
    }

    /**
     * Returns true when [candidate] cannot improve on the project's already-intact active baseline
     * (either it represents the exact same baseline, or it is a same-branch snapshot that does not match
     * the current HEAD and is not newer than the active baseline, e.g. after `git pull`).
     */
    internal fun isRedundantAutoRecoveryCandidate(candidate: SnapshotIndexEntry): Boolean {
        return try {
            val pathManager = host.pathManager
            if (File(pathManager.juggRootDir, ".dirty").exists()) return false
            val compileContextDb = CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger)
            if (compileContextDb.isLastFullCompileFailed || !compileContextDb.hasBeenFullCompiled) return false
            val fullBuildInfo = compileContextDb.getFullBuildInfoFromDb() ?: return false
            if (fullBuildInfo.buildTarget.name != candidate.buildTarget ||
                fullBuildInfo.compileCommand != candidate.compileCommand
            ) {
                return false
            }
            val currentSettingsRevisions = CompileCacheCopier.readCurrentSettingsRevisions()
            if (!CompileCacheCopier.isSettingsRevisionCompatible(
                    CompileCacheCopier.readAppliedSettingsRevisions(pathManager),
                    currentSettingsRevisions,
                )
            ) {
                return false
            }
            if (!pathManager.gradleProjectInfoFile.isFile) return false
            val compileContextInfo = compileContextDb.readCompileContextReadOnly() ?: return false
            val hasModuleOutput = compileContextInfo.moduleBuildPathInfos.values.any { info ->
                info.allBuildPaths.any { it.isFile || (it.isDirectory && it.list()?.isNotEmpty() == true) }
            }
            if (!hasModuleOutput) return false

            val canonicalProject = canonicalProjectDir()
            val historyDb = DeployHistoryDb(
                projectDir = canonicalProject,
                dbDir = pathManager.deployHistoryDbDir,
                fileChangesHandler = FileChangesHandler(canonicalProject, pathManager.juggRootDir, logger),
                logger = logger,
            )
            val deployHistoryData = historyDb.readDeployHistoryDataReadOnly() ?: return false
            val activeFullCommit = deployHistoryData.fullCompileGitCommitHash?.takeIf { it.isNotBlank() } ?: return false
            if (!deployHistoryData.hasValidGitHistory) return false

            // 1. Exact same baseline (identical full build + build_files + settings): restoring it is a no-op.
            val activeBaselineKey = computeActiveBaselineStateKey(
                compileCommand = fullBuildInfo.compileCommand,
                buildTarget = fullBuildInfo.buildTarget.name,
                fullBuildCreatedAt = fullBuildInfo.createdAt,
                fullCompileGitCommitHash = activeFullCommit,
                buildFilesDir = File(pathManager.deployHistoryDbDir, "build_files"),
                settingsRevisions = currentSettingsRevisions,
            )
            val candidateBaselineKey = candidate.baselineStateKey ?: resolveSafeSnapshotDir(candidate.relativeDir)
                ?.let { File(it, "manifest.json") }
                ?.takeIf { it.isFile }
                ?.let { readBaselineStateKeyFromManifest(it) }
            if (candidateBaselineKey != null && candidateBaselineKey == activeBaselineKey) {
                return true
            }

            // 2. Same branch as active baseline (e.g. `git pull` / `git pull --rebase` moving HEAD forward):
            //    skip snapshots that do not match the current HEAD when they belong to this checkout itself,
            //    share the same full-build commit, or were built no later than the intact active baseline.
            val gitManager = GitManager.createGitManagerAndTrySearchParent(canonicalProject) as? GitManager
                ?: return false
            if (!gitManager.hasInitGit) return false
            val ownProjectKey = computeProjectKey(canonicalProject, gitManager.commonGitDir)
            val currentBranch = gitManager.getCurrentBranchName()
            val currentHead = gitManager.getLastCommitHash()
            val activeBranch = deployHistoryData.gitBranch?.takeIf { it.isNotBlank() }
            val isSameBranch = activeBranch != null &&
                currentBranch != null &&
                activeBranch == currentBranch &&
                candidate.branchName == currentBranch
            if (isSameBranch &&
                currentHead != null &&
                candidate.headCommit != currentHead &&
                candidate.fullBuildCommit != currentHead
            ) {
                if (candidate.projectKey == ownProjectKey ||
                    candidate.fullBuildCommit == activeFullCommit ||
                    candidate.savedAt <= fullBuildInfo.createdAt
                ) {
                    return true
                }
                val candidateBuildCreatedAt = resolveSafeSnapshotDir(candidate.relativeDir)
                    ?.let { copier.readBundleManifest(it)?.fullBuildCreatedAt }
                if (candidateBuildCreatedAt != null && candidateBuildCreatedAt <= fullBuildInfo.createdAt) {
                    return true
                }
            }
            // Legacy active baseline without gitBranch: skip own same-branch snapshot from the same base commit.
            if (activeBranch == null &&
                currentBranch != null &&
                candidate.branchName == currentBranch &&
                candidate.projectKey == ownProjectKey &&
                candidate.fullBuildCommit == activeFullCommit &&
                currentHead != null &&
                candidate.headCommit != currentHead
            ) {
                return true
            }

            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Unable to determine whether auto-recovery candidate ${candidate.id} is redundant", e)
            false
        }
    }

    /**
     * Fast, silent, metadata-only compatibility check run before showing the modal "Restoring Jugg cache" UI.
     * Avoids walking tens of thousands of bundle files or copying artifacts when the snapshot is already
     * incompatible with the current checkout (e.g., deleted/renamed inputs or diverged build files after `git pull`).
     *
     * Returns `null` when the candidate is compatible and worth restoring, or a human-readable rejection reason.
     */
    internal fun preflightAutoRecovery(
        candidate: SnapshotIndexEntry,
        allowChangedBuildFiles: Boolean = false,
    ): String? {
        val leaseDecision = try {
            withGlobalResourceLock("Preflight auto-recovery snapshot lease") {
                val index = readIndexStrict()
                val matched = index.snapshots.firstOrNull { isSameSnapshotIdentity(it, candidate) }
                    ?: return@withGlobalResourceLock LeaseAcquisition.NotFound
                val safeDir = resolveSafeSnapshotDir(matched.relativeDir)
                    ?: return@withGlobalResourceLock LeaseAcquisition.Invalid(
                        matched.id,
                        "Snapshot ${matched.id} path is invalid or unsafe.",
                    )
                val useLease = tryAcquireSnapshotUseLeaseLocked(matched.id)
                    ?: return@withGlobalResourceLock LeaseAcquisition.Busy(matched.id)
                LeaseAcquisition.Acquired(matched, safeDir, useLease)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Preflight auto-recovery lease acquisition failed for ${candidate.id}", e)
            return null
        }

        val acquired = when (leaseDecision) {
            is LeaseAcquisition.NotFound -> return "Snapshot ${candidate.id} is no longer present in index."
            is LeaseAcquisition.Busy -> return "Snapshot ${candidate.id} is busy."
            is LeaseAcquisition.Invalid -> return leaseDecision.message
            is LeaseAcquisition.Acquired -> leaseDecision
        }

        return acquired.lease.use {
            try {
                val bundleDir = acquired.bundleDir
                val manifest = copier.readBundleManifest(bundleDir)
                    ?: return@use "Snapshot ${candidate.id} manifest is missing or damaged."
                if (manifest.contentFingerprint != acquired.entry.contentFingerprint) {
                    return@use "Snapshot ${candidate.id} manifest fingerprint does not match index."
                }
                if (manifest.formatVersion != CompileCacheCopier.BUNDLE_FORMAT_VERSION && manifest.formatVersion != 1) {
                    return@use "Unsupported cache bundle format version: ${manifest.formatVersion}"
                }
                if (manifest.projectInfoModelVersion != CompileCacheCopier.CURRENT_PROJECT_INFO_MODEL_VERSION) {
                    return@use "Cache model version (${manifest.projectInfoModelVersion}) does not match current Jugg model version."
                }
                val currentSettings = CompileCacheCopier.readCurrentSettingsRevisions()
                if (!CompileCacheCopier.isSettingsRevisionCompatible(manifest.settingsRevisions, currentSettings)) {
                    return@use "Cache baseline was created before an incompatible global Jugg setting change."
                }

                val targetProjectDir = canonicalProjectDir()
                val targetPathManager = host.pathManager
                val targetGitManager = GitManager.createGitManagerAndTrySearchParent(targetProjectDir) as? GitManager
                    ?: return@use "Target project is not inside a valid Git repository."
                if (!targetGitManager.hasInitGit) {
                    return@use "Target project is not inside a valid Git repository."
                }
                val currentHead = targetGitManager.getLastCommitHash()
                    ?: return@use "Target Git repository has no resolvable HEAD commit."
                val currentBranch = targetGitManager.getCurrentBranchName()
                val matchesCheckout = acquired.entry.headCommit == currentHead ||
                    (currentBranch != null && acquired.entry.branchName == currentBranch)
                if (!matchesCheckout) {
                    return@use "Git HEAD or branch no longer matches snapshot ${candidate.id}."
                }
                if (!targetGitManager.isCommitResolvable(manifest.fullBuildCommit)) {
                    return@use "Cache base commit ${manifest.fullBuildCommit.take(8)} is not resolvable in target Git repository."
                }

                val bundlePrimaryInfo = ProjectInfoSerializer(File(bundleDir, "project_infos/gradle_project_infos.json"), logger)
                    .loadPreservingFile(isSkipVersionCheck = false)
                    ?: return@use "Bundle gradle_project_infos.json could not be loaded."
                val logicalProjectRoot = File(LOGICAL_PROJECT_ROOT)
                val logicalJuggRoot = File(LOGICAL_JUGG_ROOT)
                val targetClasspathRoot = targetPathManager.localClasspathStoragePathManager.classpathDir
                val relocatedPrimary = relocatePreflightProjectInfo(
                    projectInfo = bundlePrimaryInfo,
                    manifest = manifest,
                    logicalProjectRoot = logicalProjectRoot,
                    logicalJuggRoot = logicalJuggRoot,
                    targetProjectDir = targetProjectDir,
                    targetPathManager = targetPathManager,
                    targetClasspathRoot = targetClasspathRoot,
                )
                val allRelocatedModules = linkedMapOf<String, ModuleInfo>().apply {
                    putAll(relocatedPrimary.modules)
                }
                for (fileName in manifest.includedBuildSnapshotNames) {
                    val incFile = File(bundleDir, "project_infos/$fileName")
                    val incInfo = ProjectInfoSerializer(incFile, logger).loadPreservingFile(isSkipVersionCheck = false)
                        ?: return@use "Bundle included-build snapshot $fileName could not be loaded."
                    val relocatedInc = relocatePreflightProjectInfo(
                        projectInfo = incInfo,
                        manifest = manifest,
                        logicalProjectRoot = logicalProjectRoot,
                        logicalJuggRoot = logicalJuggRoot,
                        targetProjectDir = targetProjectDir,
                        targetPathManager = targetPathManager,
                        targetClasspathRoot = targetClasspathRoot,
                    )
                    relocatedInc.modules.forEach { (k, v) -> allRelocatedModules.putIfAbsent(k, v) }
                }

                val mergedForDepCheck = JuggProjectInfo(allRelocatedModules, relocatedPrimary.agpR8Classpath)
                if (mergedForDepCheck.hasMissingDependencies("cache-preflight", logger)) {
                    return@use "Some required library dependencies referenced by the cache do not exist locally."
                }

                val bundleHistory = gson.fromJson(
                    File(bundleDir, "deploy_history.json").readText(Charsets.UTF_8),
                    DeployHistoryData::class.java,
                ) ?: return@use "Bundle deploy_history.json is unreadable."

                checkPreflightResidualOrDeletedInputs(
                    targetProjectDir = targetProjectDir,
                    targetGitManager = targetGitManager,
                    targetHead = currentHead,
                    manifest = manifest,
                    bundleHistory = bundleHistory,
                    allRelocatedModules = allRelocatedModules,
                )?.let { return@use it }

                val hasStashedBuildFiles = File(bundleDir, "build_files").listFiles()?.isNotEmpty() == true
                if (!allowChangedBuildFiles && !hasStashedBuildFiles) {
                    checkPreflightChangedBuildFiles(
                        targetProjectDir = targetProjectDir,
                        targetPathManager = targetPathManager,
                        targetGitManager = targetGitManager,
                        targetHead = currentHead,
                        manifest = manifest,
                        allRelocatedModules = allRelocatedModules,
                    )?.let { return@use it }
                }

                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.debug("Preflight auto-recovery encountered an error for ${candidate.id}; deferring to full recovery", e)
                null
            }
        }
    }

    private fun relocatePreflightProjectInfo(
        projectInfo: JuggProjectInfo,
        manifest: CacheBundleManifest,
        logicalProjectRoot: File,
        logicalJuggRoot: File,
        targetProjectDir: File,
        targetPathManager: JuggPathManager,
        targetClasspathRoot: File,
    ): JuggProjectInfo {
        return ProjectInfoRelocator.relocate(
            projectInfo = projectInfo,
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
        ).projectInfo
    }

    private fun checkPreflightResidualOrDeletedInputs(
        targetProjectDir: File,
        targetGitManager: GitManager,
        targetHead: String,
        manifest: CacheBundleManifest,
        bundleHistory: DeployHistoryData,
        allRelocatedModules: Map<String, ModuleInfo>,
    ): String? {
        val isAppOnlyTarget = manifest.buildTarget == BuildTarget.APP.name
        val activeModules = if (isAppOnlyTarget) {
            allRelocatedModules.values.filterNot { it.isAndroidTestModule }
        } else {
            allRelocatedModules.values
        }
        val activeModuleRoots = activeModules.map { it.moduleRootDir }
        val excludedBuildDirs = collectPreflightExcludedBuildDirs(targetProjectDir, allRelocatedModules.values)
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

        fun isBuildConfigInput(file: File): Boolean {
            val name = file.name.lowercase(Locale.ROOT)
            if (name.endsWith(".gradle") || name.endsWith(".gradle.kts") ||
                name.endsWith(".aidl") || name.endsWith(".jar") || name.endsWith(".aar") ||
                name.endsWith(".versions.toml") || name == "gradle.properties" || name == "local.properties"
            ) {
                return true
            }
            val rel = runCatching { file.relativeTo(targetProjectDir).invariantSeparatorsPath }.getOrNull() ?: return false
            return (rel.startsWith("buildSrc/") || rel.startsWith("gradle/")) &&
                file.extension.lowercase(Locale.ROOT) in setOf("kt", "java", "gradle", "kts", "toml", "properties")
        }

        fun isCompilableProjectInput(file: File): Boolean {
            if (excludedBuildDirs.any { file.isSameOrChild(it) }) return false
            if (isAppOnlyTarget && isAndroidTestPath(file, targetProjectDir)) return false
            if (manifestFiles.any { file.isSameOrChild(it) }) return true
            if (file.name == "AndroidManifest.xml" && activeModuleRoots.any { file.isSameOrChild(it) }) return true
            if (compilableDirs.any { file.isSameOrChild(it) }) return true
            if (file.extension.lowercase(Locale.ROOT) == "so" && file.parentFile?.name in ABI_FOLDERS) return true
            return isBuildConfigInput(file)
        }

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
            logger.debug("Cannot verify deleted cache inputs during preflight", e)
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

    private fun checkPreflightChangedBuildFiles(
        targetProjectDir: File,
        targetPathManager: JuggPathManager,
        targetGitManager: GitManager,
        targetHead: String,
        manifest: CacheBundleManifest,
        allRelocatedModules: Map<String, ModuleInfo>,
    ): String? {
        val excludedDirs = collectPreflightExcludedBuildDirs(targetProjectDir, allRelocatedModules.values) +
            listOf(targetPathManager.stableGradleDir, targetPathManager.juggRootDir)
        val buildMatcher = FileMatcher().apply { init(targetProjectDir, PREFLIGHT_BUILD_FILE_RULES) }
        val candidates = linkedSetOf<File>()
        if (manifest.fullBuildCommit != targetHead) {
            candidates += targetGitManager.getChangedFiles(manifest.fullBuildCommit, targetHead)
        }
        candidates += targetGitManager.getUncommittedFiles()
        val matchedBuildFiles = candidates.filter { file ->
            file.isFile &&
                excludedDirs.none { file.isSameOrChild(it) } &&
                buildMatcher.isMatch(file)
        }
        if (matchedBuildFiles.isEmpty()) return null
        val reallyChanged = targetGitManager.filterChangedFiles(manifest.fullBuildCommit, matchedBuildFiles)
        if (reallyChanged.isNotEmpty()) {
            val samples = reallyChanged.take(3).map { it.relativeToOrSelf(targetProjectDir).path }
            return "Build files changed relative to snapshot base commit: ${samples.joinToString(", ")}"
        }
        return null
    }

    private fun collectPreflightExcludedBuildDirs(
        targetProjectDir: File,
        modules: Collection<ModuleInfo>,
    ): List<File> {
        return modules.flatMap { m ->
            val relBuild = m.buildPathInfo.buildDirRelativePath
            val localBuild = if (relBuild.isNotEmpty()) File(m.moduleRootDir, relBuild) else File(m.moduleRootDir, "build")
            listOf(localBuild, File(m.moduleRootDir, "build"))
        } + File(targetProjectDir, "build")
    }

    private fun isAndroidTestPath(file: File, projectRoot: File): Boolean {
        val rel = runCatching { file.relativeTo(projectRoot).invariantSeparatorsPath }
            .getOrElse { file.invariantSeparatorsPath }
        return rel == "src/androidTest" ||
            rel.startsWith("src/androidTest/") ||
            rel.contains("/src/androidTest/") ||
            rel.endsWith("/src/androidTest")
    }

    /**
     * Attempts a single transactional auto-recovery from [candidate] inside the caller's project write transaction.
     *
     * Treats corrupt metadata or damaged candidate bundles as a miss without blocking normal compilation.
     * Any rollback failure exception thrown by [CompileCacheCopier.importBundleIntoTarget] propagates to the caller.
     */
    fun tryAutoRecover(
        candidate: SnapshotIndexEntry,
        progress: CacheProgressReporter = CacheProgressReporter.NOOP,
        postReloadValidator: () -> Boolean,
    ): AutoRecoveryResult {
        val startMs = System.currentTimeMillis()

        // Recheck candidate identity in index and acquire active lease inside the same global short lock used by drop/save.
        val leaseDecision = try {
            withGlobalResourceLock("Acquire auto-recovery snapshot lease") {
                val index = readIndexStrict()
                val matched = index.snapshots.firstOrNull { isSameSnapshotIdentity(it, candidate) }
                    ?: return@withGlobalResourceLock LeaseAcquisition.NotFound
                val safeDir = resolveSafeSnapshotDir(matched.relativeDir)
                    ?: return@withGlobalResourceLock LeaseAcquisition.Invalid(
                        matched.id,
                        "Snapshot ${matched.id} path is invalid or unsafe.",
                    )
                val useLease = tryAcquireSnapshotUseLeaseLocked(matched.id)
                    ?: return@withGlobalResourceLock LeaseAcquisition.Busy(matched.id)
                LeaseAcquisition.Acquired(matched, safeDir, useLease)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Skipping auto-recovery for snapshot ${candidate.id} because snapshot metadata is unreadable", e)
            return AutoRecoveryResult(
                isRecovered = false,
                snapshotId = candidate.id,
                costMs = System.currentTimeMillis() - startMs,
                failureReason = "Snapshot metadata is unreadable or corrupted: ${e.message}",
            )
        }

        val acquired = when (leaseDecision) {
            is LeaseAcquisition.NotFound -> return AutoRecoveryResult(
                isRecovered = false,
                snapshotId = candidate.id,
                costMs = System.currentTimeMillis() - startMs,
                failureReason = "Snapshot ${candidate.id} is no longer present in index.",
            )
            is LeaseAcquisition.Busy -> return AutoRecoveryResult(
                isRecovered = false,
                snapshotId = candidate.id,
                costMs = System.currentTimeMillis() - startMs,
                failureReason = "Snapshot ${candidate.id} is busy.",
            )
            is LeaseAcquisition.Invalid -> return AutoRecoveryResult(
                isRecovered = false,
                snapshotId = candidate.id,
                costMs = System.currentTimeMillis() - startMs,
                failureReason = leaseDecision.message,
            )
            is LeaseAcquisition.Acquired -> leaseDecision
        }

        acquired.lease.use {
            val manifest = try {
                copier.readBundleManifest(acquired.bundleDir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Auto-recovery snapshot ${candidate.id} manifest read failed", e)
                null
            } ?: return AutoRecoveryResult(
                isRecovered = false,
                snapshotId = candidate.id,
                costMs = System.currentTimeMillis() - startMs,
                failureReason = "Snapshot ${candidate.id} manifest is missing or damaged.",
            )

            if (manifest.contentFingerprint != acquired.entry.contentFingerprint) {
                return AutoRecoveryResult(
                    isRecovered = false,
                    snapshotId = candidate.id,
                    costMs = System.currentTimeMillis() - startMs,
                    failureReason = "Snapshot ${candidate.id} manifest fingerprint does not match index.",
                )
            }

            // Capture target checkout's own HEAD, branch, and settings before import to detect concurrent changes.
            val targetProject = canonicalProjectDir()
            val initialGit = GitManager.createGitManagerAndTrySearchParent(targetProject) as? GitManager
            val initialTargetHead = initialGit?.getLastCommitHash()
            val initialTargetBranch = initialGit?.getCurrentBranchName()
            val initialTargetSettings = CompileCacheCopier.readCurrentSettingsRevisions()
            val stillMatchesCheckout = initialTargetHead != null &&
                (acquired.entry.headCommit == initialTargetHead ||
                    (initialTargetBranch != null && acquired.entry.branchName == initialTargetBranch)) &&
                CompileCacheCopier.isSettingsRevisionCompatible(acquired.entry.settingsRevisions, initialTargetSettings)
            if (!stillMatchesCheckout) {
                return AutoRecoveryResult(
                    isRecovered = false,
                    snapshotId = candidate.id,
                    costMs = System.currentTimeMillis() - startMs,
                    failureReason = "Git HEAD, branch, or global settings changed before auto-recovery started.",
                )
            }

            // Do not catch exceptions here: rollback failures from importBundleIntoTarget must propagate to the caller.
            val importResult = copier.importBundleIntoTarget(
                bundleDir = acquired.bundleDir,
                manifest = manifest,
                targetHost = host,
                alreadyHoldsTargetLock = true,
                requireTargetEmpty = false,
                verifyBeforeCommit = {
                    val git = GitManager.createGitManagerAndTrySearchParent(targetProject) as? GitManager
                    val nowHead = git?.getLastCommitHash()
                    val nowBranch = git?.getCurrentBranchName()
                    val nowSettings = CompileCacheCopier.readCurrentSettingsRevisions()
                    when {
                        nowHead != initialTargetHead || nowBranch != initialTargetBranch ->
                            "Git HEAD or branch changed concurrently during recovery."
                        nowSettings != initialTargetSettings ->
                            "Global Jugg settings changed concurrently during recovery."
                        else -> null
                    }
                },
                postReloadValidator = postReloadValidator,
                progress = progress,
            )
            val costMs = System.currentTimeMillis() - startMs
            if (!importResult.isSuccess) {
                return AutoRecoveryResult(
                    isRecovered = false,
                    snapshotId = candidate.id,
                    costMs = costMs,
                    failureReason = importResult.message,
                )
            }
            touchLastUsedAt(acquired.entry.id)
            return AutoRecoveryResult(
                isRecovered = true,
                snapshotId = acquired.entry.id,
                costMs = costMs,
            )
        }
    }

    private fun touchLastUsedAt(snapshotId: String) {
        runCatching {
            withGlobalResourceLock("Update cache snapshot lastUsedAt") {
                val index = readIndexStrict()
                if (index.snapshots.none { it.id == snapshotId }) return@withGlobalResourceLock
                val now = System.currentTimeMillis()
                val updated = index.snapshots.map { entry ->
                    if (entry.id == snapshotId) entry.copy(lastUsedAt = now) else entry
                }
                writeIndexLocked(index.copy(snapshots = updated))
            }
        }.onFailure { e ->
            logger.debug("Failed to update lastUsedAt for snapshot $snapshotId", e)
        }
    }

    /**
     * Cleans up leaked staging directories and unindexed orphan snapshots outside the global lock,
     * registering confirmed orphans briefly under the global lock before deleting them outside it.
     */
    private fun cleanupMaintenanceOutsideLock() {
        runCatching { cleanupLeakedStagingBestEffort() }
            .onFailure { e -> logger.debug("Best-effort staging cleanup failed", e) }
        runCatching { sweepUnindexedOrphansAndRetryPendingCleanupBestEffort() }
            .onFailure { e -> logger.debug("Best-effort orphan/pending snapshot cleanup failed", e) }
    }

    private fun cleanupLeakedStagingBestEffort() {
        val rootPath = stagingRootDir.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(rootPath)) return
        val children = stagingRootDir.listFiles() ?: return
        for (child in children) {
            val childPath = child.toPath()
            if (Files.isSymbolicLink(childPath)) continue
            val name = child.name
            if (Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS) && VALID_STAGING_ID.matches(name)) {
                val lease = tryAcquireExclusiveStagingLease(name) ?: continue
                try {
                    CompileCacheCopier.deleteTree(child)
                } finally {
                    lease.close()
                    if (!Files.exists(childPath, LinkOption.NOFOLLOW_LINKS)) {
                        runCatching { Files.deleteIfExists(stagingLockFileFor(name).toPath()) }
                    }
                }
            }
        }
        // Reclaim leftover staging lock files whose staging directory no longer exists and are unheld.
        val remaining = stagingRootDir.listFiles() ?: return
        for (child in remaining) {
            val childPath = child.toPath()
            val name = child.name
            if (Files.isSymbolicLink(childPath) || !name.endsWith(".lock")) continue
            val stagingId = name.removeSuffix(".lock")
            if (!VALID_STAGING_ID.matches(stagingId)) continue
            val dirPath = File(stagingRootDir, stagingId).toPath()
            if (Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) continue
            val lease = tryAcquireExclusiveStagingLease(stagingId) ?: continue
            lease.close()
            if (!Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.deleteIfExists(childPath) }
            }
        }
    }

    private fun sweepUnindexedOrphansAndRetryPendingCleanupBestEffort() {
        val initialIndex = try {
            readIndexStrict()
        } catch (_: CorruptSnapshotIndexException) {
            // Never sweep or delete snapshot directories when index.json is corrupt.
            return
        }

        val knownDirs = initialIndex.snapshots.map { it.relativeDir }.toSet() + initialIndex.pendingCleanup.toSet()
        val suspectedOrphans = scanThreeLevelSnapshotSkeletonOutsideLock().filter { it !in knownDirs }
        if (suspectedOrphans.isNotEmpty()) {
            val orphanSizes = measureSafePendingDirsOutsideLock(suspectedOrphans)
            val registered = try {
                withGlobalResourceLock("Register unindexed orphan snapshots") {
                    val lockedIndex = readIndexStrict()
                    val activeRelativeDirs = lockedIndex.snapshots.map { it.relativeDir }.toSet()
                    val pendingSet = lockedIndex.pendingCleanup.toSet()
                    val confirmed = mutableListOf<String>()
                    val confirmedIds = mutableListOf<String>()
                    for (rel in suspectedOrphans) {
                        if (rel in activeRelativeDirs || rel in pendingSet) continue
                        val snapId = rel.substringAfterLast('/')
                        if (!VALID_SNAPSHOT_ID.matches(snapId)) continue
                        if (isSnapshotInUseLocked(snapId)) continue
                        val safeDir = resolveSafeSnapshotDir(rel) ?: continue
                        if (!Files.exists(safeDir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                        confirmed += rel
                        confirmedIds += snapId
                    }
                    if (confirmed.isNotEmpty()) {
                        val nextPending = (lockedIndex.pendingCleanup + confirmed).distinct()
                        val nextSizes = linkedMapOf<String, Long>().apply {
                            putAll(lockedIndex.pendingCleanupSizes)
                            for (rel in confirmed) {
                                orphanSizes[rel]?.let { put(rel, it) }
                            }
                        }
                        writeIndexLocked(
                            lockedIndex.copy(
                                pendingCleanup = nextPending,
                                pendingCleanupSizes = nextSizes,
                            ),
                        )
                        confirmedIds.forEach { reclaimUnusedLockFileLocked(it) }
                    }
                    confirmed
                }
            } catch (_: CorruptSnapshotIndexException) {
                return
            }
            if (registered.isNotEmpty()) {
                logger.info("Registered ${registered.size} unindexed orphan cache snapshot(s) for cleanup.")
            }
        }

        val currentPending = try {
            readIndexStrict().pendingCleanup
        } catch (_: CorruptSnapshotIndexException) {
            return
        }
        if (currentPending.isNotEmpty()) {
            deletePendingRelativeDirs(currentPending)
        }
    }

    /**
     * Scans only the shallow 3-level `<projectKey>/<slotKey>/<snapshotId>` skeleton under [snapshotsRootDir]
     * without descending into snapshot payload trees or following symbolic links.
     */
    private fun scanThreeLevelSnapshotSkeletonOutsideLock(): List<String> {
        val rootPath = snapshotsRootDir.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(rootPath)) {
            return emptyList()
        }
        val result = mutableListOf<String>()
        val projectDirs = snapshotsRootDir.listFiles() ?: return emptyList()
        for (projDir in projectDirs) {
            val projName = projDir.name
            if (projName in RESERVED_ROOT_ENTRIES || !isSafeSegment(projName)) continue
            val projPath = projDir.toPath()
            if (!Files.isDirectory(projPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(projPath)) continue
            val slotDirs = projDir.listFiles() ?: continue
            for (slotDir in slotDirs) {
                val slotName = slotDir.name
                if (!isSafeSegment(slotName)) continue
                val slotPath = slotDir.toPath()
                if (!Files.isDirectory(slotPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(slotPath)) continue
                val snapDirs = slotDir.listFiles() ?: continue
                for (snapDir in snapDirs) {
                    val snapName = snapDir.name
                    if (!VALID_SNAPSHOT_ID.matches(snapName)) continue
                    val snapPath = snapDir.toPath()
                    if (!Files.isDirectory(snapPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(snapPath)) continue
                    val rel = "$projName/$slotName/$snapName"
                    if (isSafeSnapshotRelativeDir(rel)) {
                        result += rel
                    }
                }
            }
        }
        return result
    }

    private fun deletePendingRelativeDirs(relativeDirs: List<String>) {
        if (relativeDirs.isEmpty()) return
        val eligible = filterDeletablePendingRelativeDirs(relativeDirs)
        if (eligible.isEmpty()) return
        val deleted = mutableSetOf<String>()
        for (rel in eligible) {
            if (deleteSafeSnapshotDir(rel)) {
                deleted += rel
            }
        }
        if (deleted.isEmpty()) return
        runCatching {
            withGlobalResourceLock("Prune cleaned cache snapshot paths") {
                val index = readIndexStrict()
                val remaining = index.pendingCleanup.filterNot { it in deleted }
                val remainingSet = remaining.toSet()
                val remainingSizes = index.pendingCleanupSizes.filterKeys { it in remainingSet }
                if (remaining.size != index.pendingCleanup.size ||
                    remainingSizes.size != index.pendingCleanupSizes.size
                ) {
                    writeIndexLocked(
                        index.copy(
                            pendingCleanup = remaining,
                            pendingCleanupSizes = remainingSizes,
                        ),
                    )
                }
                pruneOrphanedLockFilesLocked(index.snapshots.map { it.id }.toSet())
            }
        }.onFailure { e ->
            logger.debug("Failed to prune pending cleanup list", e)
        }
    }

    private fun filterDeletablePendingRelativeDirs(relativeDirs: List<String>): List<String> {
        return runCatching {
            withGlobalResourceLock("Check pending snapshot deletion leases") {
                val index = readIndexStrict()
                val liveDirs = index.snapshots.mapTo(HashSet()) { it.relativeDir }
                relativeDirs.filter { rel ->
                    if (rel in liveDirs) return@filter false
                    val snapshotId = File(rel).name
                    if (VALID_SNAPSHOT_ID.matches(snapshotId) && isSnapshotInUseLocked(snapshotId)) {
                        return@filter false
                    }
                    true
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun resolveReadableProjectKeys(canonicalProject: File, gitManager: GitManager): LinkedHashSet<String> {
        val keys = LinkedHashSet<String>()
        keys += computeProjectKey(canonicalProject, gitManager.commonGitDir)
        val gitRootPath = runCatching { gitManager.rootDir.canonicalFile.toPath() }
            .getOrElse { gitManager.rootDir.absoluteFile.normalize().toPath() }
        val projectPath = canonicalProject.toPath()
        val relativeProjectPath = if (projectPath.startsWith(gitRootPath)) {
            gitRootPath.relativize(projectPath).toString().replace('\\', '/')
        } else {
            ""
        }
        for (sibling in gitManager.listSiblingWorktrees()) {
            val siblingProjectDir = if (relativeProjectPath.isEmpty()) {
                sibling.rootDir
            } else {
                File(sibling.rootDir, relativeProjectPath)
            }
            if (!siblingProjectDir.isDirectory) continue
            val canonicalSibling = runCatching { siblingProjectDir.canonicalFile }
                .getOrElse { siblingProjectDir.absoluteFile.normalize() }
            val siblingGit = GitManager.createGitManagerAndTrySearchParent(canonicalSibling) as? GitManager
            if (siblingGit?.hasInitGit == true) {
                keys += computeProjectKey(canonicalSibling, siblingGit.commonGitDir)
            }
        }
        return keys
    }

    private fun tryCopyFromSourceSnapshot(
        sourceDir: File,
        fallbackReason: String,
        startMs: Long,
    ): CacheOperationResult? {
        if (!Files.exists(indexFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val canonicalSource = runCatching { sourceDir.canonicalFile }
            .getOrElse { sourceDir.absoluteFile.normalize() }
        if (!CompileCacheCopier.isGradleProjectDir(canonicalSource)) return null
        val sourceGit = GitManager.createGitManagerAndTrySearchParent(canonicalSource) as? GitManager
        if (sourceGit == null || !sourceGit.hasInitGit) return null
        val sourceProjectKey = computeProjectKey(canonicalSource, sourceGit.commonGitDir)

        val targetProject = canonicalProjectDir()
        if (!CompileCacheCopier.isGradleProjectDir(targetProject)) return null
        val sourcePathManager = JuggPathManager(canonicalSource)
        if (canonicalSource == targetProject ||
            canonicalSource.isSameOrChild(targetProject) ||
            targetProject.isSameOrChild(canonicalSource) ||
            sourcePathManager.juggRootDir.isSameOrChild(host.pathManager.juggRootDir) ||
            host.pathManager.juggRootDir.isSameOrChild(sourcePathManager.juggRootDir)
        ) {
            return null
        }
        val targetGit = GitManager.createGitManagerAndTrySearchParent(targetProject) as? GitManager
        val targetHead = targetGit?.getLastCommitHash()
        val targetBranch = targetGit?.getCurrentBranchName()
        val currentTarget = host.currentCompileTarget()
        val currentSettingsRev = CompileCacheCopier.readCurrentSettingsRevisions()

        val candidates = try {
            val index = readIndexStrict()
            index.snapshots
                .filter { entry ->
                    entry.projectKey == sourceProjectKey &&
                        entry.projectInfoModelVersion == CompileCacheCopier.CURRENT_PROJECT_INFO_MODEL_VERSION &&
                        CompileCacheCopier.isSettingsRevisionCompatible(entry.settingsRevisions, currentSettingsRev) &&
                        resolveSafeSnapshotDir(entry.relativeDir) != null &&
                        (currentTarget == null ||
                            (entry.buildTarget == currentTarget.first.name && entry.compileCommand == currentTarget.second))
                }
                .sortedWith(
                    compareByDescending<SnapshotIndexEntry> { targetHead != null && it.headCommit == targetHead }
                        .thenByDescending { targetBranch != null && it.branchName == targetBranch }
                        .thenByDescending { it.savedAt },
                )
        } catch (e: Exception) {
            logger.debug("Skipping source snapshot fallback due to unreadable snapshot index: ${e.message}")
            return null
        }

        for (candidate in candidates) {
            val leaseDecision = try {
                withGlobalResourceLock("Acquire source snapshot lease for cache copy fallback") {
                    val index = readIndexStrict()
                    val matched = index.snapshots.firstOrNull { isSameSnapshotIdentity(it, candidate) }
                        ?: return@withGlobalResourceLock LeaseAcquisition.NotFound
                    val safeDir = resolveSafeSnapshotDir(matched.relativeDir)
                        ?: return@withGlobalResourceLock LeaseAcquisition.Invalid(matched.id, "Unsafe snapshot path.")
                    val useLease = tryAcquireSnapshotUseLeaseLocked(matched.id)
                        ?: return@withGlobalResourceLock LeaseAcquisition.Busy(matched.id)
                    LeaseAcquisition.Acquired(matched, safeDir, useLease)
                }
            } catch (_: Exception) {
                continue
            }
            val acquired = leaseDecision as? LeaseAcquisition.Acquired ?: continue
            acquired.lease.use {
                val manifest = runCatching { copier.readBundleManifest(acquired.bundleDir) }.getOrNull()
                    ?: return@use
                if (manifest.contentFingerprint != acquired.entry.contentFingerprint) return@use
                val importResult = copier.importBundleIntoTarget(
                    bundleDir = acquired.bundleDir,
                    manifest = manifest,
                    targetHost = host,
                    alreadyHoldsTargetLock = false,
                    requireTargetEmpty = true,
                    verifyBeforeCommit = null,
                    postReloadValidator = null,
                )
                if (!importResult.isSuccess) {
                    if (importResult.reason in TARGET_SIDE_COPY_FAILURE_REASONS) {
                        return importResult.toOperationResult(
                            mapOf(
                                "sourceProjectDir" to canonicalSource.path,
                                "sourceSnapshotId" to acquired.entry.id,
                                "costMs" to (System.currentTimeMillis() - startMs),
                            ),
                        )
                    }
                    logger.debug("Source snapshot ${acquired.entry.id} fallback did not succeed: ${importResult.message}")
                    return@use
                }
                touchLastUsedAt(acquired.entry.id)
                val costMs = System.currentTimeMillis() - startMs
                val outcome = importResult.outcome
                val msg = if (outcome == "targetReady") {
                    "Target project already has a usable compilation cache baseline."
                } else {
                    "Copied compilation cache from source snapshot ${acquired.entry.id} " +
                        "(active source cache unavailable: $fallbackReason; base commit ${manifest.fullBuildCommit.take(8)}, " +
                        "${manifest.fileCount} files, ${formatBytes(manifest.logicalSizeBytes)}, ${costMs}ms)."
                }
                return CacheOperationResult(
                    isSuccess = true,
                    outcome = outcome,
                    message = msg,
                    data = mapOf(
                        "outcome" to outcome,
                        "sourceProjectDir" to canonicalSource.path,
                        "targetProjectDir" to targetProject.path,
                        "sourceSnapshotId" to acquired.entry.id,
                        "fallbackReason" to fallbackReason,
                        "baseCommit" to manifest.fullBuildCommit,
                        "headCommit" to manifest.headCommit,
                        "fileCount" to manifest.fileCount,
                        "sizeBytes" to manifest.logicalSizeBytes,
                        "signingCredentialsStripped" to importResult.signingCredentialsStripped,
                        "forcedRecompileCount" to manifest.forcedRecompilePaths.size,
                        "costMs" to costMs,
                    ),
                )
            }
        }
        return null
    }

    private fun deleteSafeSnapshotDir(relativeDir: String): Boolean {
        val dir = resolveSafeSnapshotDir(relativeDir)
        if (dir == null) {
            logger.warn("Refusing to delete unsafe or symlinked cache snapshot path: $relativeDir")
            return false
        }
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            pruneEmptySnapshotParents(dir)
            return true
        }
        return try {
            CompileCacheCopier.deleteTree(dir)
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                pruneEmptySnapshotParents(dir)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            logger.debug("Deferred deletion of cache snapshot directory ${dir.path}", e)
            false
        }
    }

    private fun pruneEmptySnapshotParents(snapshotDir: File) {
        val rootPath = snapshotsRootDir.toPath().toAbsolutePath().normalize()
        val slotDir = snapshotDir.parentFile ?: return
        val projectDir = slotDir.parentFile
        for (parent in listOfNotNull(slotDir, projectDir)) {
            val parentPath = parent.toPath().toAbsolutePath().normalize()
            if (parentPath == rootPath || !parentPath.startsWith(rootPath)) break
            if (!Files.isDirectory(parentPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parentPath)) break
            val isEmpty = runCatching {
                Files.list(parentPath).use { stream -> !stream.findFirst().isPresent }
            }.getOrDefault(false)
            if (!isEmpty) break
            if (!runCatching { Files.deleteIfExists(parentPath) }.getOrDefault(false)) break
        }
    }

    private fun readIndexStrict(): SnapshotIndex {
        val path = indexFile.toPath()
        if (Files.isSymbolicLink(path)) {
            throw CorruptSnapshotIndexException("Snapshot index at ${indexFile.path} is a symbolic link.")
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return SnapshotIndex()
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw CorruptSnapshotIndexException("Snapshot index at ${indexFile.path} is not a regular file.")
        }
        val raw = try {
            Files.readString(path, Charsets.UTF_8)
        } catch (e: Exception) {
            throw CorruptSnapshotIndexException("Failed to read snapshot index at ${indexFile.path}: ${e.message}", e)
        }
        if (raw.isBlank()) {
            throw CorruptSnapshotIndexException("Snapshot index at ${indexFile.path} is empty.")
        }
        val parsed = try {
            gson.fromJson(raw, SnapshotIndex::class.java)
        } catch (e: Exception) {
            throw CorruptSnapshotIndexException("Snapshot index JSON at ${indexFile.path} is malformed: ${e.message}", e)
        } ?: throw CorruptSnapshotIndexException("Snapshot index JSON at ${indexFile.path} decoded to null.")
        return validateSnapshotIndex(parsed)
    }

    @Suppress("USELESS_CAST")
    private fun validateSnapshotIndex(parsed: SnapshotIndex): SnapshotIndex {
        if (parsed.version != INDEX_VERSION) {
            throw CorruptSnapshotIndexException("Unsupported snapshot index version: ${parsed.version}")
        }
        val snapshots = (parsed.snapshots as List<SnapshotIndexEntry>?)
            ?: throw CorruptSnapshotIndexException("Snapshot index is missing snapshots list.")
        val pendingCleanup = (parsed.pendingCleanup as List<String>?)
            ?: throw CorruptSnapshotIndexException("Snapshot index is missing pendingCleanup list.")
        val rawPendingSizes = (parsed.pendingCleanupSizes as Map<String, Long>?) ?: emptyMap()

        val seenIds = HashSet<String>(snapshots.size)
        for (entry in snapshots) {
            if ((entry as SnapshotIndexEntry?) == null) {
                throw CorruptSnapshotIndexException("Snapshot index contains a null entry.")
            }
            val id = entry.id as String?
            if (id == null || !VALID_SNAPSHOT_ID.matches(id)) {
                throw CorruptSnapshotIndexException("Snapshot index contains invalid snapshot ID: $id")
            }
            if (!seenIds.add(id)) {
                throw CorruptSnapshotIndexException("Snapshot index contains duplicate snapshot ID: $id")
            }
            val projectKey = entry.projectKey as String?
            val projectDir = entry.projectDir as String?
            val gitCommonDir = entry.gitCommonDir as String?
            val slotKey = entry.slotKey as String?
            val slotType = entry.slotType as String?
            val headCommit = entry.headCommit as String?
            val fullBuildCommit = entry.fullBuildCommit as String?
            val appModuleName = entry.appModuleName as String?
            val buildVariant = entry.buildVariant as String?
            val buildTarget = entry.buildTarget as String?
            val compileCommand = entry.compileCommand as String?
            val settingsRevisions = entry.settingsRevisions as SettingsRevisions?
            val contentFingerprint = entry.contentFingerprint as String?
            val relativeDir = entry.relativeDir as String?

            if (projectKey.isNullOrBlank() ||
                projectDir == null ||
                gitCommonDir == null ||
                slotKey.isNullOrBlank() ||
                (slotType != "default" && slotType != "named") ||
                headCommit == null ||
                fullBuildCommit == null ||
                appModuleName == null ||
                buildVariant == null ||
                buildTarget == null ||
                compileCommand == null ||
                settingsRevisions == null ||
                contentFingerprint.isNullOrBlank() ||
                entry.logicalSizeBytes < 0L ||
                entry.fileCount < 0
            ) {
                throw CorruptSnapshotIndexException("Snapshot index entry $id has missing or invalid metadata fields.")
            }
            if (relativeDir == null || !isSafeSnapshotRelativeDir(relativeDir) || !relativeDir.endsWith("/$id")) {
                throw CorruptSnapshotIndexException("Snapshot index entry $id has unsafe relativeDir: $relativeDir")
            }
        }

        for (rel in pendingCleanup) {
            val pathStr = rel as String?
            if (pathStr == null || !isSafeSnapshotRelativeDir(pathStr)) {
                throw CorruptSnapshotIndexException("Snapshot index pendingCleanup contains unsafe path: $pathStr")
            }
        }

        val cleanPendingSizes = linkedMapOf<String, Long>()
        for ((k, v) in rawPendingSizes) {
            val key = k as String?
            val size = v as Long?
            if (key == null || !isSafeSnapshotRelativeDir(key) || size == null || size < 0L) {
                throw CorruptSnapshotIndexException("Snapshot index pendingCleanupSizes contains invalid entry: $key=$size")
            }
            cleanPendingSizes[key] = size
        }

        return parsed.copy(pendingCleanupSizes = cleanPendingSizes)
    }

    private fun writeIndexLocked(index: SnapshotIndex) {
        ensureSnapshotsRootPermissions()
        CompileCacheCopier.writeTextAtomically(indexFile, gson.toJson(index))
    }

    private fun computePendingCleanupBytesLocked(
        index: SnapshotIndex,
        preMeasuredSizes: Map<String, Long>,
    ): Long {
        var total = 0L
        for (rel in index.pendingCleanup) {
            total += index.pendingCleanupSizes[rel] ?: preMeasuredSizes[rel] ?: 0L
        }
        return total
    }

    private fun measureSafePendingDirsOutsideLock(relativeDirs: List<String>): Map<String, Long> {
        if (relativeDirs.isEmpty()) return emptyMap()
        val measured = linkedMapOf<String, Long>()
        for (rel in relativeDirs) {
            val dir = resolveSafeSnapshotDir(rel) ?: continue
            val path = dir.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                measured[rel] = 0L
                continue
            }
            measured[rel] = measureSafeTreeBytes(path)
        }
        return measured
    }

    private fun measureSafeTreeBytes(root: Path): Long {
        var total = 0L
        try {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (Thread.currentThread().isInterrupted) {
                            throw CancellationException("Directory size measurement canceled")
                        }
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (Thread.currentThread().isInterrupted) {
                            throw CancellationException("Directory size measurement canceled")
                        }
                        if (attrs.isRegularFile && !attrs.isSymbolicLink) {
                            total += attrs.size()
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort directory scan; partial unreadable entries do not fail the whole scan.
        }
        return total
    }

    private fun isSafeSegment(segment: String): Boolean {
        return segment.isNotEmpty() &&
            segment != "." &&
            segment != ".." &&
            VALID_PATH_SEGMENT.matches(segment)
    }

    private fun isSafeSnapshotRelativeDir(relativeDir: String): Boolean {
        if (relativeDir.isEmpty() ||
            relativeDir.startsWith("/") ||
            relativeDir.endsWith("/") ||
            relativeDir.contains('\\') ||
            relativeDir.contains('\u0000')
        ) {
            return false
        }
        val parts = relativeDir.split('/')
        if (parts.size != 3) return false
        val (projectSeg, slotSeg, snapSeg) = parts
        if (!isSafeSegment(projectSeg) || projectSeg in RESERVED_ROOT_ENTRIES) return false
        if (!isSafeSegment(slotSeg)) return false
        if (!VALID_SNAPSHOT_ID.matches(snapSeg)) return false
        return true
    }

    private fun resolveSafeSnapshotDir(relativeDir: String): File? {
        if (!isSafeSnapshotRelativeDir(relativeDir)) return null
        val rootPath = snapshotsRootDir.toPath().toAbsolutePath().normalize()
        if (Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(rootPath)) {
            return null
        }
        val parts = relativeDir.split('/')
        val p1 = rootPath.resolve(parts[0])
        if (Files.isSymbolicLink(p1)) return null
        val p2 = p1.resolve(parts[1])
        if (Files.isSymbolicLink(p2)) return null
        val p3 = p2.resolve(parts[2])
        if (Files.isSymbolicLink(p3)) return null

        val normalizedTarget = p3.normalize()
        if (!normalizedTarget.startsWith(rootPath) || normalizedTarget == rootPath) {
            return null
        }
        if (Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            val realRoot = runCatching { rootPath.toRealPath() }.getOrNull() ?: return null
            val realTarget = runCatching { normalizedTarget.toRealPath() }.getOrNull() ?: return null
            if (!realTarget.startsWith(realRoot) || realTarget == realRoot) {
                return null
            }
        }
        return normalizedTarget.toFile()
    }

    private fun isSameSnapshotIdentity(a: SnapshotIndexEntry, b: SnapshotIndexEntry): Boolean {
        return a.id == b.id &&
            a.projectKey == b.projectKey &&
            a.slotKey == b.slotKey &&
            a.relativeDir == b.relativeDir &&
            a.contentFingerprint == b.contentFingerprint
    }

    private fun indexCorruptedResult(error: CorruptSnapshotIndexException, startMs: Long): CacheOperationResult {
        return CacheOperationResult(
            isSuccess = false,
            outcome = "failed",
            reason = "indexCorrupted",
            message = "Cache snapshot index is corrupted and was preserved untouched: ${error.message}",
            data = mapOf(
                "reason" to "indexCorrupted",
                "indexPath" to indexFile.path,
                "costMs" to (System.currentTimeMillis() - startMs),
            ),
        )
    }

    private fun ensureSnapshotsRootPermissions() {
        val rootPath = snapshotsRootDir.toPath()
        if (Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(rootPath)) {
            return
        }
        snapshotsRootDir.mkdirs()
        runCatching {
            Files.setPosixFilePermissions(rootPath, PosixFilePermissions.fromString("rwx------"))
        }
    }

    private fun canonicalProjectDir(): File {
        return runCatching { host.pathManager.projectDir.canonicalFile }
            .getOrElse { host.pathManager.projectDir.absoluteFile.normalize() }
    }

    private fun normalizeSnapshotName(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME_LENGTH) return null
        if (trimmed.any { it.isISOControl() || it == '/' || it == '\\' || it == '\u0000' }) return null
        if (trimmed == "." || trimmed == "..") return null
        return trimmed
    }

    private fun generateSnapshotId(): String {
        val ts = SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).format(Date())
        val rand = UUID.randomUUID().toString().replace("-", "").take(8)
        return "snap_${ts}_$rand"
    }

    private fun lockFileFor(snapshotId: String): File = File(inUseLocksDir, "$snapshotId.lock")

    private fun stagingLockFileFor(stagingId: String): File = File(stagingRootDir, "$stagingId.lock")

    private fun canonicalLockKey(lockFile: File): String {
        val parentCanonical = runCatching { lockFile.parentFile?.canonicalFile }
            .getOrNull()
            ?: lockFile.parentFile?.absoluteFile?.normalize()
        return if (parentCanonical != null) {
            File(parentCanonical, lockFile.name).path
        } else {
            lockFile.absoluteFile.normalize().path
        }
    }

    /**
     * Checks whether [snapshotId] currently has an active use lease in this JVM or another process.
     * Must be called while holding [withGlobalResourceLock].
     */
    private fun isSnapshotInUseLocked(snapshotId: String): Boolean {
        if (!VALID_SNAPSHOT_ID.matches(snapshotId)) return true
        val lockFile = lockFileFor(snapshotId)
        val lockPath = lockFile.toPath()
        val key = canonicalLockKey(lockFile)
        synchronized(jvmLeaseMonitor) {
            if (activeJvmSnapshotLeases.containsKey(key)) {
                return true
            }
            if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            if (Files.isSymbolicLink(lockPath) || !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                return true
            }
            return try {
                FileChannel.open(lockPath, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                    val lock = ch.tryLock(0L, Long.MAX_VALUE, false) ?: return true
                    lock.release()
                    false
                }
            } catch (_: NoSuchFileException) {
                false
            } catch (_: OverlappingFileLockException) {
                true
            } catch (_: Exception) {
                true
            }
        }
    }

    /**
     * Acquires a shared active-use lease on [snapshotId].
     * Must be called while holding [withGlobalResourceLock] after confirming [snapshotId] is in the index.
     * Releasing the returned handle never unlinks the lock file inode.
     */
    private fun tryAcquireSnapshotUseLeaseLocked(snapshotId: String): AutoCloseable? {
        if (!VALID_SNAPSHOT_ID.matches(snapshotId)) return null
        val locksDirPath = inUseLocksDir.toPath()
        if (Files.exists(locksDirPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(locksDirPath)) {
            return null
        }
        inUseLocksDir.mkdirs()
        val lockFile = lockFileFor(snapshotId)
        val lockPath = lockFile.toPath()
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(lockPath)) {
            return null
        }
        val key = canonicalLockKey(lockFile)

        synchronized(jvmLeaseMonitor) {
            val existing = activeJvmSnapshotLeases[key]
            if (existing != null) {
                existing.refCount++
                return createSnapshotLeaseHandle(key, existing)
            }
            var channel: FileChannel? = null
            var fileLock: FileLock? = null
            try {
                channel = FileChannel.open(
                    lockPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                )
                fileLock = try {
                    channel.tryLock(0L, Long.MAX_VALUE, true)
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (fileLock == null) {
                    channel.close()
                    return null
                }
                val state = ActiveJvmLease(channel, fileLock, refCount = 1)
                activeJvmSnapshotLeases[key] = state
                return createSnapshotLeaseHandle(key, state)
            } catch (_: Exception) {
                runCatching { fileLock?.release() }
                runCatching { channel?.close() }
                return null
            }
        }
    }

    private fun createSnapshotLeaseHandle(key: String, state: ActiveJvmLease): AutoCloseable {
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (!closed.compareAndSet(false, true)) return@AutoCloseable
            synchronized(jvmLeaseMonitor) {
                state.refCount--
                if (state.refCount <= 0) {
                    activeJvmSnapshotLeases.remove(key)
                    runCatching { state.fileLock.release() }
                    runCatching { state.channel.close() }
                }
            }
            // Do not unlink lockFile on release: lock files are reclaimed only under global lock after index removal.
        }
    }

    /**
     * Reclaims the lock file for [snapshotId] once the caller holds [withGlobalResourceLock],
     * [snapshotId] has already been removed from `index.snapshots` (so it can never be re-acquired),
     * and no active holder remains.
     */
    private fun reclaimUnusedLockFileLocked(snapshotId: String) {
        if (!VALID_SNAPSHOT_ID.matches(snapshotId)) return
        val lockPath = lockFileFor(snapshotId).toPath()
        if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(lockPath)) return
        if (isSnapshotInUseLocked(snapshotId)) return
        runCatching { Files.deleteIfExists(lockPath) }
    }

    private fun pruneOrphanedLockFilesLocked(activeSnapshotIds: Set<String>) {
        val dirPath = inUseLocksDir.toPath()
        if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dirPath)) return
        val files = inUseLocksDir.listFiles() ?: return
        for (file in files) {
            val name = file.name
            if (!name.endsWith(".lock")) continue
            val id = name.removeSuffix(".lock")
            if (!VALID_SNAPSHOT_ID.matches(id) || id in activeSnapshotIds) continue
            reclaimUnusedLockFileLocked(id)
        }
    }

    /** Acquires an exclusive non-blocking lease on a staging directory ID to distinguish live saves from leaks. */
    private fun tryAcquireExclusiveStagingLease(stagingId: String): AutoCloseable? {
        if (!VALID_STAGING_ID.matches(stagingId)) return null
        val dirPath = stagingRootDir.toPath()
        if (Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(dirPath)) {
            return null
        }
        stagingRootDir.mkdirs()
        val lockFile = stagingLockFileFor(stagingId)
        val lockPath = lockFile.toPath()
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(lockPath)) {
            return null
        }
        val key = canonicalLockKey(lockFile)

        synchronized(jvmLeaseMonitor) {
            if (key in activeJvmStagingKeys) return null
            var channel: FileChannel? = null
            var fileLock: FileLock? = null
            try {
                channel = FileChannel.open(
                    lockPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                )
                fileLock = try {
                    channel.tryLock(0L, Long.MAX_VALUE, false)
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (fileLock == null) {
                    channel.close()
                    return null
                }
                activeJvmStagingKeys.add(key)
                val acquiredChannel = channel
                val acquiredLock = fileLock
                val closed = AtomicBoolean(false)
                return AutoCloseable {
                    if (!closed.compareAndSet(false, true)) return@AutoCloseable
                    synchronized(jvmLeaseMonitor) {
                        activeJvmStagingKeys.remove(key)
                        runCatching { acquiredLock.release() }
                        runCatching { acquiredChannel.close() }
                    }
                }
            } catch (_: Exception) {
                runCatching { fileLock?.release() }
                runCatching { channel?.close() }
                return null
            }
        }
    }

    private fun buildSaveResultData(
        outcome: String,
        entry: SnapshotIndexEntry,
        replacedId: String?,
        evictedSnapshots: List<SnapshotIndexEntry>,
        remainingSlots: Int,
        remainingBytes: Long,
        maxPerProject: Int,
        maxTotalBytes: Long,
        costMs: Long,
        reused: Boolean,
        labelMode: SnapshotLabelMode = SnapshotLabelMode.COMPACT,
    ): Map<String, Any?> {
        val evictedIds = evictedSnapshots.map { it.id }
        val evictedLabels = evictedSnapshots.map { formatSnapshotLabel(it, labelMode) }
        val evictedSummaries = evictedSnapshots.map { evicted ->
            linkedMapOf<String, Any?>(
                "id" to evicted.id,
                "label" to formatSnapshotLabel(evicted, labelMode),
                "name" to evicted.name,
                "branch" to evicted.branchName,
                "variant" to evicted.buildVariant,
            )
        }
        return linkedMapOf(
            "outcome" to outcome,
            "snapshotId" to entry.id,
            "snapshotLabel" to formatSnapshotLabel(entry, labelMode),
            "reused" to reused,
            "name" to entry.name,
            "branch" to entry.branchName,
            "slotType" to entry.slotType,
            "isProtected" to false,
            "module" to entry.appModuleName,
            "variant" to entry.buildVariant,
            "buildTarget" to entry.buildTarget,
            "headCommit" to entry.headCommit,
            "fullBuildCommit" to entry.fullBuildCommit,
            "logicalSizeBytes" to entry.logicalSizeBytes,
            "fileCount" to entry.fileCount,
            "replacedSnapshotId" to replacedId,
            "evictedSnapshotIds" to evictedIds,
            "evictedSnapshotLabels" to evictedLabels,
            "evictedSnapshots" to evictedSummaries,
            "remainingProjectSlots" to remainingSlots,
            "remainingTotalBytes" to remainingBytes,
            "maxSnapshotsPerProject" to maxPerProject,
            "maxTotalSizeBytes" to maxTotalBytes,
            "costMs" to costMs,
        )
    }

    private fun findExistingSlotEntry(
        snapshots: List<SnapshotIndexEntry>,
        projectKey: String,
        slotKey: String,
        isNamed: Boolean,
        branchName: String?,
        appModuleName: String,
        buildVariant: String,
        buildTarget: String,
        compileCommand: String,
    ): SnapshotIndexEntry? {
        snapshots.firstOrNull { it.projectKey == projectKey && it.slotKey == slotKey }?.let { return it }
        if (isNamed || branchName == null) return null
        return snapshots.firstOrNull {
            it.projectKey == projectKey &&
                it.slotType == "default" &&
                it.branchName == branchName &&
                it.appModuleName == appModuleName &&
                it.buildVariant == buildVariant &&
                it.buildTarget == buildTarget &&
                it.compileCommand == compileCommand
        }
    }

    private fun computeActiveBaselineStateKey(
        compileCommand: String?,
        buildTarget: String,
        fullBuildCreatedAt: Long,
        fullCompileGitCommitHash: String,
        buildFilesDir: File,
        settingsRevisions: SettingsRevisions,
    ): String {
        val buildFileChecksums = sortedMapOf<String, String>()
        if (buildFilesDir.isDirectory) {
            val rootPath = buildFilesDir.toPath()
            if (!Files.isSymbolicLink(rootPath)) {
                Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!attrs.isSymbolicLink && attrs.isRegularFile) {
                            val rel = rootPath.relativize(file).toString().replace('\\', '/')
                            buildFileChecksums[rel] = CompileCacheCopier.sha256File(file.toFile())
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
            }
        }
        val sb = StringBuilder()
        sb.append("cmd=").append(compileCommand).append('\n')
        sb.append("target=").append(buildTarget).append('\n')
        sb.append("createdAt=").append(fullBuildCreatedAt).append('\n')
        sb.append("fullCommit=").append(fullCompileGitCommitHash).append('\n')
        buildFileChecksums.forEach { (k, v) ->
            sb.append("buildFile=").append(k).append(':').append(v).append('\n')
        }
        sb.append("revisions=").append(settingsRevisions.backupClasspathRevision)
            .append(':').append(settingsRevisions.deviceCompatRevision)
            .append(':').append(settingsRevisions.nativeSandboxRevision).append('\n')
        return CompileCacheCopier.sha256String(sb.toString())
    }

    private fun readBaselineStateKeyFromManifest(manifestFile: File): String? {
        return runCatching {
            val manifest = gson.fromJson(manifestFile.readText(Charsets.UTF_8), CacheBundleManifest::class.java)
                ?: return null
            manifest.baselineStateKey ?: copier.computeBaselineStateKeyFromManifest(manifest)
        }.getOrNull()
    }

    private enum class SnapshotLabelMode {
        COMPACT,
        BRANCH_ONLY,
        COMMAND_ONLY,
    }

    private fun selectSwitchLabelMode(isBranchChanged: Boolean, isCompileCommandChanged: Boolean): SnapshotLabelMode {
        return when {
            isBranchChanged && !isCompileCommandChanged -> SnapshotLabelMode.BRANCH_ONLY
            !isBranchChanged && isCompileCommandChanged -> SnapshotLabelMode.COMMAND_ONLY
            else -> SnapshotLabelMode.COMPACT
        }
    }

    private fun formatSnapshotLabel(
        entry: SnapshotIndexEntry,
        mode: SnapshotLabelMode = SnapshotLabelMode.COMPACT,
    ): String {
        val named = entry.name?.takeIf { it.isNotBlank() }
        val branchPart = entry.branchName?.takeIf { it.isNotBlank() }
            ?: entry.headCommit.takeIf { it.isNotBlank() }?.let { "detached@${it.take(8)}" }
        val commandPart = stripGradleWrapperPrefix(entry.compileCommand).takeIf { it.isNotBlank() }
            ?: entry.buildVariant.takeIf { it.isNotBlank() }
        return when (mode) {
            SnapshotLabelMode.BRANCH_ONLY -> named ?: branchPart ?: commandPart ?: entry.id
            SnapshotLabelMode.COMMAND_ONLY -> named ?: commandPart ?: branchPart ?: entry.id
            SnapshotLabelMode.COMPACT -> when {
                named != null -> named
                branchPart != null && commandPart != null -> "$branchPart · $commandPart"
                branchPart != null -> branchPart
                commandPart != null -> commandPart
                else -> entry.id
            }
        }
    }

    private fun stripGradleWrapperPrefix(compileCommand: String): String {
        val tokens = compileCommand.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size <= 1) return compileCommand.trim()
        val firstBase = tokens.first().substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
        return if (firstBase in setOf("gradlew", "gradlew.bat", "gradle", "gradle.bat")) {
            tokens.drop(1).joinToString(" ")
        } else {
            compileCommand.trim()
        }
    }

    private data class QuotaProjection(
        val currentProjectCount: Int,
        val maxPerProject: Int,
        val currentGlobalBytes: Long,
        val maxTotalBytes: Long,
        val willEvictByCount: Boolean,
        val willEvictBySize: Boolean,
        val toEvict: List<SnapshotIndexEntry>,
        val quotaBlocked: Boolean,
        val quotaBlockedReason: String?,
    )

    private data class AcquiredSnapshotLease(
        val entry: SnapshotIndexEntry,
        val bundleDir: File,
        val lease: AutoCloseable,
    )

    private data class DedupPrecheck(
        val dedupCandidate: AcquiredSnapshotLease?,
        val unmeasuredPending: List<String>,
    )

    private sealed class LeaseAcquisition {
        data object NotFound : LeaseAcquisition()
        data class Busy(val snapshotId: String) : LeaseAcquisition()
        data class Invalid(val snapshotId: String, val message: String) : LeaseAcquisition()
        data class Acquired(
            val entry: SnapshotIndexEntry,
            val bundleDir: File,
            val lease: AutoCloseable,
        ) : LeaseAcquisition()
    }

    private sealed class PublishDecision {
        data class Unchanged(
            val entry: SnapshotIndexEntry,
            val maxPerProject: Int,
            val maxTotalBytes: Long,
            val remainingSlots: Int,
            val remainingBytes: Long,
        ) : PublishDecision()

        data class Busy(val message: String) : PublishDecision()

        data class ProtectedSlotConflict(val snapshotId: String) : PublishDecision()

        data class QuotaExceeded(
            val deficitCount: Int,
            val deficitBytes: Long,
            val maxPerProject: Int,
            val maxTotalBytes: Long,
            val currentProjectCount: Int,
            val currentTotalBytes: Long,
            val requiredBytes: Long,
            val pendingCleanupBytes: Long,
            val droppableSnapshotIds: List<String>,
        ) : PublishDecision()

        data class Published(
            val entry: SnapshotIndexEntry,
            val replacedSnapshotId: String?,
            val evictedSnapshots: List<SnapshotIndexEntry>,
            val cleanupRelativeDirs: List<String>,
            val remainingSlots: Int,
            val remainingBytes: Long,
            val maxPerProject: Int,
            val maxTotalBytes: Long,
        ) : PublishDecision()
    }

    private sealed class DropDecision {
        data object NotFound : DropDecision()
        data object Busy : DropDecision()
        data class Removed(val entry: SnapshotIndexEntry) : DropDecision()
    }
}

data class AutoRecoveryResult(
    val isRecovered: Boolean,
    val snapshotId: String,
    val costMs: Long,
    val failureReason: String? = null,
)

sealed class SwitchBackupAssessment {
    data class Skip(val reason: String) : SwitchBackupAssessment()
    data class AlreadyBackedUp(
        val snapshotId: String,
        val isCompileCommandChanged: Boolean = true,
    ) : SwitchBackupAssessment()
    data class Eligible(
        val promptInfo: CacheSwitchBackupPromptInfo,
        val snapshotBranchOverride: String? = null,
        val snapshotHeadCommitOverride: String? = null,
        val buildVariant: String = "",
    ) : SwitchBackupAssessment()
}

data class SnapshotIndex(
    val version: Int = 1,
    val snapshots: List<SnapshotIndexEntry> = emptyList(),
    val pendingCleanup: List<String> = emptyList(),
    val pendingCleanupSizes: Map<String, Long> = emptyMap(),
)

data class SnapshotIndexEntry(
    val id: String,
    val projectKey: String,
    val projectDir: String,
    val gitCommonDir: String,
    val slotKey: String,
    val slotType: String,
    val name: String?,
    val isProtected: Boolean = false,
    val branchName: String?,
    val headCommit: String,
    val fullBuildCommit: String,
    val appModuleName: String,
    val buildVariant: String,
    val buildTarget: String,
    val compileCommand: String,
    val projectInfoModelVersion: Int,
    val settingsRevisions: SettingsRevisions,
    val contentFingerprint: String,
    val logicalSizeBytes: Long,
    val fileCount: Int,
    val savedAt: Long,
    val lastUsedAt: Long,
    val relativeDir: String,
    val quickStateKey: String? = null,
    val baselineStateKey: String? = null,
)

data class ManagedCacheSnapshot(
    val id: String,
    val projectKey: String,
    val projectDir: String,
    val gitCommonDir: String,
    val isCurrentProject: Boolean,
    val projectExists: Boolean,
    val name: String?,
    val isProtected: Boolean = false,
    val branchName: String?,
    val headCommit: String,
    val fullBuildCommit: String,
    val appModuleName: String,
    val buildVariant: String,
    val buildTarget: String,
    val compileCommand: String,
    val savedAt: Long,
    val lastUsedAt: Long,
    val indexedSizeBytes: Long,
    val snapshotDir: File?,
)

data class ManagedCacheSnapshotInventory(
    val snapshotsRootDir: File,
    val snapshots: List<ManagedCacheSnapshot>,
    val pendingCleanupDirs: List<File>,
    val maxSnapshotsPerProject: Int,
    val maxTotalSizeGiB: Int,
    val indexError: String? = null,
)

data class ManualSaveAssessment(
    val isExportable: Boolean,
    val notExportableReason: String? = null,
    val currentBranch: String? = null,
    val buildVariant: String = "",
    val willOverwriteExistingSlot: Boolean = false,
    val existingSlotLabel: String? = null,
    val currentProjectSnapshotCount: Int = 0,
    val maxSnapshotsPerProject: Int = 5,
    val currentGlobalSizeBytes: Long = 0L,
    val maxTotalSizeBytes: Long = 10L * 1024L * 1024L * 1024L,
    val willEvictByCount: Boolean = false,
    val willEvictBySize: Boolean = false,
    val evictedSnapshotLabels: List<String> = emptyList(),
    val quotaBlocked: Boolean = false,
    val quotaBlockedReason: String? = null,
)
