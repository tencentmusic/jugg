package com.sickworm.intellij.jugg.project.runtime

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.deploy.run.SuggestRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggConfigurationType
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.logic.setDefaultRemoteOption
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/**
 * Synchronizes IDEA Jugg run configurations with the shared project configuration collection.
 */
class IdeaCliRunConfigurationManager(
    private val runManager: RunManager,
    private val compileContextManager: CompileContextManager,
    private val store: CliRunConfigurationStore,
    private val logger: Logger,
) {
    private val migrator = WorktreeRunConfigurationMigrator(store.pathManager, store, logger)
    private var pendingMigrationNotification: WorktreeRunConfigurationMigrationResult? = null
    private var migratedSelectionIdToPreserveOnNextSync: String? = null

    /** Returns and clears the latest fresh worktree migration result so the host can notify once. */
    fun consumeMigrationNotification(): WorktreeRunConfigurationMigrationResult? {
        val current = pendingMigrationNotification
        pendingMigrationNotification = null
        return current
    }

    /** Imports existing profiles and creates suggestion targets without a Gradle project-info fallback. */
    fun ensureConfiguration(suggestions: List<SuggestRunConfiguration> = emptyList()): Boolean {
        val existingSettings = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)
        val factory = (existingSettings.firstOrNull()?.configuration as? JuggRunConfiguration)?.factory ?: defaultFactory()
        if (migrator.shouldAdoptExistingStoreInIdea() && tryMigrateOrAdoptForIdea(existingSettings, factory) != null) {
            return true
        }
        if (hasUsableConfiguration(existingSettings)) {
            importConfigurations(existingSettings)
            if (!migrator.shouldAdoptExistingStoreInIdea()) {
                migrator.markIdeaAdopted()
            }
            return true
        }
        if (tryMigrateOrAdoptForIdea(existingSettings, factory) != null) {
            return true
        }
        val created = createMissingConfigurations(
            suggestions.mapNotNull(::toSuggestedTarget),
            existingSettings,
            factory,
        )
        val selected = created.firstOrNull() ?: return false
        runManager.selectedConfiguration = selected.first
        selectConfiguration(selected.second.id)
        pruneOrphanConfigurations(existingSettings + created.map { it.first }, created.map { it.second })
        migrator.markInitialized(ideaAdopted = true)
        return true
    }

    /** Reconciles profiles and follows IDEA active variants only when source and target are exact generated configs. */
    fun reconcileActiveBuildVariants(suggestions: List<SuggestRunConfiguration>): List<CliRunConfiguration> {
        val projectInfo = compileContextManager.getProjectInfo()
        val settings = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java).toMutableList()
        val factory = (settings.firstOrNull()?.configuration as? JuggRunConfiguration)?.factory ?: defaultFactory()
        val migratedOrAdopted = tryMigrateOrAdoptForIdea(settings, factory)
        val configurations = if (migratedOrAdopted != null) {
            migratedOrAdopted.created.forEach { (createdSettings, _) -> settings += createdSettings }
            val persisted = migratedOrAdopted.created.map { it.second }.toMutableList()
            if (migratedOrAdopted.hadPreExistingSettings) {
                val newlyCreatedIds = persisted.mapTo(HashSet()) { it.id }
                val reassigned = deduplicateConfigurationIds(settings)
                settings.mapNotNull { toCliConfiguration(it, projectInfo, reassigned) }
                    .filter { it.id !in newlyCreatedIds }
                    .forEach {
                        saveConfiguration(it)
                        persisted += it
                    }
            }
            persisted
        } else {
            val reassigned = deduplicateConfigurationIds(settings)
            settings.mapNotNull { toCliConfiguration(it, projectInfo, reassigned) }.toMutableList().also {
                it.forEach(::saveConfiguration)
            }
        }
        createMissingConfigurations(suggestions.mapNotNull(::toSuggestedTarget), settings, factory)
            .forEach { (createdSettings, createdConfiguration) ->
                settings += createdSettings
                configurations += createdConfiguration
            }
        val skipActiveVariantSwitch = migratedOrAdopted != null || migratedSelectionIdToPreserveOnNextSync != null
        migratedSelectionIdToPreserveOnNextSync = null
        if (!skipActiveVariantSwitch) {
            selectActiveVariant(settings, configurations, projectInfo, factory, suggestions)
        }
        val adoptionIncomplete = (migratedOrAdopted != null && !migratedOrAdopted.fullyAdopted) ||
            migrator.shouldAdoptExistingStoreInIdea()
        if (!adoptionIncomplete) {
            pruneOrphanConfigurations(settings, configurations)
            if (hasUsableConfiguration(settings)) {
                migrator.markIdeaAdopted()
            }
        }
        return configurations
    }

    /** Creates one deterministic Gradle project-info profile when no usable Jugg configuration exists. */
    fun ensureFallbackConfiguration(): Boolean {
        val existingSettings = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)
        if (hasUsableConfiguration(existingSettings)) {
            return false
        }
        val factory = defaultFactory()
        if (tryMigrateOrAdoptForIdea(existingSettings, factory) != null) {
            return true
        }
        val configuration = runCatching { CliRunConfigurationGenerator.generate(compileContextManager.getProjectInfo()) }
            .getOrElse {
                logger.debug("Skip ProjectInfo run configuration fallback because no application module is available")
                return false
            }
        val created = createMissingConfigurations(
            listOf(ConfigurationTarget(configuration)), existingSettings, factory,
        )
        val selected = created.firstOrNull() ?: return false
        runManager.selectedConfiguration = selected.first
        selectConfiguration(selected.second.id)
        pruneOrphanConfigurations(existingSettings + created.map { it.first }, created.map { it.second })
        migrator.markInitialized(ideaAdopted = true)
        return true
    }

    private fun defaultFactory(): ConfigurationFactory {
        return JuggConfigurationType.getInstance().configurationFactories[0]
    }

    /** True when the RunManager already exposes a Jugg configuration the user can run. */
    private fun hasUsableConfiguration(settings: List<RunnerAndConfigurationSettings>): Boolean {
        return settings.any { !SuggestRunConfiguration.isDefaultRunConfigName(it.name) }
    }

    /** Resolves a suggestion into a stable profile only when its exact Gradle identity is unambiguous. */
    private fun toSuggestedTarget(suggestion: SuggestRunConfiguration): ConfigurationTarget? {
        val command = generatedCommand(suggestion.compileCommand) ?: return null
        val variant = suggestion.variantName?.let(::normalizeVariantName)?.takeIf { it.isNotBlank() } ?: return null
        if (command.variant != variant) {
            return null
        }
        val configuration = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = command.modulePath,
            moduleName = suggestion.moduleName,
            variant = variant,
            outputApkName = suggestion.outputApkPath,
        )
        return ConfigurationTarget(configuration, suggestion.baseRunConfigName, suggestion.runConfigName)
    }

    /** Creates the targets no existing command already covers and persists each one under its final name. */
    private fun createMissingConfigurations(
        targets: List<ConfigurationTarget>,
        existingSettings: List<RunnerAndConfigurationSettings>,
        factory: ConfigurationFactory,
    ): List<Pair<RunnerAndConfigurationSettings, CliRunConfiguration>> {
        val usedNames = existingSettings.map { it.name }.toMutableList()
        val existingCommands = existingSettings.map { it.compileCommand().orEmpty() }
        val created = mutableListOf<Pair<RunnerAndConfigurationSettings, CliRunConfiguration>>()
        targets
            .distinctBy { singleGradleTask(it.configuration.compileCommand) ?: it.configuration.compileCommand.trim() }
            .filterNot { target -> existingCommands.any { matchesCompileTarget(it, target.configuration.compileCommand) } }
            .filterNot { target -> ownsStableId(existingSettings, target.configuration) }
            .forEach { target ->
                val name = when {
                    target.variantName == null -> target.configuration.name
                    SuggestRunConfiguration.isDefaultRunConfigName(target.variantName) || target.baseName in usedNames -> {
                        target.variantName
                    }
                    else -> target.baseName ?: target.configuration.name
                }
                createConfiguration(target.configuration.copy(name = name), usedNames, factory)?.let { created += it }
            }
        return created
    }

    /** True when the stable id already belongs to a target whose command is not the exact generated one. */
    private fun ownsStableId(
        existingSettings: List<RunnerAndConfigurationSettings>,
        target: CliRunConfiguration,
    ): Boolean {
        val owned = existingSettings.any { setting ->
            setting.cliRunConfigurationId() == target.id && setting.compileCommand()?.trim() != target.compileCommand
        }
        if (owned) {
            logger.debug("Skip run configuration ${target.name} because its stable id already belongs to a custom target")
        }
        return owned
    }

    /** True when both commands resolve to the same unique Gradle task, otherwise compares the exact commands. */
    private fun matchesCompileTarget(existingCommand: String, targetCommand: String): Boolean {
        val existingTask = singleGradleTask(existingCommand)
        val targetTask = singleGradleTask(targetCommand)
        if (existingTask != null && targetTask != null) {
            return existingTask == targetTask
        }
        return existingCommand.trim() == targetCommand.trim()
    }

    /** Returns the unique Gradle task of a command, or null when it is not a single supported task. */
    private fun singleGradleTask(compileCommand: String): String? {
        val executableNames = setOf("gradle", "gradlew", "gradle.bat", "gradlew.bat")
        return compileCommand.split(Regex("\\s+"))
            .asSequence()
            .map { it.trim('\'', '"') }
            .filter {
                it.isNotEmpty() &&
                    it.substringAfterLast('/').substringAfterLast('\\') !in executableNames &&
                    !it.startsWith("-") &&
                    !it.contains("=")
            }
            .map { it.trimStart(':') }
            .toList()
            .singleOrNull()
    }

    fun onRunConfigurationSelected(settings: RunnerAndConfigurationSettings?) {
        // Ignore the asynchronous selection callback emitted for the configuration we just migrated/adopted.
        if (settings?.cliRunConfigurationId() != migratedSelectionIdToPreserveOnNextSync) {
            migratedSelectionIdToPreserveOnNextSync = null
        }
        val configuration = settings?.configuration
        if (configuration !is JuggRunConfiguration || runManager.selectedConfiguration?.configuration !== configuration) {
            return
        }
        val cliConfiguration = toCliConfiguration(settings, compileContextManager.getProjectInfo()) ?: return
        saveConfiguration(cliConfiguration)
        selectConfiguration(cliConfiguration.id)
    }

    fun onRunConfigurationChanged(settings: RunnerAndConfigurationSettings) {
        val configuration = toCliConfiguration(settings, compileContextManager.getProjectInfo()) ?: return
        saveConfiguration(configuration)
        val selectedId = (runManager.selectedConfiguration?.configuration as? JuggRunConfiguration)?.state?.cliRunConfigurationId
        if (selectedId == configuration.id) {
            selectConfiguration(configuration.id)
        }
    }

    fun onRunConfigurationRemoved(settings: RunnerAndConfigurationSettings) {
        if (settings.configuration !is JuggRunConfiguration) {
            return
        }
        val removedId = settings.cliRunConfigurationId()?.takeIf(::isUuid) ?: return
        val remainingSettings = runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)
            .filterNot { isSameConfiguration(it, settings) }
        if (remainingSettings.any { it.cliRunConfigurationId() == removedId }) {
            logger.debug("Keep CLI run configuration $removedId because another IDEA configuration still references it")
            return
        }
        deleteConfiguration(removedId, settings.name)
        if (store.loadCurrent() == null) {
            resolveFallbackCurrentId(remainingSettings)?.let(::selectConfiguration)
        }
    }

    fun updateAfterSuccessfulGradleBuild(options: JuggGradleCompileOptions) {
        val projectInfo = compileContextManager.getProjectInfo()
        val current = store.loadCurrent() ?: selectedConfiguration(projectInfo)
            ?: runCatching { CliRunConfigurationGenerator.generate(projectInfo) }.getOrNull()
            ?: run {
                logger.debug("Skip CLI run configuration update because no build identity is confirmed yet")
                return
        }
        val updated = CliRunConfigurationGenerator.fromCompileOptions(current, options, projectInfo)
        saveConfiguration(updated)
        selectConfiguration(updated.id)
    }

    private fun selectedConfiguration(projectInfo: JuggProjectInfo): CliRunConfiguration? {
        val settings = runManager.selectedConfiguration ?: return null
        return toCliConfiguration(settings, projectInfo)
    }

    /** Materializes an already-resolved configuration into IDEA without applying global remote defaults. */
    private fun createMaterializedConfiguration(
        source: CliRunConfiguration,
        usedNames: MutableList<String>,
        factory: ConfigurationFactory,
    ): Pair<RunnerAndConfigurationSettings, CliRunConfiguration>? {
        val name = RunManager.suggestUniqueName(source.name, usedNames)
        usedNames += name
        val settings = runManager.createConfiguration(name, factory)
        val ideaConfiguration = settings.configuration as? JuggRunConfiguration ?: return null
        val options = ideaConfiguration.state ?: return null
        source.applyTo(options)
        val configuration = if (name == source.name) source else source.copy(name = name)
        settings.isActivateToolWindowBeforeRun = false
        runManager.addConfiguration(settings)
        if (configuration != source) {
            saveConfiguration(configuration)
        }
        return settings to configuration
    }

    private data class AdoptOrMigrateResult(
        val created: List<Pair<RunnerAndConfigurationSettings, CliRunConfiguration>>,
        val fullyAdopted: Boolean,
        val hadPreExistingSettings: Boolean,
    )

    private fun tryMigrateOrAdoptForIdea(
        existingSettings: List<RunnerAndConfigurationSettings>,
        factory: ConfigurationFactory,
    ): AdoptOrMigrateResult? {
        val hasUsable = hasUsableConfiguration(existingSettings)
        val usedNames = existingSettings.map { it.name }.toMutableList()
        if (!hasUsable) {
            // Try sibling migration before adopting an unbuilt Standalone auto-default profile.
            val migration = migrator.migrateIfEligible(ideaAdopted = false)
            if (migration.migrated && migration.configurations.isNotEmpty()) {
                val created = migration.configurations.mapNotNull { createMaterializedConfiguration(it, usedNames, factory) }
                if (created.isEmpty()) {
                    return null
                }
                val selectedPair = created.firstOrNull { it.second.id == migration.selectedConfigurationId } ?: created.first()
                runManager.selectedConfiguration = selectedPair.first
                val selectedPersisted = selectConfiguration(selectedPair.second.id)
                val fullyAdopted = created.size == migration.configurations.size && selectedPersisted
                if (fullyAdopted) {
                    migrator.markIdeaAdopted()
                }
                migratedSelectionIdToPreserveOnNextSync = selectedPair.second.id
                pendingMigrationNotification = migration
                return AdoptOrMigrateResult(created, fullyAdopted = fullyAdopted, hadPreExistingSettings = false)
            }
        }
        if (migrator.shouldAdoptExistingStoreInIdea()) {
            val stored = store.loadAll()
            if (stored.isNotEmpty()) {
                val existingIds = existingSettings.mapNotNull { it.cliRunConfigurationId() }.toSet()
                val missingStored = stored.filter { it.id !in existingIds }
                val created = missingStored.mapNotNull { createMaterializedConfiguration(it, usedNames, factory) }
                val materializedIds = existingIds + created.map { it.second.id }
                val allStoredMaterialized = stored.all { it.id in materializedIds }
                if (created.isNotEmpty() || allStoredMaterialized) {
                    val selectedId = store.loadCurrent()?.id ?: stored.first().id
                    val selectedSetting = created.firstOrNull { it.second.id == selectedId }?.first
                        ?: existingSettings.firstOrNull { it.cliRunConfigurationId() == selectedId }
                        ?: created.firstOrNull()?.first
                        ?: existingSettings.firstOrNull()
                    val resolvedSelectedId = created.firstOrNull { it.second.id == selectedId }?.second?.id
                        ?: existingSettings.firstOrNull { it.cliRunConfigurationId() == selectedId }?.cliRunConfigurationId()
                        ?: created.firstOrNull()?.second?.id
                        ?: stored.first().id
                    if (selectedSetting != null) {
                        runManager.selectedConfiguration = selectedSetting
                    }
                    val selectedPersisted = selectConfiguration(resolvedSelectedId)
                    val fullyAdopted = allStoredMaterialized && selectedPersisted
                    if (fullyAdopted) {
                        migrator.markIdeaAdopted()
                    }
                    migratedSelectionIdToPreserveOnNextSync = resolvedSelectedId
                    logger.info("Adopted ${created.size} existing Jugg run configuration(s) into IDEA " +
                            "(total=${materializedIds.size}/${stored.size}), selectedId=$resolvedSelectedId")
                    return AdoptOrMigrateResult(
                        created = created,
                        fullyAdopted = fullyAdopted,
                        hadPreExistingSettings = existingSettings.isNotEmpty(),
                    )
                }
            }
        }
        return null
    }

    /** Creates the IDEA configuration under its final unique name and persists the same name to the shared store. */
    private fun createConfiguration(
        target: CliRunConfiguration,
        usedNames: MutableList<String>,
        factory: ConfigurationFactory,
    ): Pair<RunnerAndConfigurationSettings, CliRunConfiguration>? {
        val name = RunManager.suggestUniqueName(target.name, usedNames)
        usedNames += name
        val settings = runManager.createConfiguration(name, factory)
        val ideaConfiguration = settings.configuration as? JuggRunConfiguration ?: return null
        val options = ideaConfiguration.state ?: return null
        target.applyTo(options)
        options.setDefaultRemoteOption(JuggSettings.defaultCompileSettings)
        val configuration = target.copy(name = name).withRemoteOptions(options)
        settings.isActivateToolWindowBeforeRun = false
        runManager.addConfiguration(settings)
        saveConfiguration(configuration)
        return settings to configuration
    }

    private fun selectActiveVariant(
        settings: MutableList<RunnerAndConfigurationSettings>,
        configurations: MutableList<CliRunConfiguration>,
        projectInfo: JuggProjectInfo,
        factory: ConfigurationFactory,
        suggestions: List<SuggestRunConfiguration>,
    ) {
        val selectedSettings = runManager.selectedConfiguration ?: return
        if (selectedSettings.configuration !is JuggRunConfiguration) return
        val selected = toCliConfiguration(selectedSettings, projectInfo) ?: return
        val selectedCommand = generatedCommand(selected.compileCommand)
        if (selectedCommand == null) {
            logger.debug("Keep selected Jugg configuration because its command is custom, " +
                    "configuration=${selectedSettings.name}")
            selectConfiguration(selected.id)
            return
        }
        val activeSuggestions = suggestions.filter { suggestion ->
            val command = generatedCommand(suggestion.compileCommand)
            val activeVariant = suggestion.variantName?.let(::normalizeVariantName) ?: return@filter false
            command?.modulePath == selectedCommand.modulePath &&
                command.variant == activeVariant
        }
        if (activeSuggestions.size != 1) {
            logger.debug("Keep selected Jugg configuration because active variant suggestion is not unique, " +
                    "modulePath=${selectedCommand.modulePath}, count=${activeSuggestions.size}")
            selectConfiguration(selected.id)
            return
        }
        val activeSuggestion = activeSuggestions.single()
        val activeCommand = generatedCommand(activeSuggestion.compileCommand) ?: return
        if (selectedCommand.variant == activeCommand.variant) {
            selectConfiguration(selected.id)
            return
        }
        selectOrCreateActiveConfiguration(
            settings, configurations, projectInfo, factory, selected, activeSuggestion, activeCommand,
        )
    }

    private fun selectOrCreateActiveConfiguration(
        settings: MutableList<RunnerAndConfigurationSettings>,
        configurations: MutableList<CliRunConfiguration>,
        projectInfo: JuggProjectInfo,
        factory: ConfigurationFactory,
        selected: CliRunConfiguration,
        suggestion: SuggestRunConfiguration,
        activeCommand: GeneratedCommand,
    ) {
        val expected = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = activeCommand.modulePath,
            moduleName = suggestion.moduleName,
            variant = activeCommand.variant,
            outputApkName = suggestion.outputApkPath,
        )
        val activeSettings = findOrCreateActiveSettings(
            settings, configurations, projectInfo, factory, suggestion, expected, activeCommand.variant,
        )
        if (activeSettings == null) {
            logger.debug("Keep selected Jugg configuration because active target is missing or ambiguous, " +
                    "modulePath=${activeCommand.modulePath}, variant=${activeCommand.variant}")
            selectConfiguration(selected.id)
            return
        }
        val activeId = (activeSettings.configuration as? JuggRunConfiguration)?.state?.cliRunConfigurationId
        val active = configurations.singleOrNull { it.id == activeId }?.copy(
            moduleName = suggestion.moduleName,
            variant = activeCommand.variant,
        ) ?: run {
            selectConfiguration(selected.id)
            return
        }
        logger.info("Active Build Variant changed, select ${activeSettings.name} configuration.")
        runManager.selectedConfiguration = activeSettings
        saveConfiguration(active)
        selectConfiguration(active.id)
    }

    /** Resolves a unique generated target and creates it only when no custom target already owns the variant. */
    private fun findOrCreateActiveSettings(
        settings: MutableList<RunnerAndConfigurationSettings>,
        configurations: MutableList<CliRunConfiguration>,
        projectInfo: JuggProjectInfo,
        factory: ConfigurationFactory,
        suggestion: SuggestRunConfiguration,
        expected: CliRunConfiguration,
        activeVariant: String,
    ): RunnerAndConfigurationSettings? {
        if (hasCustomActiveTarget(configurations, projectInfo, expected, activeVariant)) {
            return null
        }
        val stableIdTargets = settings.filter { it.cliRunConfigurationId() == expected.id }
        val exactTargets = settings.filter {
            it.compileCommand()?.trim() == suggestion.compileCommand.trim() &&
                it.outputApkName() == suggestion.outputApkPath
        }
        return when {
            stableIdTargets.size > 1 -> null
            stableIdTargets.size == 1 -> stableIdTargets.single()
                .takeIf { it.compileCommand()?.trim() == expected.compileCommand }
            exactTargets.size > 1 -> null
            exactTargets.size == 1 -> exactTargets.single()
            else -> createConfiguration(expected, settings.map { it.name }.toMutableList(), factory)
                ?.also { (createdSettings, createdConfiguration) ->
                    settings += createdSettings
                    configurations += createdConfiguration
                }?.first
        }
    }

    /** True when the active variant is owned by a target whose command is not the exact generated one. */
    private fun hasCustomActiveTarget(
        configurations: List<CliRunConfiguration>,
        projectInfo: JuggProjectInfo,
        expected: CliRunConfiguration,
        activeVariant: String,
    ): Boolean {
        val module = projectInfo.modules.values.singleOrNull { candidate ->
            candidate.moduleType == ModuleInfo.Type.Application && !candidate.isAndroidTestModule &&
                CliRunConfigurationGenerator.generateForModule(candidate.copy(buildVariant = activeVariant))
                    .compileCommand == expected.compileCommand
        } ?: return false
        return configurations.any { configuration ->
            configuration.compileCommand.trim() != expected.compileCommand &&
                CliRunConfigurationGenerator.matchesBuildIdentity(configuration.compileCommand, module, activeVariant)
        }
    }

    /** Accepts only the exact single-task command generated by Jugg. */
    private fun generatedCommand(compileCommand: String): GeneratedCommand? {
        val match = Regex("^\\./gradlew (:\\S+):assemble([A-Z][A-Za-z0-9_-]*)$")
            .matchEntire(compileCommand.trim()) ?: return null
        val modulePath = match.groupValues[1]
        if (modulePath.split(':').drop(1).any { it.isEmpty() }) return null
        val variant = normalizeVariantName(match.groupValues[2])
        return GeneratedCommand(modulePath, variant)
    }

    private fun normalizeVariantName(variant: String): String {
        return variant.replaceFirstChar {
            if (it.isUpperCase()) it.lowercase() else it.toString()
        }
    }

    /** Imports every configuration whose build identity is confirmed and keeps the shared pointer consistent. */
    private fun importConfigurations(settings: List<RunnerAndConfigurationSettings>) {
        val projectInfo = compileContextManager.getProjectInfo()
        val reassigned = deduplicateConfigurationIds(settings)
        val configurations = settings.mapNotNull { toCliConfiguration(it, projectInfo, reassigned) }
        configurations.forEach(::saveConfiguration)
        val selectedId = runManager.selectedConfiguration?.cliRunConfigurationId()
        if (selectedId != null && configurations.any { it.id == selectedId }) {
            selectConfiguration(selectedId)
        }
        pruneOrphanConfigurations(settings, configurations)
    }

    /**
     * Deletes orphaned IDEA-owned and auto-generated project-info profiles from the shared store when
     * IDEA has at least one persisted usable configuration, while preserving CLI-created profiles.
     */
    private fun pruneOrphanConfigurations(
        activeSettings: List<RunnerAndConfigurationSettings>,
        persistedConfigurations: List<CliRunConfiguration>,
    ) {
        if (migrator.shouldAdoptExistingStoreInIdea()) {
            return
        }
        if (persistedConfigurations.isEmpty() || !hasUsableConfiguration(activeSettings)) {
            return
        }
        val activeIds = HashSet<String>()
        activeSettings.mapNotNullTo(activeIds) { it.cliRunConfigurationId()?.takeIf(::isUuid) }
        persistedConfigurations.mapTo(activeIds) { it.id }
        if (activeIds.isEmpty()) {
            return
        }
        val storedConfigurations = try {
            store.loadAll()
        } catch (e: Throwable) {
            logger.warn("Load CLI run configurations for orphan pruning failed", e)
            return
        }
        var deletedAny = false
        for (stored in storedConfigurations) {
            if (stored.id in activeIds) continue
            if (stored.generatedBy != GENERATED_BY_IDEA && stored.generatedBy != GENERATED_BY_PROJECT_INFO) continue
            if (deleteConfiguration(stored.id, stored.name)) {
                deletedAny = true
            }
        }
        if (deletedAny && store.loadCurrent() == null) {
            resolveFallbackCurrentId(activeSettings)?.let(::selectConfiguration)
        }
    }

    private fun resolveFallbackCurrentId(remainingSettings: List<RunnerAndConfigurationSettings>): String? {
        val storedIds = try {
            store.loadAll().map { it.id }
        } catch (e: Throwable) {
            logger.warn("Load CLI run configurations for pointer recovery failed", e)
            return null
        }
        if (storedIds.isEmpty()) {
            return null
        }
        val storedIdSet = storedIds.toSet()
        val selectedId = runManager.selectedConfiguration
            ?.takeIf { selected -> remainingSettings.any { isSameConfiguration(it, selected) } }
            ?.cliRunConfigurationId()
            ?.takeIf { it in storedIdSet }
        if (selectedId != null) {
            return selectedId
        }
        val remainingIdeaId = remainingSettings
            .asSequence()
            .mapNotNull { it.cliRunConfigurationId() }
            .firstOrNull { it in storedIdSet }
        return remainingIdeaId ?: storedIds.first()
    }

    private fun saveConfiguration(configuration: CliRunConfiguration) {
        try {
            store.save(configuration)
        } catch (e: Throwable) {
            logger.warn("Save CLI run configuration failed, configuration=${configuration.name}", e)
        }
    }

    private fun deleteConfiguration(id: String, name: String): Boolean {
        return try {
            val deleted = store.delete(id)
            if (deleted) {
                logger.debug("Deleted stale CLI run configuration $name, id=$id")
            }
            deleted
        } catch (e: Throwable) {
            logger.warn("Delete CLI run configuration failed, configuration=$name, id=$id", e)
            false
        }
    }

    private fun selectConfiguration(id: String): Boolean {
        return try {
            store.select(id)
            true
        } catch (e: Throwable) {
            logger.warn("Select CLI run configuration failed, id=$id", e)
            false
        }
    }

    /** Resolves the shared profile of an IDEA configuration, or null when no source confirms its identity. */
    private fun toCliConfiguration(
        settings: RunnerAndConfigurationSettings,
        projectInfo: JuggProjectInfo,
        reassignedOptions: Set<JuggRunConfigurationOptions>? = null,
    ): CliRunConfiguration? {
        val ideaConfiguration = settings.configuration as? JuggRunConfiguration ?: return null
        val options = ideaConfiguration.state ?: return null
        val reassigned = reassignedOptions ?: deduplicateConfigurationIds(
            runManager.getConfigurationSettingsList(JuggConfigurationType::class.java) + settings,
            preferredNonOwner = settings,
        )
        val id = options.cliRunConfigurationId?.takeIf(::isUuid) ?: UUID.randomUUID().toString().also {
            options.cliRunConfigurationId = it
        }
        val knownIdentity = if (options in reassigned) {
            null
        } else {
            store.load(id)?.let { it.moduleName to it.variant }
        }
        val identity = CliRunConfigurationGenerator.resolveBuildIdentity(
            projectInfo,
            options.compileCommand.orEmpty(),
            knownIdentity,
        ) ?: run {
            logger.debug("Skip importing Jugg configuration ${settings.name} because its build identity is unknown")
            return null
        }
        return CliRunConfiguration(
            id = id,
            name = settings.name,
            generatedBy = "idea",
            generatedAt = System.currentTimeMillis(),
            moduleName = identity.first,
            variant = identity.second,
            buildTarget = if (options.enableAndroidTest) BuildTarget.ANDROID_TEST else BuildTarget.APP,
            compileCommand = options.compileCommand.orEmpty(),
            outputApkName = options.outputApkName.orEmpty(),
        ).withRemoteOptions(options)
    }

    /**
     * Reassigns fresh ids to duplicate Jugg configurations sharing an existing cliRunConfigurationId.
     * Returns the options instances whose ids were reassigned so callers do not inherit the original stored identity.
     */
    private fun deduplicateConfigurationIds(
        settings: List<RunnerAndConfigurationSettings>,
        preferredNonOwner: RunnerAndConfigurationSettings? = null,
    ): Set<JuggRunConfigurationOptions> {
        val uniqueSettings = mutableListOf<RunnerAndConfigurationSettings>()
        settings.forEach { candidate ->
            if (candidate.configuration is JuggRunConfiguration &&
                uniqueSettings.none { isSameConfiguration(it, candidate) }
            ) {
                uniqueSettings += candidate
            }
        }
        val usedIds = uniqueSettings.mapNotNull { it.cliRunConfigurationId()?.takeIf(::isUuid) }.toMutableSet()
        val reassigned = Collections.newSetFromMap(IdentityHashMap<JuggRunConfigurationOptions, Boolean>())
        val groupedById = uniqueSettings
            .mapNotNull { setting -> setting.cliRunConfigurationId()?.takeIf(::isUuid)?.let { it to setting } }
            .groupBy({ it.first }, { it.second })

        for ((id, group) in groupedById) {
            if (group.size <= 1) continue
            val owner = selectIdOwner(id, group, preferredNonOwner)
            for (candidate in group) {
                if (isSameConfiguration(candidate, owner)) continue
                val options = (candidate.configuration as? JuggRunConfiguration)?.state ?: continue
                val freshId = nextUnusedUuid(usedIds)
                options.cliRunConfigurationId = freshId
                reassigned += options
                logger.debug("Reassigned duplicate cliRunConfigurationId for ${candidate.name}, " +
                        "oldId=$id, newId=$freshId")
            }
        }
        return reassigned
    }

    private fun selectIdOwner(
        id: String,
        group: List<RunnerAndConfigurationSettings>,
        preferredNonOwner: RunnerAndConfigurationSettings?,
    ): RunnerAndConfigurationSettings {
        val stored = runCatching { store.load(id) }.getOrNull()
        return group.maxByOrNull { candidate ->
            ownerMatchScore(id, candidate, stored, preferredNonOwner)
        } ?: group.first()
    }

    private fun ownerMatchScore(
        id: String,
        candidate: RunnerAndConfigurationSettings,
        stored: CliRunConfiguration?,
        preferredNonOwner: RunnerAndConfigurationSettings?,
    ): Int {
        var score = 0
        val command = candidate.compileCommand().orEmpty().trim()
        if (expectedStableId(command) == id) {
            score += 16
        }
        if (stored != null) {
            if (command == stored.compileCommand.trim()) {
                score += 8
            }
            if (candidate.name == stored.name) {
                score += 4
            }
            if (candidate.outputApkName().orEmpty().trim() == stored.outputApkName.trim()) {
                score += 2
            }
        }
        if (preferredNonOwner != null && !isSameConfiguration(candidate, preferredNonOwner)) {
            score += 1
        }
        return score
    }

    private fun expectedStableId(compileCommand: String): String? {
        val command = generatedCommand(compileCommand) ?: return null
        return CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = command.modulePath,
            moduleName = command.modulePath.trim(':').replace(':', '.'),
            variant = command.variant,
            outputApkName = "",
        ).id
    }

    private fun nextUnusedUuid(usedIds: MutableSet<String>): String {
        while (true) {
            val candidate = UUID.randomUUID().toString()
            if (usedIds.add(candidate)) {
                return candidate
            }
        }
    }

    private fun isSameConfiguration(
        first: RunnerAndConfigurationSettings,
        second: RunnerAndConfigurationSettings,
    ): Boolean {
        return first === second || first.configuration === second.configuration
    }

    /** Copies effective IDEA remote and custom APK script settings without changing the confirmed build identity or provenance. */
    private fun CliRunConfiguration.withRemoteOptions(options: JuggRunConfigurationOptions): CliRunConfiguration {
        return copy(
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
            syncMode = options.syncMode.orEmpty(),
            environmentVariables = options.environmentVariables.orEmpty(),
            remoteSyncExcludePatterns = options.remoteSyncExcludePatterns.orEmpty(),
            isRemoteSyncExcludePatternsCustomized = options.isRemoteSyncExcludePatternsCustomized,
            enableCustomApkInstallScript = options.enableCustomApkInstallScript,
            customApkInstallScript = options.customApkInstallScript.orEmpty(),
            enableCustomApkSignScript = options.enableCustomApkSignScript,
            customApkSignScript = options.customApkSignScript.orEmpty(),
        )
    }

    private fun RunnerAndConfigurationSettings.compileCommand(): String? {
        return (configuration as? JuggRunConfiguration)?.state?.compileCommand
    }

    private fun RunnerAndConfigurationSettings.outputApkName(): String? {
        return (configuration as? JuggRunConfiguration)?.state?.outputApkName
    }

    private fun RunnerAndConfigurationSettings.cliRunConfigurationId(): String? {
        return (configuration as? JuggRunConfiguration)?.state?.cliRunConfigurationId
    }

    private fun CliRunConfiguration.applyTo(options: JuggRunConfigurationOptions) {
        options.cliRunConfigurationId = id
        options.compileCommand = compileCommand
        options.outputApkName = outputApkName
        options.isRemoteCompile = isRemoteCompile
        options.isSyncAllProjects = isSyncAllProjects
        options.remoteSshUser = remoteSshUser
        options.remoteSshPassword = remoteSshPassword
        options.remoteSshIp = remoteSshIp
        options.remoteSshPort = remoteSshPort
        options.localToRemoteIftConfigName = localToRemoteIftConfigName
        options.localToRemoteSyncPath = localToRemoteSyncPath
        options.remoteSyncPath = remoteSyncPath
        options.remoteToLocalIftConfigName = remoteToLocalIftConfigName
        options.remoteToLocalSyncPath = remoteToLocalSyncPath
        options.httpProxyIp = httpProxyIp
        options.httpProxyPort = httpProxyPort
        options.syncMode = syncMode
        options.environmentVariables = environmentVariables
        options.enableAndroidTest = buildTarget == BuildTarget.ANDROID_TEST
        options.remoteSyncExcludePatterns = remoteSyncExcludePatterns
        options.isRemoteSyncExcludePatternsCustomized = isRemoteSyncExcludePatternsCustomized
        options.enableCustomApkInstallScript = enableCustomApkInstallScript
        options.customApkInstallScript = customApkInstallScript
        options.enableCustomApkSignScript = enableCustomApkSignScript
        options.customApkSignScript = customApkSignScript
    }

    private fun isUuid(value: String): Boolean {
        return runCatching { UUID.fromString(value) }.isSuccess
    }

    private data class ConfigurationTarget(
        val configuration: CliRunConfiguration,
        val baseName: String? = null,
        val variantName: String? = null,
    )

    private data class GeneratedCommand(val modulePath: String, val variant: String)

    companion object {
        private const val GENERATED_BY_IDEA = "idea"
        private const val GENERATED_BY_PROJECT_INFO = "gradle-project-info"
    }
}
