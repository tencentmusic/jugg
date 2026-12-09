package com.sickworm.intellij.jugg.project.runtime

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.ide.JuggConfigurationType
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.ide.logic.findJuggRunConfiguration
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities

/**
 * IDEA-side run configuration manager that edits RunManager options on EDT and mirrors changes to
 * the shared [CliRunConfigurationStore] off the EDT.
 */
class IdeaRunConfigManager(
    private val runManager: RunManager,
    private val compileContextManager: CompileContextManager,
    private val deployHistoryManager: IDeployHistoryManager,
    private val store: CliRunConfigurationStore,
    private val logger: Logger,
) : IRunConfigManager {

    override fun list(): List<RunConfigEntry> {
        val context = readOffEdtContext()
        return callOnEdt {
            snapshotEntriesOnEdt(context).map { it.entry }
        }
    }

    override fun get(target: String?): RunConfigEntry {
        val context = readOffEdtContext()
        return callOnEdt {
            val snapshots = snapshotEntriesOnEdt(context)
            RunConfigEditor.resolveTarget(snapshots.map { it.entry }, target)
        }
    }

    override fun select(target: String): RunConfigEntry {
        val context = readOffEdtContext()
        val selected = callOnEdt {
            val snapshots = snapshotEntriesOnEdt(context)
            val chosen = resolveSnapshot(snapshots, target)
            runManager.selectedConfiguration = chosen.settings
            chosen.entry.copy(isCurrent = true)
        }
        persistToStore(selected.configuration, selectInStore = true)
        return selected
    }

    override fun create(
        name: String,
        fromTarget: String?,
        select: Boolean,
        applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
    ): RunConfigEntry {
        val context = readOffEdtContext()
        val (createdEntry, shouldSelect) = callOnEdt {
            val snapshots = snapshotEntriesOnEdt(context)
            if (snapshots.any { it.settings.name == name }) {
                throw RunConfigValidationException("name", "Run configuration '$name' already exists.")
            }
            val base = if (fromTarget != null) {
                val source = resolveSnapshot(snapshots, fromTarget).entry.configuration
                source.copy(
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
            val identity = resolveIdentitySafely(context.projectInfo, mutated)
            val created = mutated.copy(
                generatedAt = System.currentTimeMillis(),
                moduleName = identity?.first ?: mutated.moduleName,
                variant = identity?.second ?: mutated.variant,
            )

            val factory = (snapshots.firstOrNull()?.settings?.configuration as? JuggRunConfiguration)?.factory
                ?: JuggConfigurationType.getInstance().configurationFactories[0]
            val settings = runManager.createConfiguration(name, factory)
            val ideaConfiguration = settings.configuration as? JuggRunConfiguration
                ?: throw IllegalStateException("Created configuration is not a JuggRunConfiguration.")
            val options = ideaConfiguration.state
                ?: throw IllegalStateException("JuggRunConfiguration state is unavailable.")
            applyConfigurationToOptions(created, options)
            settings.isActivateToolWindowBeforeRun = false
            runManager.addConfiguration(settings)
            val selectCreated = select || snapshots.isEmpty()
            if (selectCreated) {
                runManager.selectedConfiguration = settings
            }
            val entry = RunConfigEntry(
                configuration = created,
                isCurrent = selectCreated || runManager.selectedConfiguration?.configuration === settings.configuration,
            )
            entry to selectCreated
        }
        persistToStore(createdEntry.configuration, selectInStore = shouldSelect)
        return createdEntry
    }

    override fun update(
        target: String?,
        applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
    ): Pair<RunConfigEntry, Boolean> {
        val context = readOffEdtContext()
        val (entry, changed) = callOnEdt {
            val snapshots = snapshotEntriesOnEdt(context)
            val chosen = resolveSnapshot(snapshots, target)
            val options = (chosen.settings.configuration as? JuggRunConfiguration)?.state
                ?: throw IllegalStateException("JuggRunConfiguration state is unavailable.")
            val mutated = applyEdit(chosen.entry.configuration)
            val optionsMissingSyncMode = options.syncMode.isNullOrBlank() && mutated.syncMode.isNotBlank()
            val hasChanges = RunConfigEditor.hasEditableChanges(chosen.entry.configuration, mutated) ||
                optionsMissingSyncMode
            if (!hasChanges) {
                return@callOnEdt chosen.entry to false
            }
            val identity = resolveIdentitySafely(context.projectInfo, mutated)
            val updated = mutated.copy(
                generatedAt = System.currentTimeMillis(),
                moduleName = identity?.first ?: mutated.moduleName,
                variant = identity?.second ?: mutated.variant,
            )
            applyConfigurationToOptions(updated, options)
            RunConfigEntry(updated, chosen.entry.isCurrent) to true
        }
        if (changed) {
            persistToStore(entry.configuration, selectInStore = entry.isCurrent)
        }
        return entry to changed
    }

    override fun delete(target: String): RunConfigDeleteResult {
        val context = readOffEdtContext()
        val outcome = callOnEdt {
            val snapshots = snapshotEntriesOnEdt(context)
            if (snapshots.size <= 1) {
                throw RunConfigValidationException("target", "Cannot delete the last remaining run configuration.")
            }
            val chosen = resolveSnapshot(snapshots, target)
            runManager.removeConfiguration(chosen.settings)
            val remaining = snapshots.filterNot { it.settings === chosen.settings }
            val selectNewCurrent = chosen.entry.isCurrent ||
                runManager.selectedConfiguration?.configuration === chosen.settings.configuration
            val newCurrentSnapshot = if (selectNewCurrent) {
                val next = remaining.first()
                runManager.selectedConfiguration = next.settings
                next
            } else {
                remaining.firstOrNull { it.entry.isCurrent } ?: remaining.first()
            }
            DeleteEdtOutcome(
                deleted = chosen.entry.configuration,
                newCurrent = newCurrentSnapshot.entry.configuration,
                selectNewCurrentInStore = selectNewCurrent,
            )
        }
        runCatching { store.delete(outcome.deleted.id) }
            .onFailure { logger.warn("Delete CLI run configuration failed, id=${outcome.deleted.id}", it) }
        if (outcome.selectNewCurrentInStore) {
            persistToStore(outcome.newCurrent, selectInStore = true)
        }
        return RunConfigDeleteResult(
            deletedId = outcome.deleted.id,
            deletedName = outcome.deleted.name,
            newCurrentId = outcome.newCurrent.id,
            newCurrentName = outcome.newCurrent.name,
        )
    }

    /** Reads disk store, deploy history, and cached project info off the Swing EDT. */
    private fun readOffEdtContext(): OffEdtContext {
        val storedById = runCatching { store.loadAll().associateBy { it.id } }.getOrElse { emptyMap() }
        val fullBuildInfo = runCatching { deployHistoryManager.getFullBuildInfo() }.getOrNull()
        val projectInfo = runCatching { compileContextManager.getProjectInfo() }.getOrNull()
        return OffEdtContext(storedById, fullBuildInfo, projectInfo)
    }

    private fun snapshotEntriesOnEdt(context: OffEdtContext): List<IdeaRunConfigSnapshot> {
        val candidates = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)
            .filter { it.configuration is JuggRunConfiguration }
        if (candidates.isEmpty()) {
            return emptyList()
        }
        val currentSettings = findJuggRunConfiguration(
            runManager.selectedConfiguration,
            candidates,
            context.fullBuildInfo,
            null,
        )?.first
        val usedIds = HashSet<String>(candidates.size)
        return candidates.mapNotNull { settings ->
            val options = (settings.configuration as? JuggRunConfiguration)?.state ?: return@mapNotNull null
            val existingId = options.cliRunConfigurationId?.takeIf(::isUuid)
            val id = if (existingId != null && usedIds.add(existingId)) {
                existingId
            } else {
                generateUniqueUuid(usedIds).also { freshId ->
                    options.cliRunConfigurationId = freshId
                }
            }
            val stored = context.storedById[id]
            val identity = context.projectInfo?.let { projectInfo ->
                CliRunConfigurationGenerator.resolveBuildIdentity(
                    projectInfo,
                    options.compileCommand.orEmpty(),
                    stored?.let { it.moduleName to it.variant },
                )
            } ?: stored?.let { it.moduleName to it.variant }
            // Preserve the true runtime syncMode semantics (null/blank resolves to SyncMode.IFT at compile time).
            val effectiveSyncMode = SyncMode.values().find { it.modeName == options.syncMode }?.modeName
                ?: SyncMode.IFT.modeName
            val configuration = CliRunConfiguration(
                id = id,
                name = settings.name,
                generatedBy = stored?.generatedBy ?: "idea",
                generatedAt = stored?.generatedAt ?: System.currentTimeMillis(),
                moduleName = identity?.first.orEmpty(),
                variant = identity?.second.orEmpty(),
                buildTarget = if (options.enableAndroidTest) BuildTarget.ANDROID_TEST else BuildTarget.APP,
                compileCommand = options.compileCommand.orEmpty(),
                outputApkName = options.outputApkName.orEmpty(),
                isRemoteCompile = options.isRemoteCompile,
                isSyncAllProjects = options.isSyncAllProjects,
                remoteSshUser = options.remoteSshUser.orEmpty(),
                remoteSshPassword = options.remoteSshPassword.orEmpty(),
                remoteSshIp = options.remoteSshIp.orEmpty(),
                remoteSshPort = options.remoteSshPort,
                localToRemoteIftConfigName = options.localToRemoteIftConfigName.orEmpty(),
                localToRemoteSyncPath = options.localToRemoteSyncPath.orEmpty(),
                remoteSyncPath = options.remoteSyncPath.orEmpty(),
                remoteToLocalIftConfigName = options.remoteToLocalIftConfigName.orEmpty(),
                remoteToLocalSyncPath = options.remoteToLocalSyncPath.orEmpty(),
                httpProxyIp = options.httpProxyIp.orEmpty(),
                httpProxyPort = options.httpProxyPort,
                syncMode = effectiveSyncMode,
                environmentVariables = options.environmentVariables.orEmpty(),
                remoteSyncExcludePatterns = options.remoteSyncExcludePatterns.orEmpty(),
                isRemoteSyncExcludePatternsCustomized = options.isRemoteSyncExcludePatternsCustomized,
                enableCustomApkInstallScript = options.enableCustomApkInstallScript,
                customApkInstallScript = options.customApkInstallScript.orEmpty(),
                enableCustomApkSignScript = options.enableCustomApkSignScript,
                customApkSignScript = options.customApkSignScript.orEmpty(),
            )
            IdeaRunConfigSnapshot(
                settings = settings,
                entry = RunConfigEntry(
                    configuration = configuration,
                    isCurrent = currentSettings != null &&
                        (currentSettings === settings || currentSettings.configuration === settings.configuration),
                ),
            )
        }
    }

    private fun resolveIdentitySafely(
        projectInfo: JuggProjectInfo?,
        config: CliRunConfiguration,
    ): Pair<String, String>? {
        if (projectInfo == null) {
            return null
        }
        return CliRunConfigurationGenerator.resolveBuildIdentity(
            projectInfo,
            config.compileCommand,
            config.moduleName.takeIf { it.isNotEmpty() }?.let { it to config.variant },
        )
    }

    private fun resolveSnapshot(snapshots: List<IdeaRunConfigSnapshot>, target: String?): IdeaRunConfigSnapshot {
        val resolved = RunConfigEditor.resolveTarget(snapshots.map { it.entry }, target)
        return snapshots.first { it.entry.configuration.id == resolved.configuration.id }
    }

    private fun persistToStore(configuration: CliRunConfiguration, selectInStore: Boolean) {
        try {
            store.save(configuration)
            if (selectInStore) {
                store.select(configuration.id)
            }
        } catch (e: Throwable) {
            logger.warn("Persist CLI run configuration failed, configuration=${configuration.name}", e)
        }
    }

    private fun applyConfigurationToOptions(config: CliRunConfiguration, options: JuggRunConfigurationOptions) {
        options.cliRunConfigurationId = config.id
        options.compileCommand = config.compileCommand
        options.outputApkName = config.outputApkName
        options.isRemoteCompile = config.isRemoteCompile
        options.isSyncAllProjects = config.isSyncAllProjects
        options.remoteSshUser = config.remoteSshUser
        options.remoteSshPassword = config.remoteSshPassword
        options.remoteSshIp = config.remoteSshIp
        options.remoteSshPort = config.remoteSshPort
        options.localToRemoteIftConfigName = config.localToRemoteIftConfigName
        options.localToRemoteSyncPath = config.localToRemoteSyncPath
        options.remoteSyncPath = config.remoteSyncPath
        options.remoteToLocalIftConfigName = config.remoteToLocalIftConfigName
        options.remoteToLocalSyncPath = config.remoteToLocalSyncPath
        options.httpProxyIp = config.httpProxyIp
        options.httpProxyPort = config.httpProxyPort
        options.syncMode = config.syncMode
        options.environmentVariables = config.environmentVariables
        options.enableAndroidTest = config.buildTarget == BuildTarget.ANDROID_TEST
        options.remoteSyncExcludePatterns = config.remoteSyncExcludePatterns
        options.isRemoteSyncExcludePatternsCustomized = config.isRemoteSyncExcludePatternsCustomized
        options.enableCustomApkInstallScript = config.enableCustomApkInstallScript
        options.customApkInstallScript = config.customApkInstallScript
        options.enableCustomApkSignScript = config.enableCustomApkSignScript
        options.customApkSignScript = config.customApkSignScript
    }

    private fun isUuid(value: String): Boolean = runCatching { UUID.fromString(value) }.isSuccess

    private fun generateUniqueUuid(usedIds: MutableSet<String>): String {
        while (true) {
            val candidate = UUID.randomUUID().toString()
            if (usedIds.add(candidate)) {
                return candidate
            }
        }
    }

    private fun <T> callOnEdt(action: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) {
            return action()
        }
        val task = FutureTask<T> { action() }
        SwingUtilities.invokeAndWait(task)
        return try {
            task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private data class OffEdtContext(
        val storedById: Map<String, CliRunConfiguration>,
        val fullBuildInfo: FullBuildInfo?,
        val projectInfo: JuggProjectInfo?,
    )

    private data class IdeaRunConfigSnapshot(
        val settings: RunnerAndConfigurationSettings,
        val entry: RunConfigEntry,
    )

    private data class DeleteEdtOutcome(
        val deleted: CliRunConfiguration,
        val newCurrent: CliRunConfiguration,
        val selectNewCurrentInStore: Boolean,
    )
}
