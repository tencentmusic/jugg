package com.sickworm.intellij.jugg.project.runtime

import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.deploy.FullBuildInfoSerializer
import com.sickworm.intellij.jugg.git.GitManager
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Persisted initialization status for one checkout's Jugg run configuration lifecycle. */
enum class RunConfigurationInitStatus {
    MIGRATED,
    INITIALIZED,
}

/**
 * Metadata marker stored under `.gradle/jugg/run_configuration_init.json` to prevent repeated
 * cross-worktree migration after Gradle clean or intentional user deletions.
 * Never persists credentials, commands, scripts, or environment variable values.
 */
data class RunConfigurationInitState(
    val schemaVersion: Int = SCHEMA_VERSION,
    val status: RunConfigurationInitStatus = RunConfigurationInitStatus.INITIALIZED,
    val ideaAdopted: Boolean = false,
    val sourceProjectDir: String? = null,
    val sourceProjectName: String? = null,
    val migratedAt: Long? = null,
    val migratedConfigIds: List<String> = emptyList(),
    val selectedConfigId: String? = null,
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/** Outcome of attempting a one-time run configuration migration for a linked Git worktree. */
data class WorktreeRunConfigurationMigrationResult(
    val migrated: Boolean,
    val configurations: List<CliRunConfiguration> = emptyList(),
    val selectedConfigurationId: String? = null,
    val sourceProjectDir: File? = null,
    val sourceProjectName: String? = null,
    val summaryMessage: String? = null,
) {
    companion object {
        val NOT_MIGRATED = WorktreeRunConfigurationMigrationResult(migrated = false)
    }
}

/**
 * Shared IDEA/Standalone migrator that detects existing sibling worktree Jugg run configurations
 * on a fresh linked Git worktree and performs a one-time atomic copy.
 */
class WorktreeRunConfigurationMigrator(
    private val pathManager: JuggPathManager,
    private val store: CliRunConfigurationStore,
    private val logger: Logger,
) {

    fun hasInitMarker(): Boolean = pathManager.runConfigurationInitFile.isFile

    fun readInitState(): RunConfigurationInitState? {
        val file = pathManager.runConfigurationInitFile
        if (!file.isFile) return null
        return runCatching {
            gson.fromJson(file.readText(Charsets.UTF_8), RunConfigurationInitState::class.java)
        }.onFailure {
            logger.debug("Read run configuration init state failed: ${file.path}, reason=${it.message}")
        }.getOrNull()
    }

    /**
     * Returns true when Standalone CLI recorded an initial or migrated store state that IDEA has not
     * yet materialized into RunManager. Pre-existing projects without an init marker are excluded so
     * deleting IDEA configurations will not resurrect stale store profiles.
     */
    fun shouldAdoptExistingStoreInIdea(): Boolean {
        val state = readInitState() ?: return false
        if (state.ideaAdopted) return false
        return store.loadAll().isNotEmpty()
    }

    /** Records ordinary initialization without overwriting an existing migration marker. */
    fun markInitialized(ideaAdopted: Boolean) {
        val existing = readInitState()
        if (existing != null) {
            if (ideaAdopted && !existing.ideaAdopted) {
                writeInitState(existing.copy(ideaAdopted = true))
            }
            return
        }
        writeInitState(
            RunConfigurationInitState(
                status = RunConfigurationInitStatus.INITIALIZED,
                ideaAdopted = ideaAdopted,
            ),
        )
    }

    /** Marks that IDEA RunManager now owns the project's Jugg configurations. */
    fun markIdeaAdopted() {
        val existing = readInitState()
        val updated = existing?.copy(ideaAdopted = true) ?: RunConfigurationInitState(
            status = RunConfigurationInitStatus.INITIALIZED,
            ideaAdopted = true,
        )
        if (existing == updated) return
        writeInitState(updated)
    }

    /**
     * Migrates all valid Jugg run configurations from the best sibling checkout when the target
     * is a fresh linked Git worktree or Google `repo --reference` checkout with no local
     * configuration files or prior init marker.
     */
    fun migrateIfEligible(ideaAdopted: Boolean): WorktreeRunConfigurationMigrationResult {
        if (hasInitMarker()) {
            return WorktreeRunConfigurationMigrationResult.NOT_MIGRATED
        }
        if (hasAnyLocalConfigFiles()) {
            return WorktreeRunConfigurationMigrationResult.NOT_MIGRATED
        }

        val gitManager = GitManager.createGitManagerAndTrySearchParent(pathManager.projectDir) as? GitManager
            ?: return WorktreeRunConfigurationMigrationResult.NOT_MIGRATED
        if (!gitManager.hasInitGit || (!gitManager.isLinkedWorktree && !gitManager.isRepoReferenceWorktree)) {
            return WorktreeRunConfigurationMigrationResult.NOT_MIGRATED
        }

        val targetPath = canonicalOrNormalized(pathManager.projectDir).toPath()
        val rootPath = canonicalOrNormalized(gitManager.rootDir).toPath()
        if (!targetPath.startsWith(rootPath)) {
            return WorktreeRunConfigurationMigrationResult.NOT_MIGRATED
        }
        val relativeProjectPath = rootPath.relativize(targetPath).toString().replace('\\', '/')

        val candidates = gitManager.listSiblingWorktrees().mapNotNull { sibling ->
            loadCandidate(sibling.rootDir, sibling.isMain, relativeProjectPath)
        }
        val winner = candidates.minWithOrNull(CANDIDATE_COMPARATOR)
            ?: return WorktreeRunConfigurationMigrationResult.NOT_MIGRATED

        val now = System.currentTimeMillis()
        val migratedConfigs = winner.configurations.map { config ->
            config.copy(generatedAt = now)
        }
        val selectedId = winner.currentConfig?.id ?: migratedConfigs.first().id

        val savedIds = mutableListOf<String>()
        return try {
            for (config in migratedConfigs) {
                store.save(config)
                savedIds += config.id
            }
            store.select(selectedId)
            writeInitState(
                RunConfigurationInitState(
                    status = RunConfigurationInitStatus.MIGRATED,
                    ideaAdopted = ideaAdopted,
                    sourceProjectDir = winner.canonicalPath,
                    sourceProjectName = winner.displayName,
                    migratedAt = now,
                    migratedConfigIds = migratedConfigs.map { it.id },
                    selectedConfigId = selectedId,
                ),
            )
            val selectedConfig = migratedConfigs.first { it.id == selectedId }
            val summary = buildSummary(winner.displayName, migratedConfigs.size, selectedConfig)
            logger.info("Migrated ${migratedConfigs.size} Jugg run configuration(s) from ${winner.displayName}, " +
                    "selected=${selectedConfig.name}, buildTarget=${selectedConfig.buildTarget}")
            WorktreeRunConfigurationMigrationResult(
                migrated = true,
                configurations = migratedConfigs,
                selectedConfigurationId = selectedId,
                sourceProjectDir = winner.projectDir,
                sourceProjectName = winner.displayName,
                summaryMessage = summary,
            )
        } catch (e: Throwable) {
            savedIds.forEach { id -> runCatching { store.delete(id) } }
            logger.warn("Migrate worktree Jugg run configurations failed, source=${winner.displayName}", e)
            WorktreeRunConfigurationMigrationResult.NOT_MIGRATED
        }
    }

    private fun hasAnyLocalConfigFiles(): Boolean {
        val dir = pathManager.runConfigurationsDir
        if (!dir.isDirectory) return false
        return dir.listFiles { file -> file.isFile && file.extension == "json" }?.isNotEmpty() == true
    }

    private fun loadCandidate(
        worktreeRoot: File,
        isMainWorktree: Boolean,
        relativeProjectPath: String,
    ): SourceCandidate? {
        val candidateProjectDir = if (relativeProjectPath.isEmpty()) {
            worktreeRoot
        } else {
            File(worktreeRoot, relativeProjectPath)
        }
        if (!candidateProjectDir.isDirectory) return null
        val candidatePathManager = JuggPathManager(candidateProjectDir)
        val candidateStore = CliRunConfigurationStore(candidatePathManager)
        val configs = runCatching { candidateStore.loadAll() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val configIds = configs.mapTo(HashSet()) { it.id }
        val current = runCatching { candidateStore.loadCurrent() }.getOrNull()
            ?.takeIf { it.id in configIds }
        val fullBuildCreatedAt = readFullBuildCreatedAt(candidatePathManager)
        val displayName = if (relativeProjectPath.isEmpty()) {
            worktreeRoot.name
        } else {
            "${worktreeRoot.name}/$relativeProjectPath"
        }
        return SourceCandidate(
            projectDir = candidateProjectDir,
            canonicalPath = canonicalOrNormalized(candidateProjectDir).path,
            displayName = displayName,
            isMainWorktree = isMainWorktree,
            configurations = configs,
            currentConfig = current,
            fullBuildCreatedAt = fullBuildCreatedAt,
        )
    }

    private fun readFullBuildCreatedAt(candidatePathManager: JuggPathManager): Long {
        val file = File(candidatePathManager.compileContextDbDir, "full_build_info.json")
        if (!file.isFile) return 0L
        return runCatching {
            FullBuildInfoSerializer().deserialize(file.readText(Charsets.UTF_8)).createdAt.coerceAtLeast(0L)
        }.getOrDefault(0L)
    }

    private fun writeInitState(state: RunConfigurationInitState) {
        val target = pathManager.runConfigurationInitFile
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            temp.writeText(gson.toJson(state), Charsets.UTF_8)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            logger.warn("Persist run configuration init state failed: ${target.path}", e)
        } finally {
            temp.delete()
        }
    }

    private fun buildSummary(
        sourceName: String,
        count: Int,
        selected: CliRunConfiguration,
    ): String {
        val noun = if (count == 1) "configuration" else "configurations"
        val androidTestNote = if (selected.buildTarget == BuildTarget.ANDROID_TEST) {
            ", Android test enabled"
        } else {
            ""
        }
        return "Imported $count Jugg run $noun from $sourceName (selected: ${selected.name}$androidTestNote)."
    }

    private fun canonicalOrNormalized(file: File): File {
        return runCatching { file.canonicalFile }.getOrElse { file.absoluteFile.normalize() }
    }

    private data class SourceCandidate(
        val projectDir: File,
        val canonicalPath: String,
        val displayName: String,
        val isMainWorktree: Boolean,
        val configurations: List<CliRunConfiguration>,
        val currentConfig: CliRunConfiguration?,
        val fullBuildCreatedAt: Long,
    )

    companion object {
        private val gson = GsonBuilder().setPrettyPrinting().create()

        private val CANDIDATE_COMPARATOR = compareByDescending<SourceCandidate> { it.fullBuildCreatedAt > 0L }
            .thenByDescending { it.fullBuildCreatedAt }
            .thenByDescending { it.isMainWorktree }
            .thenByDescending { it.currentConfig != null }
            .thenBy { it.canonicalPath }
    }
}
