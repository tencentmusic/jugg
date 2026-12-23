package com.sickworm.intellij.jugg.deploy

import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.clearDir
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.deploy.data.IncrementalDeployDataDatabase
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.mock.*
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class DeployHistoryManagerTest {

    private val gitManager = GitManager(assetsAndroidDir)
    private val pathManager = JuggPathManager(projectInfo.projectRoot)
    private val fileChangesHandler = FileChangesHandler(pathManager.projectDir, pathManager.juggRootDir, logger)

    @Before
    fun checkoutDir() {
        clearBuild()
        pathManager.databaseDir.clearDir()
        Runtime.getRuntime().exec("git checkout $assetsAndroidDir").waitFor()
        gitManager.deleteGit()
    }

    @Test
    fun testHistoryDb() {
        val storageDir = pathManager.databaseDir
        gitManager.init() // we need init first after GitManager can search parent directory
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

        gitManager.deleteGit()
        assertFalse(historyManager.isRecoverFeatureAvailable)
        assertFalse(historyManager.hasBeenFullCompiled)

        gitManager.init()
        assertFalse(historyManager.isRecoverFeatureAvailable)
        assertFalse(historyManager.hasBeenFullCompiled)
        assertNull(historyManager.tryGetContextRecoverInfoFromDb())

        gitManager.addAllAndCommit("first commit")
        assertTrue(historyManager.isRecoverFeatureAvailable)
        assertFalse(historyManager.hasBeenFullCompiled)
        assertNull(historyManager.tryGetContextRecoverInfoFromDb())

        historyManager.reInitAfterFullCompiled(FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()), projectInfo.apkInfos, mapOf(mockModule.name to mockModule), System.currentTimeMillis())
        assertTrue(historyManager.hasBeenFullCompiled)
        val recoverInfo1 = historyManager.tryGetContextRecoverInfoFromDb()
        assertNotNull(recoverInfo1)
        assertTrue(recoverInfo1.deployedFiles.isEmpty())
        assertTrue(recoverInfo1.changedFiles.isEmpty())
        assertEquals(
            ApkInfoSerializer().serialize(projectInfo.projectRoot, projectInfo.apkInfos),
            ApkInfoSerializer().serialize(projectInfo.projectRoot, recoverInfo1.compileContextInfo.apkInfos),
        )
        assertTrue(recoverInfo1.compileContextInfo.moduleBuildPathInfos.isNotEmpty())

        changeAndRevert("MainActivity2.changeMethodReturn.java" to "MainActivity2.java") { files ->
            val changedFiles = files.map { file ->
                ChangedFile(CompileFile.Type.Java, file, File(assetsAndroidDir, "app/src/main/java"), mockModule)
            }
            assertEquals(1, historyManager.tryGetContextRecoverInfoFromDb()?.changedFiles?.size)
            historyManager.beforeIncrementalCompile(changedFiles)
            historyManager.updateHistoryOnAfterDeployed(emptyList())
            assertEquals(0, historyManager.tryGetContextRecoverInfoFromDb()?.changedFiles?.size)

            val deployHistoryFile = File(storageDir, "deploy_history.db/deploy_history.json")
            val deployHistoryData = DeployHistoryData.load(deployHistoryFile)
            assertNotNull(deployHistoryData?.fullCompileGitCommitHash)
            assertEquals(DeployHistoryData(
                deployHistoryData?.fullCompileGitCommitHash,
                emptyMap(),
                1,
                mapOf("app/src/main/java/com/example/myapplication/MainActivity2.java".systemBasedPath to
                        if (isWindows) 901992344 else 2808648208 // "/r/n" vs "/n"
                ),
                2,
                gitManager.getCurrentBranchName(),
            ), deployHistoryData)
        }

        changeAndRevert("MainActivity2.addMethod.java" to "MainActivity2.java") { files ->
            val changedFiles = files.map { file ->
                ChangedFile(CompileFile.Type.Java, file, File(assetsAndroidDir, "app/src/main/java"), mockModule)
            }
            assertEquals(1, historyManager.tryGetContextRecoverInfoFromDb()?.changedFiles?.size)
            historyManager.beforeIncrementalCompile(changedFiles)
            historyManager.updateHistoryOnAfterDeployed(emptyList())
            assertEquals(0, historyManager.tryGetContextRecoverInfoFromDb()?.changedFiles?.size)

            val deployHistoryFile = File(storageDir, "deploy_history.db/deploy_history.json")
            val deployHistoryData = DeployHistoryData.load(deployHistoryFile)
            assertNotNull(deployHistoryData?.fullCompileGitCommitHash)
            assertEquals(DeployHistoryData(
                deployHistoryData?.fullCompileGitCommitHash,
                emptyMap(),
                2,
                mapOf("app/src/main/java/com/example/myapplication/MainActivity2.java".systemBasedPath to
                        if (isWindows) 3934764329 else 1715140577 // "/r/n" vs "/n"
                ),
                2,
                gitManager.getCurrentBranchName(),
            ), deployHistoryData)
        }
    }

    @Test
    fun `deploy history persists gitBranch across full and incremental deploys and loads legacy v2 json`() {
        val tempRoot = Files.createTempDirectory("jugg_history_branch").toFile()
        try {
            File(tempRoot, "app/src/A.kt").apply { parentFile.mkdirs(); writeText("class A") }
            val runGit: (Array<out String>) -> Unit = { args ->
                val proc = ProcessBuilder(listOf("git") + args).directory(tempRoot).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText()
                check(proc.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
            }
            runGit(arrayOf("init", "-b", "main"))
            runGit(arrayOf("config", "user.email", "test@jugg.dev"))
            runGit(arrayOf("config", "user.name", "Jugg Test"))
            runGit(arrayOf("add", "."))
            runGit(arrayOf("commit", "-q", "-m", "initial"))

            val tempPathManager = JuggPathManager(tempRoot)
            val tempFileChangesHandler = FileChangesHandler(tempPathManager.projectDir, tempPathManager.juggRootDir, logger)
            val moduleA = mockModule.copy(name = "app", moduleRootDir = File(tempRoot, "app"), projectRootDir = tempRoot)
            val apkFile = File(tempRoot, "app/build/app-debug.apk").apply { parentFile.mkdirs(); writeText("apk") }
            val apkInfos = listOf(com.sickworm.intellij.jugg.apk.ApkInfo(apkFile, "com.example.branch"))
            val historyManager = DeployHistoryManager(tempPathManager, tempFileChangesHandler, logger)
            val historyFile = File(tempPathManager.deployHistoryDbDir, "deploy_history.json")

            // 1. Full build records active branch.
            historyManager.reInitAfterFullCompiled(
                FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()),
                apkInfos,
                mapOf(moduleA.name to moduleA),
                System.currentTimeMillis(),
            )
            assertEquals("main", DeployHistoryData.load(historyFile, isUseCache = false)?.gitBranch)

            // 2. Uncommitted/aborted incremental compile on another branch does not overwrite deploy_history.json.
            runGit(arrayOf("checkout", "-q", "-b", "feature/login"))
            historyManager.beforeIncrementalCompile(emptyList())
            assertEquals("main", DeployHistoryData.load(historyFile, isUseCache = false)?.gitBranch)

            // 3. Committed incremental deploy updates gitBranch to the deployed branch.
            historyManager.updateHistoryOnAfterDeployed(emptyList())
            assertEquals("feature/login", DeployHistoryData.load(historyFile, isUseCache = false)?.gitBranch)

            // 4. Detached HEAD records null gitBranch on full build.
            val headCommit = GitManager(tempRoot).getLastCommitHash()!!
            runGit(arrayOf("checkout", "-q", "--detach", headCommit))
            historyManager.reInitAfterFullCompiled(
                FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()),
                apkInfos,
                mapOf(moduleA.name to moduleA),
                System.currentTimeMillis(),
            )
            assertNull(DeployHistoryData.load(historyFile, isUseCache = false)?.gitBranch)

            // 5. Legacy v2 JSON without gitBranch loads cleanly with gitBranch == null.
            historyFile.writeText(
                """{"fullCompileGitCommitHash":"$headCommit","subModulesFullCompileGitCommitHash":{},"incDeployTimes":0,"changedFiles":{},"version":2}""",
            )
            DeployHistoryData.invalidateCache(historyFile)
            val legacy = DeployHistoryData.load(historyFile, isUseCache = false)
            assertNotNull(legacy)
            assertEquals(headCommit, legacy.fullCompileGitCommitHash)
            assertNull(legacy.gitBranch)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testDeployDb() {
        val storageDir = pathManager.databaseDir
        gitManager.init() // we need init first after GitManager can search parent directory
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

        gitManager.deleteGit()
        gitManager.init()
        gitManager.addAllAndCommit("first commit")
        historyManager.reInitAfterFullCompiled(FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()), projectInfo.apkInfos, mapOf(mockModule.name to mockModule), System.currentTimeMillis())

        val deployedFile = File(buildDir, "com/A.dex").let {
            it.parentFile.mkdirs()
            it.createNewFile()
            CompileOutput(CompileOutput.Type.Dex, it, buildDir)
        }
        val storageFile = File(storageDir, "compile_context.db/deployed/classes/com/A.dex")
        assertFalse(storageFile.exists())

        val recoverInfo = historyManager.tryGetContextRecoverInfoFromDb()
        assertNotNull(recoverInfo)
        assertEquals(0, recoverInfo.deployedFiles.size)
        historyManager.beforeIncrementalCompile(emptyList())
        historyManager.updateHistoryOnAfterDeployed(listOf(deployedFile))
        val recoverInfoNew = historyManager.tryGetContextRecoverInfoFromDb()
        assertNotNull(recoverInfoNew)
        assertEquals(1, recoverInfoNew.deployedFiles.size)
        assertEquals(storageFile, recoverInfoNew.deployedFiles.first().file)
        assertTrue(storageFile.exists())

        val deployedFile2 = File(buildDir, "drawable/B.xml").let {
            it.parentFile.mkdirs()
            it.createNewFile()
            CompileOutput(CompileOutput.Type.Res, it, buildDir)
        }
        val storageFile2 = File(storageDir, "compile_context.db/deployed/res/drawable/B.xml")
        assertFalse(storageFile2.exists())
        historyManager.beforeIncrementalCompile(emptyList())
        historyManager.updateHistoryOnAfterDeployed(listOf(deployedFile2))
        val recoverInfoNew2 = historyManager.tryGetContextRecoverInfoFromDb()
        assertNotNull(recoverInfoNew2)
        assertEquals(2, recoverInfoNew2.deployedFiles.size)
        assertTrue(storageFile2.exists())
    }

    @Test
    fun nativeLibraryIsRecoveredForItsApkAfterProjectRestart() {
        gitManager.init()
        gitManager.addAllAndCommit("first commit")
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        val baseApk = projectInfo.apkInfos.flatMap { it.files }.first { it.isBaseApk }
        val splitApk = ApkFileUnit(baseApk.applicationId, "feature", true, File(buildDir, "feature.apk")).apply {
            apkFile.writeText("split APK")
        }
        val apkInfos = projectInfo.apkInfos.map { apkInfo ->
            if (apkInfo.files.contains(baseApk)) apkInfo.copy(files = apkInfo.files + splitApk) else apkInfo
        }
        historyManager.reInitAfterFullCompiled(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()),
            apkInfos,
            mapOf(mockModule.name to mockModule),
            System.currentTimeMillis(),
        )
        val deployedFiles = listOf(baseApk, splitApk).map { apk ->
            val sourceRoot = File(buildDir, "native_recovery_${apk.moduleName.ifEmpty { "base" }}")
            val nativeFile = File(sourceRoot, "lib/arm64-v8a/libsample.so").apply {
                parentFile.mkdirs()
                writeText("updated ${apk.moduleName.ifEmpty { "base" }} library")
            }
            CompileOutput(CompileOutput.Type.NativeLib, nativeFile, sourceRoot, apk.apkFile.path)
        }
        historyManager.beforeIncrementalCompile(emptyList())
        historyManager.updateHistoryOnAfterDeployed(deployedFiles)

        val recovered = DeployHistoryManager(pathManager, fileChangesHandler, logger)
            .tryGetContextRecoverInfoFromDb()!!.deployedFiles
        assertEquals(2, recovered.size)
        listOf(baseApk, splitApk).forEach { apk ->
            val native = recovered.single { it.apkPath == apk.apkFile.path }
            assertEquals(CompileOutput.Type.NativeLib, native.type)
            assertEquals("lib/arm64-v8a/libsample.so", native.relativeFile.invariantSeparatorsPath)
            assertEquals("updated ${apk.moduleName.ifEmpty { "base" }} library", native.file.readText())
        }
        // Later compiler output must not overwrite the persisted delta baseline.
        deployedFiles.forEach { it.file.writeText("next compilation") }
        val snapshots = historyManager.getDeployedData()!!
        listOf(baseApk, splitApk).forEach { apk ->
            val baseline = snapshots.single {
                it.type == CompileOutput.Type.NativeLib && it.apkPath == apk.apkFile.path &&
                    it.relativeFile.invariantSeparatorsPath == "lib/arm64-v8a/libsample.so"
            }
            assertEquals("updated ${apk.moduleName.ifEmpty { "base" }} library", baseline.file.readText())
        }
        val restoredDatabase = IncrementalDeployDataDatabase(logger)
        restoredDatabase.init(recovered.map { it.toDeployItem() })
        assertFalse(restoredDatabase.isDeployedOverlaysBefore())
    }

    /**
     * When the saved full-compile commit hash no longer exists in the git repo
     * (e.g. after rebase / gc / force-push), getChangedFilesSinceLastFullCompiled should
     * gracefully clear the stale history and return null instead of propagating MissingObjectException.
     */
    @Test
    fun testMissingCommitHashShouldClearHistory() {
        gitManager.init()
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

        gitManager.addAllAndCommit("first commit")
        historyManager.reInitAfterFullCompiled(FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()), projectInfo.apkInfos, mapOf(mockModule.name to mockModule), System.currentTimeMillis())
        assertTrue(historyManager.hasBeenFullCompiled)

        // Simulate missing commit: delete git history and create a fresh repo with a new commit.
        // The hash saved in deploy_history.json now no longer exists in the new git repo.
        gitManager.deleteGit()
        gitManager.init()
        gitManager.addAllAndCommit("fresh commit after rebase")

        // should not throw, should return null and clear stale history
        val result = historyManager.tryGetContextRecoverInfoFromDb()
        assertNull(result)
        assertFalse(historyManager.hasBeenFullCompiled)
    }

    @Test
    fun testRuntimeGitRefreshShouldNotInvalidateContextWhenApkIsTemporarilyMissing() {
        gitManager.init()
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

        gitManager.addAllAndCommit("first commit")
        historyManager.reInitAfterFullCompiled(FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()), projectInfo.apkInfos, mapOf(mockModule.name to mockModule), System.currentTimeMillis())
        assertTrue(historyManager.hasBeenFullCompiled)

        val apkFile = projectInfo.apkFile
        val backupFile = File(apkFile.parentFile, "${apkFile.name}.${System.nanoTime()}.backup")
        Files.move(apkFile.toPath(), backupFile.toPath())
        try {
            assertNotNull(historyManager.getChangedFilesSinceLastFullCompiled())
            assertTrue(historyManager.hasBeenFullCompiled)
        } finally {
            Files.move(backupFile.toPath(), apkFile.toPath())
        }
    }

    @Test
    fun testRuntimeGitRefreshShouldKeepHistoryWhenCommitIsMissing() {
        gitManager.init()
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

        gitManager.addAllAndCommit("first commit")
        historyManager.reInitAfterFullCompiled(FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()), projectInfo.apkInfos, mapOf(mockModule.name to mockModule), System.currentTimeMillis())
        assertTrue(historyManager.hasBeenFullCompiled)

        gitManager.deleteGit()
        gitManager.init()
        gitManager.addAllAndCommit("fresh commit after rebase")

        assertNull(historyManager.getChangedFilesSinceLastFullCompiled())
        assertTrue(historyManager.hasBeenFullCompiled)
    }

    @Test
    fun checkProjectDirChanged_clearsDeploymentCacheWithDatabase() {
        val projectDir = Files.createTempDirectory("jugg-deploy-cache-clear").toFile()
        try {
            val tempPathManager = JuggPathManager(projectDir)
            val tempFileChangesHandler = FileChangesHandler(
                tempPathManager.projectDir, tempPathManager.juggRootDir, logger,
            )
            val historyManager = DeployHistoryManager(tempPathManager, tempFileChangesHandler, logger)

            historyManager.checkProjectDirChanged()
            tempPathManager.deploymentCacheDbFile.parentFile.mkdirs()
            tempPathManager.deploymentCacheDbFile.writeText("stale-cache")
            assertTrue(tempPathManager.deploymentCacheDbFile.exists())

            tempPathManager.historyProjectDirFile.writeText("/other/project")
            historyManager.checkProjectDirChanged()

            assertFalse(tempPathManager.deploymentCacheDbFile.exists())
            assertEquals(projectDir.canonicalFile, historyManager.historyProjectDir?.canonicalFile)
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun testFilterUnchangedFiles() {
        gitManager.init() // we need init first after GitManager can search parent directory
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

        gitManager.deleteGit()
        gitManager.init()
        gitManager.addAllAndCommit("first commit")
        historyManager.reInitAfterFullCompiled(FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()), projectInfo.apkInfos, mapOf(mockModule.name to mockModule), System.currentTimeMillis())

        val targetFile = File(projectInfo.projectRoot, "app/src/main/java/com/example/myapplication/MainActivity2.java")
        var result = historyManager.filterUnchangedFiles(listOf(targetFile))
        assertEquals(1, result.size)

        changeAndRevert(
            "MainActivity2.crossReference.java" to "MainActivity2.java",
        ) { _ ->
            result = historyManager.filterUnchangedFiles(listOf(targetFile))
            assertEquals(0, result.size)
        }

        val ignoreFile = File(projectInfo.projectRoot, "local.properties")
        result = historyManager.filterUnchangedFiles(listOf(ignoreFile))
        assertEquals(1, result.size)
        result = historyManager.filterUnchangedFiles(listOf(ignoreFile, targetFile))
        assertEquals(2, result.size)

        changeAndRevert(
            "MainActivity2.crossReference.java" to "MainActivity2.java",
        ) { _ ->
            result = historyManager.filterUnchangedFiles(listOf(targetFile, ignoreFile))
            assertEquals(1, result.size)
        }

        val settingsGradle = File(projectInfo.projectRoot, "settings.gradle")
        result = historyManager.filterUnchangedFiles(listOf(settingsGradle))
        assertEquals(1, result.size)
    }

    @Test
    fun rootlessMultiGitRepoRecoversAndTracksChangesAcrossRestart() {
        val tempRoot = Files.createTempDirectory("jugg_rootless_multi_git").toFile()
        try {
            val repoA = File(tempRoot, "repoA").apply { mkdirs() }
            val repoB = File(tempRoot, "repoB").apply { mkdirs() }
            val noGitDir = File(tempRoot, "noGitModule").apply { mkdirs() }
            val rootBuildFile = File(tempRoot, "settings.gradle").apply { writeText("include ':repoA', ':repoB'") }

            val fileA = File(repoA, "src/A.kt").apply {
                parentFile.mkdirs()
                writeText("class A")
            }
            val buildFileA = File(repoA, "build.gradle").apply { writeText("// repoA baseline") }
            val fileB = File(repoB, "src/B.kt").apply {
                parentFile.mkdirs()
                writeText("class B")
            }
            File(noGitDir, "src/Local.kt").apply {
                parentFile.mkdirs()
                writeText("class Local")
            }

            initSubGitRepo(repoA, "init repoA")
            initSubGitRepo(repoB, "init repoB")

            val tempPathManager = JuggPathManager(tempRoot)
            val tempFileChangesHandler = FileChangesHandler(tempPathManager.projectDir, tempPathManager.juggRootDir, logger)
            val moduleA = mockModule.copy(name = "repoA", moduleRootDir = repoA, projectRootDir = tempRoot)
            val moduleB = mockModule.copy(name = "repoB", moduleRootDir = repoB, projectRootDir = tempRoot)
            val moduleNoGit = mockModule.copy(name = "noGitModule", moduleRootDir = noGitDir, projectRootDir = tempRoot)
            val modules = mapOf(
                moduleA.name to moduleA,
                moduleB.name to moduleB,
                moduleNoGit.name to moduleNoGit,
            )
            val apkFile = File(tempRoot, "repoA/build/app-debug.apk").apply {
                parentFile.mkdirs()
                writeText("apk")
            }
            val apkInfos = listOf(
                com.sickworm.intellij.jugg.apk.ApkInfo(apkFile, "com.example.multi"),
            )

            val historyManager = DeployHistoryManager(tempPathManager, tempFileChangesHandler, logger)
            assertFalse(historyManager.isRecoverFeatureAvailable)
            assertFalse(historyManager.hasBeenFullCompiled)

            historyManager.reInitAfterFullCompiled(
                FullBuildInfo("./gradlew :repoA:assembleDebug", BuildTarget.APP, System.currentTimeMillis()),
                apkInfos,
                modules,
                System.currentTimeMillis(),
            )
            assertTrue(historyManager.isRecoverFeatureAvailable)
            assertTrue(historyManager.hasBeenFullCompiled)

            val persisted = historyManager.getDeployHistoryData()
            assertNotNull(persisted)
            assertNull(persisted.fullCompileGitCommitHash)
            assertEquals(
                setOf(repoA.absolutePath, repoB.absolutePath),
                persisted.subModulesFullCompileGitCommitHash?.keys,
            )

            // Modify repoA uncommitted and commit a new change in repoB while IDE is closed.
            fileA.writeText("class AModified")
            fileB.writeText("class BCommitted")
            GitManager(repoB).addAllAndCommit("update B")

            // Simulate IDE restart with a brand-new DeployHistoryManager instance.
            val restartedManager = DeployHistoryManager(tempPathManager, tempFileChangesHandler, logger)
            assertTrue(restartedManager.isRecoverFeatureAvailable)
            assertTrue(restartedManager.hasBeenFullCompiled)

            val recovered = restartedManager.tryGetContextRecoverInfoFromDb(isOnInit = true)
            assertNotNull(recovered)
            assertEquals(
                setOf(fileA.canonicalPath, fileB.canonicalPath),
                recovered.changedFiles.map { it.canonicalPath }.toSet(),
            )

            // Incremental deploy updates CRC records so next recovery reports no pending changes.
            val deployedChangedFiles = listOf(
                ChangedFile(CompileFile.Type.Kotlin, fileA, repoA, moduleA),
                ChangedFile(CompileFile.Type.Kotlin, fileB, repoB, moduleB),
            )
            restartedManager.beforeIncrementalCompile(deployedChangedFiles)
            restartedManager.updateHistoryOnAfterDeployed(emptyList())
            val recoveredAfterDeploy = restartedManager.tryGetContextRecoverInfoFromDb(isOnInit = true)
            assertNotNull(recoveredAfterDeploy)
            assertTrue(recoveredAfterDeploy.changedFiles.isEmpty())

            // filterUnchangedFiles checks submodule repos and keeps non-git root files conservative.
            val unchangedInA = restartedManager.filterUnchangedFiles(listOf(buildFileA, rootBuildFile))
            assertEquals(listOf(buildFileA), unchangedInA)

            // getLastBuildFiles resolves baseline build file content from submodule git commit.
            buildFileA.writeText("// repoA modified")
            val lastBuildFiles = restartedManager.getLastBuildFiles(
                listOf(ChangedFile(CompileFile.Type.BuildFile, buildFileA, repoA, moduleA)),
            )
            assertEquals("// repoA baseline", lastBuildFiles.single().second?.readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun rootlessMultiGitRepoClearsHistoryWhenSubmoduleCommitIsMissingOnInit() {
        val tempRoot = Files.createTempDirectory("jugg_rootless_missing_commit").toFile()
        try {
            val repoA = File(tempRoot, "repoA").apply { mkdirs() }
            File(repoA, "src/A.kt").apply {
                parentFile.mkdirs()
                writeText("class A")
            }
            initSubGitRepo(repoA, "init repoA")

            val tempPathManager = JuggPathManager(tempRoot)
            val tempFileChangesHandler = FileChangesHandler(tempPathManager.projectDir, tempPathManager.juggRootDir, logger)
            val moduleA = mockModule.copy(name = "repoA", moduleRootDir = repoA, projectRootDir = tempRoot)
            val apkFile = File(tempRoot, "repoA/build/app-debug.apk").apply {
                parentFile.mkdirs()
                writeText("apk")
            }
            val apkInfos = listOf(
                com.sickworm.intellij.jugg.apk.ApkInfo(apkFile, "com.example.multi"),
            )

            val historyManager = DeployHistoryManager(tempPathManager, tempFileChangesHandler, logger)
            historyManager.reInitAfterFullCompiled(
                FullBuildInfo("./gradlew :repoA:assembleDebug", BuildTarget.APP, System.currentTimeMillis()),
                apkInfos,
                mapOf(moduleA.name to moduleA),
                System.currentTimeMillis(),
            )
            assertTrue(historyManager.hasBeenFullCompiled)

            // Recreate repoA git history so the saved commit hash no longer exists.
            GitManager(repoA).deleteGit()
            initSubGitRepo(repoA, "fresh repoA commit")

            val restartedManager = DeployHistoryManager(tempPathManager, tempFileChangesHandler, logger)
            assertTrue(restartedManager.isRecoverFeatureAvailable)
            assertTrue(restartedManager.hasBeenFullCompiled)
            assertNull(restartedManager.tryGetContextRecoverInfoFromDb(isOnInit = true))
            assertFalse(restartedManager.hasBeenFullCompiled)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun initSubGitRepo(dir: File, commitMessage: String) {
        val subGit = GitManager(dir)
        subGit.init()
        File(dir, ".git/config").appendText(
            "\n[user]\n\tname = Jugg Test\n\temail = jugg@example.com\n",
        )
        subGit.addAllAndCommit(commitMessage)
    }
}
