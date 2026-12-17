package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.context.ICompileEnvironmentSource
import com.sickworm.intellij.jugg.gradle.compile.CmdExecutor
import com.sickworm.intellij.jugg.gradle.compile.CompileProjectCommand
import com.sickworm.intellij.jugg.gradle.compile.GradleScriptWriter
import com.sickworm.intellij.jugg.gradle.compile.GradleWrapperRepairer
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.info.GradleProjectModelSource
import com.sickworm.intellij.jugg.project.info.ProjectModelLoadReason
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationGenerator
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.WorktreeRunConfigurationMigrator
import com.sickworm.intellij.jugg.project.runtime.withRemoteTemplate

/** Creates the first standalone profile and bootstraps Gradle project information when absent. */
class StandaloneProjectInitializer(
    private val pathManager: JuggPathManager,
    private val compileEnvironmentSource: ICompileEnvironmentSource,
    private val logger: Logger,
) {
    private val store = CliRunConfigurationStore(pathManager)
    private val migrator = WorktreeRunConfigurationMigrator(pathManager, store, logger)

    internal fun initialize(): StandaloneProjectInitializationResult {
        store.loadCurrent()?.let { return it.toResult("Standalone project is already initialized.") }
        val existingConfigs = store.loadAll()
        if (existingConfigs.isNotEmpty()) {
            val repaired = existingConfigs.first()
            store.select(repaired.id)
            migrator.markInitialized(ideaAdopted = false)
            return repaired.toResult("Standalone project is already initialized.")
        }
        val migration = migrator.migrateIfEligible(ideaAdopted = false)
        if (migration.migrated) {
            return StandaloneProjectInitializationResult(
                isSuccess = true,
                message = migration.summaryMessage ?: "Migrated run configurations from worktree.",
                migrationSummary = migration.summaryMessage,
            )
        }
        if (!pathManager.gradleProjectInfoFile.isFile && !fetchProjectInfo()) {
            return StandaloneProjectInitializationResult(
                false,
                "Unable to read Gradle project information. Check the compile log for details.",
            )
        }
        val projectInfo = GradleProjectModelSource(pathManager, logger)
            .load(ProjectModelLoadReason.INITIALIZE, BuildTarget.APP).projectInfo
            ?: return StandaloneProjectInitializationResult(
                false,
                "No Android application module was found in Gradle project information.",
            )
        return runCatching {
            val configuration = CliRunConfigurationGenerator.generate(projectInfo)
                .withRemoteTemplate(JuggSettings.defaultCompileSettings)
            store.save(configuration)
            store.select(configuration.id)
            migrator.markInitialized(ideaAdopted = false)
            configuration.toResult("Standalone project initialized successfully.")
        }.getOrElse {
            StandaloneProjectInitializationResult(false, it.message ?: "Standalone project initialization failed.")
        }
    }

    private fun fetchProjectInfo(): Boolean {
        GradleScriptWriter(pathManager, logger).writeInitGradleFile()
        val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val wrapper = if (isWindows) "gradlew.bat" else "./gradlew"
        // Use the built-in help task with --no-configure-on-demand so projects with product flavors or
        // custom build types evaluate every subproject and emit gradle_project_infos.json.
        val compileCommand = "$wrapper help --dry-run --no-daemon --no-configure-on-demand"
        GradleWrapperRepairer(logger).repairIfNeeded(
            pathManager.projectDir,
            compileCommand,
            normalizeGradlewLineEndings = !isWindows,
        )
        val compileEnv = compileEnvironmentSource.buildCompileEnv(logger)
        val command = CompileProjectCommand(
            compileCommand,
            pathManager.projectDir.path,
            pathManager.initGradleFilePath.path,
            logger = logger,
            compileEnv = compileEnv,
        )
        return CmdExecutor(logger, isLogAllDebug = true)
            .invoke(command, compileEnv) == 0 && pathManager.gradleProjectInfoFile.isFile
    }

    private fun com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration.toResult(message: String) =
        StandaloneProjectInitializationResult(true, message)
}

/** Describes the result of preparing a standalone compile profile on demand. */
internal data class StandaloneProjectInitializationResult(
    val isSuccess: Boolean,
    val message: String,
    val migrationSummary: String? = null,
)
