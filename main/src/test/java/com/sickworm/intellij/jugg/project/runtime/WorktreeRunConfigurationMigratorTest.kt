package com.sickworm.intellij.jugg.project.runtime

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.FullBuildInfoSerializer
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.gradle.compile.SyncFileCommand
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Verifies linked-worktree discovery, source ranking, migration, idempotency, and rsync exclusion. */
class WorktreeRunConfigurationMigratorTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val logger = Logger.getInstance("WorktreeRunConfigurationMigratorTest")

    @Test
    fun `migrates all run configurations and androidTest flag from main repo to new linked worktree`() {
        val mainRepo = initGitRepo("main_repo")
        val mainPathManager = JuggPathManager(mainRepo)
        val mainStore = CliRunConfigurationStore(mainPathManager)

        val appConfig = sampleConfig(
            name = "app debug",
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
        )
        val androidTestConfig = sampleConfig(
            name = "app androidTest",
            buildTarget = BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug -PcustomFlag=1",
            outputApkName = "custom/out/*.apk",
            isRemoteCompile = true,
            remoteSshIp = "10.0.0.8",
            remoteSshPort = 2222,
            remoteSshUser = "dev",
            remoteSshPassword = "secret",
            syncMode = SyncMode.RSYNC_SIMPLE.modeName,
            environmentVariables = "ENV_A=1",
            enableCustomApkInstallScript = true,
            customApkInstallScript = "./scripts/install.sh",
            enableCustomApkSignScript = true,
            customApkSignScript = "./scripts/sign.sh",
        )
        mainStore.save(appConfig)
        mainStore.save(androidTestConfig)
        mainStore.select(androidTestConfig.id)

        val worktreeDir = addWorktree(mainRepo, "wt_feature", "feature/android-test")
        val wtPathManager = JuggPathManager(worktreeDir)
        val wtStore = CliRunConfigurationStore(wtPathManager)

        assertTrue(GitManager(worktreeDir).isLinkedWorktree)
        assertFalse(GitManager(mainRepo).isLinkedWorktree)

        val result = WorktreeRunConfigurationMigrator(wtPathManager, wtStore, logger)
            .migrateIfEligible(ideaAdopted = false)

        assertTrue(result.migrated)
        assertEquals(2, result.configurations.size)
        assertEquals(androidTestConfig.id, result.selectedConfigurationId)
        assertEquals(mainRepo.canonicalFile, result.sourceProjectDir?.canonicalFile)
        assertTrue(result.summaryMessage.orEmpty().contains("Android test enabled"))

        val migratedAll = wtStore.loadAll().associateBy { it.id }
        assertEquals(setOf(appConfig.id, androidTestConfig.id), migratedAll.keys)
        val migratedCurrent = wtStore.loadCurrent()!!
        assertEquals(androidTestConfig.id, migratedCurrent.id)
        assertEquals(BuildTarget.ANDROID_TEST, migratedCurrent.buildTarget)
        assertEquals("./gradlew :app:assembleDebug -PcustomFlag=1", migratedCurrent.compileCommand)
        assertEquals("custom/out/*.apk", migratedCurrent.outputApkName)
        assertTrue(migratedCurrent.isRemoteCompile)
        assertEquals("10.0.0.8", migratedCurrent.remoteSshIp)
        assertEquals("secret", migratedCurrent.remoteSshPassword)
        assertEquals("ENV_A=1", migratedCurrent.environmentVariables)
        assertTrue(migratedCurrent.enableCustomApkInstallScript)
        assertEquals("./scripts/install.sh", migratedCurrent.customApkInstallScript)
        assertTrue(migratedCurrent.enableCustomApkSignScript)
        assertEquals("./scripts/sign.sh", migratedCurrent.customApkSignScript)

        val initState = WorktreeRunConfigurationMigrator(wtPathManager, wtStore, logger).readInitState()
        assertNotNull(initState)
        assertEquals(RunConfigurationInitStatus.MIGRATED, initState?.status)
        assertFalse(initState?.ideaAdopted ?: true)
        val initJson = wtPathManager.runConfigurationInitFile.readText(Charsets.UTF_8)
        assertFalse("Init marker must not store passwords", initJson.contains("secret"))
        assertFalse("Init marker must not store scripts", initJson.contains("install.sh"))
    }

    @Test
    fun `prefers sibling worktree with newer full build over main worktree`() {
        val mainRepo = initGitRepo("ranking_main")
        val siblingWt = addWorktree(mainRepo, "ranking_wt_old", "branch-a")
        val targetWt = addWorktree(mainRepo, "ranking_wt_new", "branch-b")

        val mainPath = JuggPathManager(mainRepo)
        val mainStore = CliRunConfigurationStore(mainPath)
        val mainConfig = sampleConfig(name = "main app", buildTarget = BuildTarget.APP)
        mainStore.save(mainConfig)
        mainStore.select(mainConfig.id)
        writeFullBuildInfo(mainPath, FullBuildInfo(mainConfig.compileCommand, BuildTarget.APP, createdAt = 1000L))

        val siblingPath = JuggPathManager(siblingWt)
        val siblingStore = CliRunConfigurationStore(siblingPath)
        val siblingConfig = sampleConfig(name = "sibling androidTest", buildTarget = BuildTarget.ANDROID_TEST)
        siblingStore.save(siblingConfig)
        siblingStore.select(siblingConfig.id)
        writeFullBuildInfo(siblingPath, FullBuildInfo(siblingConfig.compileCommand, BuildTarget.ANDROID_TEST, createdAt = 5000L))

        val targetPath = JuggPathManager(targetWt)
        val targetStore = CliRunConfigurationStore(targetPath)
        val result = WorktreeRunConfigurationMigrator(targetPath, targetStore, logger)
            .migrateIfEligible(ideaAdopted = true)

        assertTrue(result.migrated)
        assertEquals(siblingWt.canonicalFile, result.sourceProjectDir?.canonicalFile)
        assertEquals(siblingConfig.id, targetStore.loadCurrent()?.id)
        assertEquals(BuildTarget.ANDROID_TEST, targetStore.loadCurrent()?.buildTarget)
    }

    @Test
    fun `maps subdirectory gradle project to matching subdirectory only`() {
        val mainRepo = initGitRepo("subdir_repo", subdirs = listOf("android", "sample"))
        val mainAndroid = File(mainRepo, "android")
        val mainSample = File(mainRepo, "sample")

        val androidConfig = sampleConfig(name = "android test", buildTarget = BuildTarget.ANDROID_TEST)
        CliRunConfigurationStore(JuggPathManager(mainAndroid)).apply {
            save(androidConfig)
            select(androidConfig.id)
        }
        val sampleConfig = sampleConfig(name = "sample app", buildTarget = BuildTarget.APP)
        CliRunConfigurationStore(JuggPathManager(mainSample)).apply {
            save(sampleConfig)
            select(sampleConfig.id)
        }

        val wtRepo = addWorktree(mainRepo, "subdir_wt", "feat/subdir")
        val wtAndroid = File(wtRepo, "android")
        val wtAndroidPath = JuggPathManager(wtAndroid)
        val wtAndroidStore = CliRunConfigurationStore(wtAndroidPath)

        val result = WorktreeRunConfigurationMigrator(wtAndroidPath, wtAndroidStore, logger)
            .migrateIfEligible(ideaAdopted = true)

        assertTrue(result.migrated)
        assertEquals(mainAndroid.canonicalFile, result.sourceProjectDir?.canonicalFile)
        assertEquals(androidConfig.id, wtAndroidStore.loadCurrent()?.id)
        assertEquals(BuildTarget.ANDROID_TEST, wtAndroidStore.loadCurrent()?.buildTarget)
    }

    @Test
    fun `does not re-migrate after gradle clean or when corrupt local config exists`() {
        val mainRepo = initGitRepo("idempotent_main")
        val mainConfig = sampleConfig(name = "main test", buildTarget = BuildTarget.ANDROID_TEST)
        CliRunConfigurationStore(JuggPathManager(mainRepo)).apply {
            save(mainConfig)
            select(mainConfig.id)
        }

        val wtClean = addWorktree(mainRepo, "idempotent_wt_clean", "feat/clean")
        val wtCleanPath = JuggPathManager(wtClean)
        val wtCleanStore = CliRunConfigurationStore(wtCleanPath)
        val migrator = WorktreeRunConfigurationMigrator(wtCleanPath, wtCleanStore, logger)

        assertTrue(migrator.migrateIfEligible(ideaAdopted = true).migrated)
        // Simulate ./gradlew clean wiping build/ while .gradle/jugg/run_configuration_init.json survives.
        wtCleanPath.juggRootDir.deleteRecursively()
        assertFalse(migrator.migrateIfEligible(ideaAdopted = true).migrated)
        assertNull(wtCleanStore.loadCurrent())

        // Corrupt local JSON file and corrupt init marker are preserved with warning without locking out migration.
        val wtCorrupt = addWorktree(mainRepo, "idempotent_wt_corrupt", "feat/corrupt")
        val wtCorruptPath = JuggPathManager(wtCorrupt)
        val wtCorruptStore = CliRunConfigurationStore(wtCorruptPath)
        wtCorruptPath.runConfigurationsDir.mkdirs()
        val corruptConfigFile = File(wtCorruptPath.runConfigurationsDir, "corrupt.json").apply {
            writeText("{not valid json")
        }
        wtCorruptPath.runConfigurationInitFile.apply {
            parentFile.mkdirs()
            writeText("{corrupt init marker")
        }

        assertTrue(WorktreeRunConfigurationMigrator(wtCorruptPath, wtCorruptStore, logger)
            .migrateIfEligible(ideaAdopted = true).migrated)
        assertTrue("Corrupt config file must be preserved untouched", corruptConfigFile.isFile)
        assertEquals(mainConfig.id, wtCorruptStore.loadCurrent()?.id)

        // Unbuilt auto-generated gradle-project-info default is upgradeable from sibling.
        val wtAutoDefault = addWorktree(mainRepo, "idempotent_wt_auto_default", "feat/auto-default")
        val wtAutoPath = JuggPathManager(wtAutoDefault)
        val wtAutoStore = CliRunConfigurationStore(wtAutoPath)
        val autoDefault = sampleConfig(name = "app debug", buildTarget = BuildTarget.APP)
            .copy(generatedBy = "gradle-project-info")
        wtAutoStore.save(autoDefault)
        wtAutoStore.select(autoDefault.id)
        WorktreeRunConfigurationMigrator(wtAutoPath, wtAutoStore, logger)
            .markInitialized(ideaAdopted = false, autoDefaultOnly = true)

        val upgraded = WorktreeRunConfigurationMigrator(wtAutoPath, wtAutoStore, logger)
            .migrateIfEligible(ideaAdopted = false)
        assertTrue(upgraded.migrated)
        assertEquals(mainConfig.id, wtAutoStore.loadCurrent()?.id)
        assertNull("Replaced auto-default config should be removed", wtAutoStore.load(autoDefault.id))
    }

    @Test
    fun `does not migrate for non-worktree repo or unrelated repository`() {
        val plainDir = temporaryFolder.newFolder("plain_project")
        val plainPath = JuggPathManager(plainDir)
        val plainStore = CliRunConfigurationStore(plainPath)
        assertFalse(WorktreeRunConfigurationMigrator(plainPath, plainStore, logger)
            .migrateIfEligible(ideaAdopted = true).migrated)

        val mainRepo = initGitRepo("standalone_main")
        val mainPath = JuggPathManager(mainRepo)
        val mainStore = CliRunConfigurationStore(mainPath)
        assertFalse(WorktreeRunConfigurationMigrator(mainPath, mainStore, logger)
            .migrateIfEligible(ideaAdopted = true).migrated)
    }

    @Test
    fun `migrates run configurations from Google repo reference workspace`() {
        val mainWs = initRepoWorkspace("repo_main_ws", projectRelPath = "android", projectName = "jojo-android")
        val mainAndroid = File(mainWs, "android")
        val appConfig = sampleConfig(name = "app debug", buildTarget = BuildTarget.APP)
        val androidTestConfig = sampleConfig(
            name = "jugg:app",
            buildTarget = BuildTarget.ANDROID_TEST,
            isRemoteCompile = true,
            remoteSshIp = "10.0.0.9",
        )
        CliRunConfigurationStore(JuggPathManager(mainAndroid)).apply {
            save(appConfig)
            save(androidTestConfig)
            select(androidTestConfig.id)
        }

        val refWs = initRepoWorkspace(
            name = "repo_ref_ws",
            projectRelPath = "android",
            projectName = "jojo-android",
            referenceWorkspace = mainWs,
            writeManifestReference = true,
            writeAlternates = true,
        )
        val refAndroid = File(refWs, "android")

        assertFalse(GitManager(mainAndroid).isRepoReferenceWorktree)
        assertTrue(GitManager(refAndroid).isRepoReferenceWorktree)
        assertFalse(GitManager(refAndroid).isLinkedWorktree)

        val refPath = JuggPathManager(refAndroid)
        val refStore = CliRunConfigurationStore(refPath)
        val result = WorktreeRunConfigurationMigrator(refPath, refStore, logger)
            .migrateIfEligible(ideaAdopted = false)

        assertTrue(result.migrated)
        assertEquals(mainAndroid.canonicalFile, result.sourceProjectDir?.canonicalFile)
        assertEquals(2, result.configurations.size)
        assertEquals(androidTestConfig.id, result.selectedConfigurationId)
        val current = refStore.loadCurrent()!!
        assertEquals(BuildTarget.ANDROID_TEST, current.buildTarget)
        assertEquals("10.0.0.9", current.remoteSshIp)
    }

    @Test
    fun `discovers repo reference via alternates alone and skips standalone or mismatched repo`() {
        val mainWs = initRepoWorkspace("repo_alt_main", projectRelPath = "packages/android", projectName = "jojo-android")
        val mainAndroid = File(mainWs, "packages/android")
        val mainConfig = sampleConfig(name = "main androidTest", buildTarget = BuildTarget.ANDROID_TEST)
        CliRunConfigurationStore(JuggPathManager(mainAndroid)).apply {
            save(mainConfig)
            select(mainConfig.id)
        }

        val alternatesOnlyWs = initRepoWorkspace(
            name = "repo_alt_only",
            projectRelPath = "packages/android",
            projectName = "jojo-android",
            referenceWorkspace = mainWs,
            writeManifestReference = false,
            writeAlternates = true,
        )
        val altAndroid = File(alternatesOnlyWs, "packages/android")
        val altPath = JuggPathManager(altAndroid)
        val altStore = CliRunConfigurationStore(altPath)
        val altResult = WorktreeRunConfigurationMigrator(altPath, altStore, logger)
            .migrateIfEligible(ideaAdopted = true)
        assertTrue(altResult.migrated)
        assertEquals(mainAndroid.canonicalFile, altResult.sourceProjectDir?.canonicalFile)
        assertEquals(BuildTarget.ANDROID_TEST, altStore.loadCurrent()?.buildTarget)

        val independentWs = initRepoWorkspace("repo_independent", projectRelPath = "packages/android", projectName = "jojo-android")
        val independentAndroid = File(independentWs, "packages/android")
        assertFalse(GitManager(independentAndroid).isRepoReferenceWorktree)
        assertFalse(WorktreeRunConfigurationMigrator(
            JuggPathManager(independentAndroid),
            CliRunConfigurationStore(JuggPathManager(independentAndroid)),
            logger,
        ).migrateIfEligible(ideaAdopted = true).migrated)

        val mismatchedWs = initRepoWorkspace(
            name = "repo_mismatched",
            projectRelPath = "packages/android",
            projectName = "other-android",
            remoteUrl = "https://example.com/other/other-android",
            referenceWorkspace = mainWs,
            writeManifestReference = true,
            writeAlternates = false,
        )
        val mismatchedAndroid = File(mismatchedWs, "packages/android")
        assertFalse(GitManager(mismatchedAndroid).isRepoReferenceWorktree)
        assertFalse(WorktreeRunConfigurationMigrator(
            JuggPathManager(mismatchedAndroid),
            CliRunConfigurationStore(JuggPathManager(mismatchedAndroid)),
            logger,
        ).migrateIfEligible(ideaAdopted = true).migrated)

        // Same projectname with explicitly conflicting origin.url must be rejected even when alternates match.
        val urlConflictWs = initRepoWorkspace(
            name = "repo_url_conflict",
            projectRelPath = "packages/android",
            projectName = "jojo-android",
            remoteUrl = "https://example.com/different-org/jojo-android",
            referenceWorkspace = mainWs,
            writeManifestReference = true,
            writeAlternates = true,
        )
        val urlConflictAndroid = File(urlConflictWs, "packages/android")
        assertFalse(GitManager(urlConflictAndroid).isRepoReferenceWorktree)
    }

    @Test
    fun `empty init marker is ignored, corrupt same-id config file is preserved, and blank-command sibling is skipped`() {
        val mainRepo = initGitRepo("migrator_corrupt_main")
        val mainConfig = sampleConfig(name = "Main Config", buildTarget = BuildTarget.APP)
        CliRunConfigurationStore(JuggPathManager(mainRepo)).apply {
            save(mainConfig)
            select(mainConfig.id)
        }

        // Another sibling with only blank compileCommand must be ignored as a migration candidate.
        val blankSibling = addWorktree(mainRepo, "migrator_blank_sibling", "feat/blank-sib")
        val blankConfig = sampleConfig(name = "Blank", buildTarget = BuildTarget.ANDROID_TEST, compileCommand = "   ")
        CliRunConfigurationStore(JuggPathManager(blankSibling)).apply {
            save(blankConfig)
            select(blankConfig.id)
        }
        writeFullBuildInfo(
            JuggPathManager(blankSibling),
            FullBuildInfo(null, BuildTarget.ANDROID_TEST, createdAt = Long.MAX_VALUE / 2),
        )

        val targetWt = addWorktree(mainRepo, "migrator_corrupt_target", "feat/corrupt-target")
        val targetPath = JuggPathManager(targetWt)
        val targetStore = CliRunConfigurationStore(targetPath)
        // Empty {} init marker must be treated as invalid/ignored rather than blocking migration.
        targetPath.runConfigurationInitFile.parentFile.mkdirs()
        targetPath.runConfigurationInitFile.writeText("{}", Charsets.UTF_8)
        // Corrupt file sharing the exact same ID as mainConfig must NOT be overwritten.
        targetPath.runConfigurationsDir.mkdirs()
        val corruptSameIdFile = File(targetPath.runConfigurationsDir, "${mainConfig.id}.json")
        corruptSameIdFile.writeText("{not-json", Charsets.UTF_8)

        val result = WorktreeRunConfigurationMigrator(targetPath, targetStore, logger)
            .migrateIfEligible(ideaAdopted = false)
        assertTrue("Expected migration to ignore empty {} marker and skip blank sibling", result.migrated)
        assertEquals(mainRepo.canonicalFile, result.sourceProjectDir?.canonicalFile)
        assertEquals("{not-json", corruptSameIdFile.readText(Charsets.UTF_8))
        val migratedCurrent = targetStore.loadCurrent()!!
        assertEquals("Main Config", migratedCurrent.name)
        assertTrue("Migrated config colliding with corrupt file must get a fresh ID", migratedCurrent.id != mainConfig.id)
    }

    @Test
    fun `discovers main repo checkout from native git worktree created inside Google repo project`() {
        val mainWs = initRepoWorkspace("repo_native_wt_main", projectRelPath = "android", projectName = "jojo-android")
        val mainAndroid = File(mainWs, "android")
        val mainConfig = sampleConfig(name = "repo main test", buildTarget = BuildTarget.ANDROID_TEST)
        CliRunConfigurationStore(JuggPathManager(mainAndroid)).apply {
            save(mainConfig)
            select(mainConfig.id)
        }

        val nativeWt = addWorktree(mainAndroid, "repo_native_wt_child", "feat/native-wt")
        assertTrue(GitManager(nativeWt).isLinkedWorktree)

        val wtPath = JuggPathManager(nativeWt)
        val wtStore = CliRunConfigurationStore(wtPath)
        val result = WorktreeRunConfigurationMigrator(wtPath, wtStore, logger)
            .migrateIfEligible(ideaAdopted = false)

        assertTrue(result.migrated)
        assertEquals(mainAndroid.canonicalFile, result.sourceProjectDir?.canonicalFile)
        assertEquals(BuildTarget.ANDROID_TEST, wtStore.loadCurrent()?.buildTarget)
    }

    @Test
    fun `rsync rules exclude run_configuration_init json before dot-gradle jugg wildcard include`() {
        val tokens = SyncFileCommand.getRsyncArgumentTokens("app", emptyList())
        val excludeIdx = tokens.indexOf("--exclude=/app/.gradle/jugg/run_configuration_init.json")
        val includeAllIdx = tokens.indexOf("--include=/app/.gradle/jugg/**")
        assertTrue("Expected rsync tokens to exclude run_configuration_init.json, got: $tokens", excludeIdx >= 0)
        assertTrue("Exclude must precede wildcard include, got: $tokens", excludeIdx < includeAllIdx)

        val pushArgs = JuggPathManager.RSYNC_PUSH_CONFIG_DIR_ARGUMENTS
        val pushExcludeIdx = pushArgs.indexOf("--exclude='/.gradle/jugg/run_configuration_init.json'")
        val pushIncludeIdx = pushArgs.indexOf("--include='/.gradle/jugg/**'")
        assertTrue("Expected RSYNC_PUSH_CONFIG_DIR_ARGUMENTS to exclude run_configuration_init.json", pushExcludeIdx >= 0)
        assertTrue("Exclude must precede wildcard include in RSYNC_PUSH_CONFIG_DIR_ARGUMENTS", pushExcludeIdx < pushIncludeIdx)
    }

    private fun sampleConfig(
        name: String,
        buildTarget: BuildTarget,
        compileCommand: String = "./gradlew :app:assembleDebug",
        outputApkName: String = "app/build/outputs/apk/debug/*.apk",
        isRemoteCompile: Boolean = false,
        remoteSshIp: String = "",
        remoteSshPort: Int = 0,
        remoteSshUser: String = "",
        remoteSshPassword: String = "",
        syncMode: String = SyncMode.RSYNC_SIMPLE.modeName,
        environmentVariables: String = "",
        enableCustomApkInstallScript: Boolean = false,
        customApkInstallScript: String = "",
        enableCustomApkSignScript: Boolean = false,
        customApkSignScript: String = "",
    ): CliRunConfiguration {
        return CliRunConfiguration(
            id = UUID.randomUUID().toString(),
            name = name,
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = buildTarget,
            compileCommand = compileCommand,
            outputApkName = outputApkName,
            isRemoteCompile = isRemoteCompile,
            remoteSshUser = remoteSshUser,
            remoteSshPassword = remoteSshPassword,
            remoteSshIp = remoteSshIp,
            remoteSshPort = remoteSshPort,
            syncMode = syncMode,
            environmentVariables = environmentVariables,
            enableCustomApkInstallScript = enableCustomApkInstallScript,
            customApkInstallScript = customApkInstallScript,
            enableCustomApkSignScript = enableCustomApkSignScript,
            customApkSignScript = customApkSignScript,
        )
    }

    private fun writeFullBuildInfo(pathManager: JuggPathManager, info: FullBuildInfo) {
        pathManager.compileContextDbDir.mkdirs()
        File(pathManager.compileContextDbDir, "full_build_info.json")
            .writeText(FullBuildInfoSerializer().serialize(info), Charsets.UTF_8)
    }

    private fun initGitRepo(name: String, subdirs: List<String> = emptyList()): File {
        val dir = temporaryFolder.newFolder(name)
        runGit(dir, "init")
        runGit(dir, "config", "user.email", "test@example.com")
        runGit(dir, "config", "user.name", "Test")
        File(dir, "README.md").writeText("init\n")
        subdirs.forEach { sub ->
            val subDir = File(dir, sub).apply { mkdirs() }
            File(subDir, "settings.gradle").writeText("rootProject.name = '$sub'\n")
        }
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-m", "initial")
        return dir
    }

    private fun addWorktree(mainRepo: File, dirName: String, branchName: String): File {
        val wtDir = File(temporaryFolder.root, dirName)
        runGit(mainRepo, "worktree", "add", "-b", branchName, wtDir.absolutePath)
        return wtDir
    }

    private fun initRepoWorkspace(
        name: String,
        projectRelPath: String,
        projectName: String,
        remoteUrl: String = "https://example.com/jojo/$projectName",
        referenceWorkspace: File? = null,
        writeManifestReference: Boolean = false,
        writeAlternates: Boolean = false,
    ): File {
        val ws = temporaryFolder.newFolder(name)
        val repoDir = File(ws, ".repo").apply { mkdirs() }
        val projectGitDir = File(repoDir, "projects/$projectRelPath.git").apply { mkdirs() }
        val projectObjectsDir = File(repoDir, "project-objects/$projectName.git/objects").apply { mkdirs() }
        val projectDir = File(ws, projectRelPath).apply { mkdirs() }

        runGit(projectDir, "init", "--separate-git-dir", projectGitDir.absolutePath)
        // Replace `.git` pointer file with a Google repo style symlink to `.repo/projects/<rel>.git`.
        val dotGit = File(projectDir, ".git")
        dotGit.delete()
        val relGitTarget = projectDir.toPath().relativize(projectGitDir.toPath())
        Files.createSymbolicLink(dotGit.toPath(), relGitTarget)

        // Move objects directory into `.repo/project-objects/<projectName>.git/objects` and symlink it.
        val localObjects = File(projectGitDir, "objects")
        localObjects.copyRecursively(projectObjectsDir, overwrite = true)
        localObjects.deleteRecursively()
        val relObjectsTarget = projectGitDir.toPath().relativize(projectObjectsDir.toPath())
        Files.createSymbolicLink(localObjects.toPath(), relObjectsTarget)

        runGit(projectDir, "config", "user.email", "test@example.com")
        runGit(projectDir, "config", "user.name", "Test")
        runGit(projectDir, "config", "remote.origin.url", remoteUrl)
        runGit(projectDir, "config", "remote.origin.projectname", projectName)
        File(projectDir, "README.md").writeText("init\n")
        runGit(projectDir, "add", ".")
        runGit(projectDir, "commit", "-m", "initial")

        if (referenceWorkspace != null) {
            if (writeManifestReference) {
                val manifestsGitDir = File(repoDir, "manifests.git").apply { mkdirs() }
                File(manifestsGitDir, "config").writeText(
                    """
                    [core]
                        repositoryformatversion = 0
                    [repo]
                        reference = ${referenceWorkspace.canonicalPath}
                    """.trimIndent() + "\n",
                    Charsets.UTF_8,
                )
            }
            if (writeAlternates) {
                val refObjectsDir = File(referenceWorkspace, ".repo/project-objects/$projectName.git/objects")
                val alternatesFile = File(projectObjectsDir, "info/alternates")
                alternatesFile.parentFile.mkdirs()
                alternatesFile.writeText(refObjectsDir.canonicalPath + "\n", Charsets.UTF_8)
            }
        }
        return ws
    }

    private fun runGit(workingDir: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(workingDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, exitCode)
    }
}
