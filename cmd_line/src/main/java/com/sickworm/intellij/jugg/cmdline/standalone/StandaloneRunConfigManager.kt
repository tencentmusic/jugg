package com.sickworm.intellij.jugg.cmdline.standalone

import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationGenerator
import com.sickworm.intellij.jugg.project.runtime.IRunConfigManager
import com.sickworm.intellij.jugg.project.runtime.RunConfigBusyException
import com.sickworm.intellij.jugg.project.runtime.RunConfigDeleteResult
import com.sickworm.intellij.jugg.project.runtime.RunConfigEditor
import com.sickworm.intellij.jugg.project.runtime.RunConfigEntry
import com.sickworm.intellij.jugg.project.runtime.RunConfigValidationException
import com.sickworm.intellij.jugg.project.runtime.WorktreeRunConfigurationMigrator
import java.util.UUID

/**
 * Standalone-side run configuration manager backed by [StandaloneProjectServices.configurationStore].
 */
internal class StandaloneRunConfigManager(
    private val services: StandaloneProjectServices,
    private val isCompiling: () -> Boolean,
) : IRunConfigManager {

    private val store get() = services.configurationStore
    private val migrator get() = WorktreeRunConfigurationMigrator(services.pathManager, store, services.logger)

    override fun list(): List<RunConfigEntry> {
        ensureInitializedForRead()
        return loadEntries()
    }

    override fun get(target: String?): RunConfigEntry {
        ensureInitializedForRead()
        return RunConfigEditor.resolveTarget(loadEntries(), target)
    }

    override fun select(target: String): RunConfigEntry {
        ensureInitializedForWrite()
        val entry = RunConfigEditor.resolveTarget(loadEntries(), target)
        store.select(entry.configuration.id)
        migrator.markInitialized(ideaAdopted = false, autoDefaultOnly = false)
        return entry.copy(isCurrent = true)
    }

    override fun create(
        name: String,
        fromTarget: String?,
        select: Boolean,
        applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
    ): RunConfigEntry {
        if (fromTarget != null) {
            ensureInitializedForWrite()
        }
        val existing = loadEntries()
        if (existing.any { it.configuration.name == name }) {
            throw RunConfigValidationException("name", "Run configuration '$name' already exists.")
        }
        val base = if (fromTarget != null) {
            RunConfigEditor.resolveTarget(existing, fromTarget).configuration.copy(
                id = UUID.randomUUID().toString(),
                name = name,
                generatedBy = "cli",
                generatedAt = System.currentTimeMillis(),
            )
        } else {
            CliRunConfiguration(
                id = UUID.randomUUID().toString(),
                name = name,
                generatedBy = "cli",
                generatedAt = System.currentTimeMillis(),
                moduleName = "",
                variant = "",
                buildTarget = BuildTarget.APP,
                compileCommand = "",
                outputApkName = "",
                syncMode = SyncMode.RSYNC_SIMPLE.modeName,
            )
        }

        val mutated = applyEdit(base)
        val resolved = withResolvedIdentity(mutated)
        store.save(resolved)
        val shouldSelect = select || store.loadCurrent() == null
        if (shouldSelect) {
            store.select(resolved.id)
        }
        migrator.markInitialized(ideaAdopted = false, autoDefaultOnly = false)
        return RunConfigEntry(resolved, isCurrent = shouldSelect || store.loadCurrent()?.id == resolved.id)
    }

    override fun update(
        target: String?,
        applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
    ): Pair<RunConfigEntry, Boolean> {
        ensureInitializedForWrite()
        val entry = RunConfigEditor.resolveTarget(loadEntries(), target)
        val mutated = applyEdit(entry.configuration)
        val changed = RunConfigEditor.hasEditableChanges(entry.configuration, mutated)
        if (!changed) {
            return entry to false
        }
        val ownedGeneratedBy = if (mutated.generatedBy == "gradle-project-info") "cli" else mutated.generatedBy
        val updated = withResolvedIdentity(
            mutated.copy(generatedBy = ownedGeneratedBy, generatedAt = System.currentTimeMillis()),
        )
        store.save(updated)
        if (entry.isCurrent) {
            store.select(updated.id)
        }
        migrator.markInitialized(ideaAdopted = false, autoDefaultOnly = false)
        return RunConfigEntry(updated, entry.isCurrent) to true
    }

    override fun delete(target: String): RunConfigDeleteResult {
        ensureInitializedForWrite()
        val entries = loadEntries()
        if (entries.size <= 1) {
            throw RunConfigValidationException("target", "Cannot delete the last remaining run configuration.")
        }
        val entry = RunConfigEditor.resolveTarget(entries, target)
        store.delete(entry.configuration.id)
        val remaining = loadEntries()
        val existingCurrent = if (entry.isCurrent) null else remaining.firstOrNull { it.isCurrent }
        val newCurrent = if (existingCurrent != null) {
            existingCurrent.configuration
        } else {
            val next = remaining.first().configuration
            store.select(next.id)
            next
        }
        migrator.markInitialized(ideaAdopted = false, autoDefaultOnly = false)
        return RunConfigDeleteResult(
            deletedId = entry.configuration.id,
            deletedName = entry.configuration.name,
            newCurrentId = newCurrent.id,
            newCurrentName = newCurrent.name,
        )
    }

    /** Never writes to disk or blocks on the project write lock while compilation is active. */
    private fun ensureInitializedForRead() {
        if (store.loadAll().isNotEmpty()) {
            return
        }
        if (isCompiling()) {
            throw RunConfigBusyException("Run configurations are still initializing while compilation is running.")
        }
        val initResult = services.initializeProject()
        if (!initResult.isSuccess) {
            throw IllegalStateException(initResult.message)
        }
    }

    private fun ensureInitializedForWrite() {
        val all = store.loadAll()
        if (all.isNotEmpty()) {
            if (store.loadCurrent() == null) {
                store.select(all.first().id)
            }
            return
        }
        val initResult = services.initializeProject()
        if (!initResult.isSuccess) {
            throw IllegalStateException(initResult.message)
        }
    }

    private fun loadEntries(): List<RunConfigEntry> {
        val all = store.loadAll()
        if (all.isEmpty()) {
            return emptyList()
        }
        val currentId = store.loadCurrent()?.id ?: all.first().id
        return all.map { RunConfigEntry(it, it.id == currentId) }
    }

    private fun withResolvedIdentity(config: CliRunConfiguration): CliRunConfiguration {
        val projectInfo = services.currentProjectInfoOrNull()
        val identity = if (projectInfo != null) {
            CliRunConfigurationGenerator.resolveBuildIdentity(
                projectInfo,
                config.compileCommand,
                config.moduleName.takeIf { it.isNotEmpty() }?.let { it to config.variant },
            )
        } else {
            null
        }
        return config.copy(
            moduleName = identity?.first ?: config.moduleName,
            variant = identity?.second ?: config.variant,
        )
    }
}
