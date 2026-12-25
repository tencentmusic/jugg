package com.sickworm.intellij.jugg.project.runtime

import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployHistoryData
import com.sickworm.intellij.jugg.deploy.DeployHistoryDb
import com.sickworm.intellij.jugg.deploy.DeployHistoryManager
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.info.ExternalBuildInfo
import com.sickworm.intellij.jugg.project.info.ExternalBuildInputDir
import com.sickworm.intellij.jugg.project.info.ExternalBuildInputFilterRule
import com.sickworm.intellij.jugg.project.info.ExternalBuildType
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator.isSameOrChild
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator.relocateBaseDir
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.SigningConfig
import com.sickworm.intellij.jugg.project.info.resolveIncludedBuildSnapshotFiles
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CompileCacheCopierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val logger = JuggLogger.getGlobalLogger("CompileCacheCopierTest")
    private val scopes = mutableListOf<CoroutineScope>()
    private val deployFileManagers = mutableListOf<DeployFileManager>()
    private val originalConstRef = JuggSettings.isEnableConstRefTasks

    @Before
    fun setUp() {
        JuggSettings.isEnableConstRefTasks = false
    }

    @After
    fun tearDown() {
        JuggSettings.isEnableConstRefTasks = originalConstRef
        deployFileManagers.forEach { runCatching { it.dispose() } }
        deployFileManagers.clear()
        scopes.forEach { runCatching { it.cancel() } }
        scopes.clear()
    }

    @Test
    fun `relocator handles root equality sibling prefixes non-standard buildDir fragments and credential stripping`() {
        val sourceRoot = tempFolder.newFolder("app")
        val siblingRoot = tempFolder.newFolder("app-2")
        val targetRoot = tempFolder.newFolder("worktree-feature")
        val sourceJugg = File(sourceRoot, "build/jugg")
        val targetJugg = File(targetRoot, "build/jugg")

        assertTrue(sourceRoot.isSameOrChild(sourceRoot))
        assertTrue(File(sourceRoot, "sub").isSameOrChild(sourceRoot))
        assertFalse(siblingRoot.isSameOrChild(sourceRoot))
        assertEquals(targetRoot, sourceRoot.relocateBaseDir(sourceRoot, targetRoot))
        assertEquals(siblingRoot, siblingRoot.relocateBaseDir(sourceRoot, targetRoot))

        val externalLib = File(siblingRoot, "external.jar")
        val inRepoLib = File(sourceRoot, "app/libs/local.jar")
        val backedUpLib = File(sourceJugg, "classpath/libraries/dep.jar")
        val module = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            moduleRootDir = sourceRoot,
            projectRootDir = sourceRoot,
            sourceDirs = listOf(File(sourceRoot, "app/src/main/java")),
            kotlinFragmentSourceDirs = mapOf("commonMain" to listOf(File(sourceRoot, "app/src/commonMain/kotlin"))),
            manifestPlaceHolders = mapOf("appHost" to "example.com", "apiSecret" to "top-secret-value"),
            javaAnnotationProcessorOptions = mapOf("room.schemaLocation" to "schemas", "authToken" to "tok123"),
            buildPathInfo = ModuleBuildPathInfo(
                projectRootDir = sourceRoot,
                moduleRootDir = sourceRoot,
                buildVariant = "debug",
                buildDirRelativePath = "custom-out/app",
            ),
            libraryDependencies = listOf(
                LibraryDependency("ext", externalLib, 1L, 2L),
                LibraryDependency("local", inRepoLib, 1L, 2L),
                LibraryDependency("backup", backedUpLib, 1L, 2L),
            ),
            signingConfigs = listOf(
                SigningConfig("debug", File(sourceRoot, "debug.keystore"), "android", "androiddebugkey", "android", null, true, true, false, false, true),
                SigningConfig("release", File(sourceRoot, "release.jks"), "prod-pass", "prod", "key-pass", null, true, true, false, false, true),
            ),
            externalBuildInfos = listOf(
                ExternalBuildInfo(
                    type = ExternalBuildType.Cpp,
                    inputDirs = listOf(ExternalBuildInputDir(File(sourceRoot, "cpp"), setOf(ExternalBuildInputFilterRule.CppSource))),
                    taskPath = ":app:mergeDebugNativeLibs",
                    assetsOutputDir = null,
                    nativeOutput = File(sourceRoot, "custom-out/app/native"),
                )
            ),
        )
        val relocated = ProjectInfoRelocator.relocate(
            projectInfo = JuggProjectInfo(mapOf("app" to module), agpR8Classpath = null),
            sourceProjectDir = sourceRoot,
            targetProjectDir = targetRoot,
            sourceJuggRootDir = sourceJugg,
            targetJuggRootDir = targetJugg,
            relocateProjectDeps = true,
            sanitizeCredentials = true,
        )

        assertTrue(relocated.signingCredentialsStripped)
        val out = relocated.projectInfo.modules.getValue("app")
        assertEquals(targetRoot, out.moduleRootDir)
        assertEquals(targetRoot, out.projectRootDir)
        assertEquals(File(targetRoot, "app/src/commonMain/kotlin"), out.kotlinFragmentSourceDirs.getValue("commonMain").single())
        assertEquals("custom-out/app", out.buildPathInfo.buildDirRelativePath)
        assertEquals(externalLib, out.libraryDependencies[0].file)
        assertEquals(File(targetRoot, "app/libs/local.jar"), out.libraryDependencies[1].file)
        assertEquals(File(targetJugg, "classpath/libraries/dep.jar"), out.libraryDependencies[2].file)
        assertEquals(mapOf("appHost" to "example.com"), out.manifestPlaceHolders)
        assertEquals(mapOf("room.schemaLocation" to "schemas"), out.javaAnnotationProcessorOptions)
        assertEquals("android", out.signingConfigs!![0].storePassword)
        assertNull(out.signingConfigs!![1].storePassword)
        assertNull(out.signingConfigs!![1].keyPassword)
        assertFalse(out.signingConfigs!![1].isSigningReady)
        assertEquals(File(targetRoot, "release.jks"), out.signingConfigs!![1].keystore)
    }

    @Test
    fun `copy relocates non-backup classpath split deployed outputs included builds and survives source deletion`() {
        val repoA = initGitAndroidProject("repo-a")
        val repoB = addLinkedWorktree(repoA, "repo-b", "feature/b")
        File(repoB, "included_lib").mkdirs()

        // Create real baseline artifacts in A (without backup classpath, using A's real module build dir + split APK + included build).
        seedFullBuildBaseline(
            projectDir = repoA,
            withSplitApk = true,
            withIncludedBuild = true,
            withDeployedOutputs = true,
        )

        // Preserve existing run config in B to verify copy does not overwrite B's config or Gradle build dir.
        val targetPathManager = JuggPathManager(repoB)
        val targetConfigMarker = File(targetPathManager.runConfigurationsDir, "existing-config.json").apply {
            parentFile.mkdirs()
            writeText("""{"id":"keep-me"}""")
        }
        val targetGradleMarker = File(repoB, "app/build/keep_target_gradle.txt").apply {
            parentFile.mkdirs()
            writeText("untouched")
        }

        val targetHost = FakeHostBridge(repoB)
        val copier = CompileCacheCopier(logger)
        val result = copier.copyProjectCache(repoA, targetHost)

        assertTrue("Expected copy success, got: $result", result.isSuccess)
        assertEquals("copied", result.outcome)
        assertTrue(targetHost.reloadCount == 1)
        assertEquals("""{"id":"keep-me"}""", targetConfigMarker.readText())
        assertEquals("untouched", targetGradleMarker.readText())

        // Verify zero path references to repoA in B's persisted model, APKs, module_builds, and included builds.
        val repoAPath = repoA.canonicalPath
        assertFalse(targetPathManager.gradleProjectInfoFile.readText().contains(repoAPath))
        assertFalse(File(targetPathManager.compileContextDbDir, "apks/apks.json").readText().contains(repoAPath))
        assertFalse(File(targetPathManager.compileContextDbDir, "module_builds.json").readText().contains(repoAPath))
        assertEquals(repoB.canonicalPath, File(targetPathManager.historyProjectDirFile.path).readText())
        val resolvedIncluded = resolveIncludedBuildSnapshotFiles(targetPathManager.gradleIncludeBuildsFile)
        assertEquals(1, resolvedIncluded.size)
        assertFalse(resolvedIncluded.single().readText().contains(repoAPath))

        // Delete A's entire build/jugg and app/build to prove B is completely independent and survives restart.
        File(repoA, "build").deleteRecursively()
        File(repoA, "app/build").deleteRecursively()

        val freshTargetHistory = createHistoryManager(repoB)
        val recovered = freshTargetHistory.tryGetContextRecoverInfoFromDb(isOnInit = true)
        assertNotNull("B must recover cleanly after A's cache is deleted", recovered)
        assertEquals(2, recovered!!.compileContextInfo.apkInfos.single().files.size)
        assertTrue(recovered.compileContextInfo.apkInfos.single().files.all { it.apkFile.isFile })
        val deployedTypes = recovered.deployedFiles.map { it.type }.toSet()
        assertTrue(CompileOutput.Type.Dex in deployedTypes)
        assertTrue(CompileOutput.Type.Res in deployedTypes)
        assertTrue(recovered.deployedFiles.any { it.apkPath == recovered.compileContextInfo.apkInfos.single().files[1].apkFile.path })

        // Re-running copy on already-ready B must return targetReady without overwriting.
        val second = copier.copyProjectCache(repoA, targetHost)
        assertTrue(second.isSuccess)
        assertEquals("targetReady", second.outcome)
    }

    @Test
    fun `copy preserves compiled-but-undeployed v1-v2-v1 inputs without recompiling already deployed files`() {
        val repoA = initGitAndroidProject("repo-v121-a")
        val deployedFileRel = "app/src/main/java/com/demo/Deployed.kt"
        val revertedFileRel = "app/src/main/java/com/demo/Reverted.kt"
        File(repoA, deployedFileRel).apply { parentFile.mkdirs(); writeText("class Deployed { fun v() = 1 }") }
        File(repoA, revertedFileRel).apply { parentFile.mkdirs(); writeText("class Reverted { fun v() = 1 }") }
        runGit(repoA, "add", ".")
        runGit(repoA, "commit", "-q", "-m", "C1 base")

        val baseCommit = (GitManager.createGitManagerAndTrySearchParent(repoA) as GitManager).getLastCommitHash()!!
        seedFullBuildBaseline(repoA, fullCommitOverride = baseCommit)

        // Advance Deployed.kt to C5 and record it as incrementally deployed in A's DeployHistoryDb.
        File(repoA, deployedFileRel).writeText("class Deployed { fun v() = 5 }")
        runGit(repoA, "add", deployedFileRel)
        runGit(repoA, "commit", "-q", "-m", "C5 deployed")

        val sourcePathManager = JuggPathManager(repoA)
        val sourceHandler = FileChangesHandler(repoA, sourcePathManager.juggRootDir, logger)
        val sourceHistoryDb = DeployHistoryDb(repoA, sourcePathManager.deployHistoryDbDir, sourceHandler, logger)
        val appModule = ProjectInfoSerializer(sourcePathManager.gradleProjectInfoFile, logger).loadPreservingFile()!!.modules.getValue("app")
        sourceHistoryDb.beforeIncrementalCompile(
            listOf(ChangedFile(CompileFile.Type.Kotlin, File(repoA, deployedFileRel), File(repoA, "app/src/main/java"), appModule))
        )
        sourceHistoryDb.updateHistoryAfterIncrementalCompile()

        // Now simulate v1 -> v2 compiled-only -> reverted to v1 in live A!
        val sourceHost = FakeHostBridge(repoA)
        val revertedFile = File(repoA, revertedFileRel)
        revertedFile.writeText("class Reverted { fun v() = 2 }")
        val cf = ChangedFile(CompileFile.Type.Kotlin, revertedFile, File(repoA, "app/src/main/java"), appModule)
        sourceHost.deployFileManager.addChangedFile(listOf(cf))
        sourceHost.deployFileManager.updateUncompiledFiles(
            listOf(CompileFile(CompileFile.Type.Kotlin, revertedFile, File(repoA, "app/src/main/java"), appModule)),
            emptyList(),
        )
        sourceHost.awaitIdleProjectLock()
        // Revert Reverted.kt back to v1 (matches C1 Git content, while classpath still holds v2!).
        revertedFile.writeText("class Reverted { fun v() = 1 }")

        // Create worktree B at C5 (same Deployed.kt v5 and Reverted.kt v1).
        val repoB = addLinkedWorktree(repoA, "repo-v121-b", "feature/v121")
        val targetHost = FakeHostBridge(repoB, liveSources = mapOf(repoA.canonicalFile to sourceHost.asLiveSource()))

        val copyResult = CompileCacheCopier(logger).copyProjectCache(repoA, targetHost)
        assertTrue("Copy failed: $copyResult", copyResult.isSuccess)
        assertEquals("copied", copyResult.outcome)

        // Verify B's disk recovery includes Reverted.kt (forced recompile!) and EXCLUDES Deployed.kt (already deployed at C5!).
        val targetHistory = createHistoryManager(repoB)
        val changedSinceFull = targetHistory.getChangedFilesSinceLastFullCompiled()!!.map { it.relativeTo(repoB).path.replace('\\', '/') }
        assertTrue("Reverted.kt must be forced to recompile, got $changedSinceFull", revertedFileRel in changedSinceFull)
        assertFalse("Deployed.kt at C5 must not be recompiled, got $changedSinceFull", deployedFileRel in changedSinceFull)

        // Verify filterUnchangedFiles and removeRolledBackFiles NEVER drop Reverted.kt!
        val filteredUnchanged = targetHistory.filterUnchangedFiles(listOf(File(repoB, revertedFileRel), File(repoB, deployedFileRel)))
        assertFalse(File(repoB, revertedFileRel) in filteredUnchanged)
        assertTrue(File(repoB, deployedFileRel) in filteredUnchanged)

        targetHost.deployFileManager.removeRolledBackFiles(listOf(File(repoB, revertedFileRel)))
        assertTrue(
            "Forced recompile path must survive rollback filtering",
            targetHost.deployFileManager.getUncompiledFiles().any { it.file.name == "Reverted.kt" },
        )
    }

    @Test
    fun `copy rejects sourceBusy targetConflict symlink residual source-only class and rolls back on reload failure`() {
        val repoA = initGitAndroidProject("repo-guard-a")
        val repoB = addLinkedWorktree(repoA, "repo-guard-b", "feature/guard")
        seedFullBuildBaseline(repoA)
        val copier = CompileCacheCopier(logger)

        // 1. Source busy (external file lease held on A).
        val sourceLock = FileExecutionLockManager(JuggPathManager(repoA), RuntimeIdentity("standalone", "test"), logger)
        val busyRes = sourceLock.withProjectLock("Busy compile") {
            copier.copyProjectCache(repoA, FakeHostBridge(repoB))
        }
        assertFalse(busyRes.isSuccess)
        assertEquals("sourceBusy", busyRes.reason)

        // 2. Incomplete partial compile_context.db is atomically replaceable, while an unrecovered
        //    import transaction journal still fails closed with targetConflict.
        File(JuggPathManager(repoB).compileContextDbDir, "complete_flag").apply {
            parentFile.mkdirs()
            createNewFile()
        }
        val replaceIncompleteRes = copier.copyProjectCache(repoA, FakeHostBridge(repoB))
        assertTrue("Incomplete derived cache should be replaceable: ${replaceIncompleteRes.message}", replaceIncompleteRes.isSuccess)
        assertEquals("copied", replaceIncompleteRes.outcome)

        // Mismatched build target does not false-succeed as targetReady, and rejects copying APP into ANDROID_TEST.
        val mismatchedTargetHost = FakeHostBridge(
            repoB,
            compileTarget = BuildTarget.ANDROID_TEST to "./gradlew :app:assembleDebug",
        )
        val mismatchedTargetRes = copier.copyProjectCache(repoA, mismatchedTargetHost)
        assertFalse("APP source cache must not be copied into ANDROID_TEST target", mismatchedTargetRes.isSuccess)
        assertEquals("incompatible", mismatchedTargetRes.reason)

        // Matching target returns targetReady.
        val matchingTargetHost = FakeHostBridge(
            repoB,
            compileTarget = BuildTarget.APP to "./gradlew :app:assembleDebug",
        )
        val matchingTargetRes = copier.copyProjectCache(repoA, matchingTargetHost)
        assertTrue(matchingTargetRes.isSuccess)
        assertEquals("targetReady", matchingTargetRes.outcome)

        // Same / overlapping source and target directories fail with invalidTarget (never falling back).
        val overlapRes = copier.copyProjectCache(repoA, FakeHostBridge(repoA))
        assertFalse(overlapRes.isSuccess)
        assertEquals("invalidTarget", overlapRes.reason)

        JuggPathManager(repoB).databaseDir.deleteRecursively()
        JuggPathManager(repoB).localClasspathStoragePathManager.rootDir.deleteRecursively()

        // 2b. Target with a previous failed Gradle full-build marker is replaceable via cache copy.
        val failedFlag = File(JuggPathManager(repoB).compileContextDbDir, "last_full_compile_failed_flag").apply {
            parentFile.mkdirs()
            createNewFile()
        }
        val overwriteFailedRes = copier.copyProjectCache(repoA, FakeHostBridge(repoB))
        assertTrue("Expected cache copy to replace failed full-build marker: ${overwriteFailedRes.message}", overwriteFailedRes.isSuccess)
        assertEquals("copied", overwriteFailedRes.outcome)
        assertFalse("Imported baseline must clear last_full_compile_failed_flag", failedFlag.exists())
        assertTrue(File(JuggPathManager(repoB).compileContextDbDir, "complete_flag").isFile)
        JuggPathManager(repoB).databaseDir.deleteRecursively()
        JuggPathManager(repoB).localClasspathStoragePathManager.rootDir.deleteRecursively()

        // 3. Reload failure rolls back B cleanly without leaving partial state.
        val failingHost = FakeHostBridge(repoB, failReload = true)
        val failedCopy = copier.copyProjectCache(repoA, failingHost)
        assertFalse(failedCopy.isSuccess)
        assertEquals("copyFailed", failedCopy.reason)
        assertFalse(File(JuggPathManager(repoB).compileContextDbDir, "complete_flag").exists())

        // 4b. Non-participating source-only files (src/test, src/androidTest for APP target, unrelated xml)
        //     are ignored by residual checks.
        val repoC = addLinkedWorktree(repoA, "repo-guard-c", "feature/guard-c")
        val repoD = addLinkedWorktree(repoA, "repo-guard-d", "feature/guard-d")
        seedFullBuildBaseline(repoC)
        val nonParticipatingA = File(repoC, "app/src/test/java/com/demo/UnitOnly.kt").apply {
            parentFile.mkdirs(); writeText("class UnitOnly")
        }
        val androidTestOnlyA = File(repoC, "app/src/androidTest/java/com/demo/InstrOnly.kt").apply {
            parentFile.mkdirs(); writeText("class InstrOnly")
        }
        val docXmlA = File(repoC, "app/docs/note.xml").apply {
            parentFile.mkdirs(); writeText("<note/>")
        }
        val historyFileC = File(JuggPathManager(repoC).deployHistoryDbDir, "deploy_history.json")
        val headC = (GitManager.createGitManagerAndTrySearchParent(repoC) as GitManager).getLastCommitHash()!!
        DeployHistoryData(
            headC,
            emptyMap(),
            1,
            mapOf(
                "app/src/test/java/com/demo/UnitOnly.kt" to 1L,
                "app/src/androidTest/java/com/demo/InstrOnly.kt" to 2L,
                "app/docs/note.xml" to 3L,
            ),
        ).save(historyFileC)
        DeployHistoryData.invalidateCache(historyFileC)
        assertTrue(nonParticipatingA.isFile && androidTestOnlyA.isFile && docXmlA.isFile)
        val narrowResidualRes = copier.copyProjectCache(repoC, FakeHostBridge(repoD))
        assertTrue("Non-participating inputs should not trigger incompatible: ${narrowResidualRes.message}", narrowResidualRes.isSuccess)
        assertEquals("copied", narrowResidualRes.outcome)

        // 4. Residual source-only added class in A absent in B -> incompatible.
        val extraClassRel = "app/src/main/java/com/demo/OnlyInA.kt"
        val extraFileA = File(repoA, extraClassRel).apply { parentFile.mkdirs(); writeText("class OnlyInA") }
        val sourceHost = FakeHostBridge(repoA)
        val appMod = ProjectInfoSerializer(JuggPathManager(repoA).gradleProjectInfoFile, logger).loadPreservingFile()!!.modules.getValue("app")
        sourceHost.deployFileManager.addChangedFile(listOf(ChangedFile(CompileFile.Type.Kotlin, extraFileA, File(repoA, "app/src/main/java"), appMod)))
        sourceHost.deployFileManager.updateUncompiledFiles(
            listOf(CompileFile(CompileFile.Type.Kotlin, extraFileA, File(repoA, "app/src/main/java"), appMod)), emptyList()
        )
        sourceHost.awaitIdleProjectLock()
        val incompatRes = copier.copyProjectCache(
            repoA,
            FakeHostBridge(repoB, liveSources = mapOf(repoA.canonicalFile to sourceHost.asLiveSource())),
        )
        assertFalse(incompatRes.isSuccess)
        assertEquals("incompatible", incompatRes.reason)
        extraFileA.delete()

        // 5. Symlink inside source build output -> sourceInvalid.
        val linkTarget = tempFolder.newFile("outside.class").apply { writeText("secret") }
        val symlinkInBuild = File(repoA, "app/build/tmp/kotlin-classes/debug/Evil.class")
        Files.createSymbolicLink(symlinkInBuild.toPath(), linkTarget.toPath())
        val symlinkRes = copier.copyProjectCache(repoA, FakeHostBridge(repoB))
        assertFalse(symlinkRes.isSuccess)
        assertEquals("sourceInvalid", symlinkRes.reason)
        symlinkInBuild.delete()
    }

    @Test
    fun `reject partial classpath, tampered critical artifacts, and stale CI copies before replacing a target`() {
        val repo = initGitAndroidProject("repo-integrity")
        seedFullBuildBaseline(repo)
        val source = FakeHostBridge(repo)
        val bundle = tempFolder.newFolder("integrity")
        val copier = CompileCacheCopier(logger)
        val manifest = requireNotNull(copier.exportCurrentProjectToBundle(source, bundle).manifest)
        assertEquals(CompileCacheCopier.BUNDLE_FORMAT_VERSION, manifest.formatVersion)
        assertTrue(
            "v2 bundle must omit classpath entries from metadataChecksums",
            manifest.metadataChecksums.keys.none { it.startsWith("classpath/") },
        )
        assertTrue((manifest.classpathFileCount ?: 0) > 0)
        assertTrue((manifest.classpathTotalBytes ?: 0L) > 0L)
        assertNull(copier.verifyBundleIntegrity(bundle, manifest))

        // 1. Critical metadata and APKs retain full SHA-256 verification (even same-length corruption).
        val historyFile = File(bundle, "deploy_history.json")
        val originalHistory = historyFile.readBytes()
        historyFile.writeBytes(ByteArray(originalHistory.size))
        assertNotNull(copier.verifyBundleIntegrity(bundle, manifest))
        historyFile.writeBytes(originalHistory)

        val apkEntry = File(bundle, manifest.apkMappings.first().storedRelativePath)
        val originalApk = apkEntry.readBytes()
        apkEntry.writeBytes(ByteArray(originalApk.size))
        assertNotNull(copier.verifyBundleIntegrity(bundle, manifest))
        apkEntry.writeBytes(originalApk)
        assertNull(copier.verifyBundleIntegrity(bundle, manifest))

        // 2. Classpath truncation, extra files, symlinks, and missing files are all rejected by v2 stats + walk.
        val compiled = bundle.walkTopDown().first { it.name == "Main.class" }
        val originalCompiled = compiled.readBytes()
        compiled.writeBytes(originalCompiled.copyOf(originalCompiled.size - 1))
        assertNotNull(copier.verifyBundleIntegrity(bundle, manifest))
        compiled.writeBytes(originalCompiled)

        val extraFile = File(compiled.parentFile, "Injected.class").apply { writeText("extra") }
        assertNotNull(copier.verifyBundleIntegrity(bundle, manifest))
        extraFile.delete()

        val symlinkTarget = tempFolder.newFile("bundle-symlink-target.class").apply { writeText("link") }
        val symlinkInBundle = File(compiled.parentFile, "Linked.class")
        Files.createSymbolicLink(symlinkInBundle.toPath(), symlinkTarget.toPath())
        assertNotNull(copier.verifyBundleIntegrity(bundle, manifest))
        symlinkInBundle.delete()

        compiled.delete()
        assertNotNull(copier.verifyBundleIntegrity(bundle, manifest))

        // 3. Consumed CI baseline (.dirty) cannot be exported.
        File(source.pathManager.juggRootDir, ".dirty").createNewFile()
        assertFalse(copier.exportCurrentProjectToBundle(source, tempFolder.newFolder("ci")).isSuccess)
    }

    @Test
    fun `supports large APK CoW clone with checksum and legacy v1 parallel bundle verification`() {
        val repo = initGitAndroidProject("repo-large-and-v1")
        seedFullBuildBaseline(repo)
        // Grow APK above the 1 MiB single-file APFS CoW threshold so macOS exercises cp -c + post-clone SHA-256.
        val apkFile = repo.walkTopDown().first { it.isFile && it.extension == "apk" }
        val largeApkPayload = ByteArray(1024 * 1024 + 4096) { (it % 251).toByte() }
        apkFile.writeBytes(largeApkPayload)

        val source = FakeHostBridge(repo)
        val bundle = tempFolder.newFolder("large-bundle")
        val copier = CompileCacheCopier(logger)
        val manifest = requireNotNull(copier.exportCurrentProjectToBundle(source, bundle).manifest)
        val storedApk = File(bundle, manifest.apkMappings.first().storedRelativePath)
        assertEquals(largeApkPayload.size.toLong(), storedApk.length())
        assertEquals(CompileCacheCopier.sha256File(apkFile), manifest.metadataChecksums[manifest.apkMappings.first().storedRelativePath])
        assertNull(copier.verifyBundleIntegrity(bundle, manifest))

        // Synthesize a legacy v1 bundle with >= 128 classpath files to exercise parallel verification and v1 compatibility.
        val legacyDir = tempFolder.newFolder("legacy-v1-bundle")
        bundle.copyRecursively(legacyDir, overwrite = true)
        val classesDir = File(legacyDir, "classpath/root/app/build/tmp/kotlin-classes/debug")
        val legacyChecksums = LinkedHashMap(manifest.metadataChecksums)
        for (i in 0 until 140) {
            File(classesDir, "Generated$i.class").writeBytes("legacy-class-$i".toByteArray())
        }
        File(legacyDir, "classpath").walkTopDown().filter { it.isFile }.forEach { f ->
            legacyChecksums[f.relativeTo(legacyDir).invariantSeparatorsPath] = CompileCacheCopier.sha256File(f)
        }
        val legacyManifest = manifest.copy(
            formatVersion = 1,
            metadataChecksums = legacyChecksums,
            classpathFileCount = null,
            classpathTotalBytes = null,
        )
        assertNull("Valid legacy v1 bundle must pass verification", copier.verifyBundleIntegrity(legacyDir, legacyManifest))

        // Legacy v1 still detects same-length corruption in classpath files.
        val targetClass = File(classesDir, "Generated42.class")
        val origBytes = targetClass.readBytes()
        targetClass.writeBytes(ByteArray(origBytes.size))
        assertNotNull("Tampered v1 classpath file must fail verification", copier.verifyBundleIntegrity(legacyDir, legacyManifest))
        targetClass.writeBytes(origBytes)

        // Cancellation during parallel v1 verification must propagate CancellationException.
        val canceledProgress = object : com.sickworm.intellij.jugg.compiler.CacheProgressReporter {
            override val isCanceled: Boolean = true
        }
        var caughtCancel = false
        try {
            copier.verifyBundleIntegrity(legacyDir, legacyManifest, canceledProgress)
        } catch (_: java.util.concurrent.CancellationException) {
            caughtCancel = true
        }
        assertTrue("Canceled verification must throw CancellationException", caughtCancel)
    }

    @Test
    fun `commands with sensitive arguments never enter a snapshot`() {
        val repo = initGitAndroidProject("repo-private")
        seedFullBuildBaseline(repo)
        val source = FakeHostBridge(repo)
        val info = File(source.pathManager.compileContextDbDir, "full_build_info.json")
        val original = info.readText()
        val bundle = tempFolder.newFolder("private")
        for (argument in listOf(
            "-PserviceToken=TEST_VALUE", "-P repoPassword=TEST_VALUE", "-D repo.api_key=TEST_VALUE",
            "--project-prop=repoSecret=TEST_VALUE", "--system-prop 'repoCredential=TEST_VALUE'",
            "-Dorg.gradle.project.privateKey=TEST_VALUE", "-Purl=https://test:TEST_VALUE@example.org",
        )) {
            info.writeText(original.replace("assembleDebug", "assembleDebug $argument"))
            val result = CompileCacheCopier(logger).exportCurrentProjectToBundle(source, bundle)
            assertFalse(argument, result.isSuccess)
            assertFalse(result.message.contains("TEST_VALUE"))
            assertFalse(bundle.walkTopDown().any { it.isFile })
        }
    }

    @Test
    fun `empty live compile can save but a new host cannot certify an earlier compile round`() {
        val repo = initGitAndroidProject("repo-noop")
        seedFullBuildBaseline(repo)
        val first = FakeHostBridge(repo)
        first.deployHistoryManager.beforeIncrementalCompile(emptyList())
        val copier = CompileCacheCopier(logger)
        assertTrue(copier.exportCurrentProjectToBundle(first, tempFolder.newFolder("noop")).isSuccess)

        val input = File(repo, "app/src/main/java/com/demo/Main.kt")
        val mod = ProjectInfoSerializer(first.pathManager.gradleProjectInfoFile, logger)
            .loadPreservingFile()!!.modules.getValue("app")
        val file = CompileFile(CompileFile.Type.Kotlin, input, mod.sourceDirs.first(), mod)
        first.deployFileManager.updateUncompiledFiles(listOf(file), emptyList())
        val resumed = FakeHostBridge(repo)
        resumed.deployHistoryManager.beforeIncrementalCompile(emptyList())
        resumed.deployFileManager.updateUncompiledFiles(listOf(file), emptyList())
        val result = copier.exportCurrentProjectToBundle(resumed, tempFolder.newFolder("resumed"))
        assertEquals("sourceInvalid", result.reason)
    }

    @Test
    fun `offline copy rejects pending incremental output even with a readable first round log`() {
        val repo = initGitAndroidProject("repo-offline")
        val target = addLinkedWorktree(repo, "repo-offline-copy", "second")
        seedFullBuildBaseline(repo)
        val paths = JuggPathManager(repo)
        File(paths.deployHistoryDbDir, "logs/.deploy_1.log.tmp").apply {
            parentFile.mkdirs()
            writeText("ChangedFile[Kotlin, file=com/demo/Main.kt, module=app, extraInfo=null]")
        }
        val copy = CompileCacheCopier(logger).copyProjectCache(repo, FakeHostBridge(target))
        assertEquals("sourceInvalid", copy.reason)
        assertFalse(JuggPathManager(target).compileContextDbDir.exists())
    }

    @Test
    fun `committed incremental deploy with residual files in stagingDir remains exportable`() {
        val repo = initGitAndroidProject("repo-committed-staging")
        val target = addLinkedWorktree(repo, "repo-committed-staging-dst", "second")
        seedFullBuildBaseline(repo)
        val sourceHost = FakeHostBridge(repo)
        // Residual files on disk under stagingDir are left behind after normal deploy commit;
        // once pending logs are committed and in-memory stagingFiles are empty, copy/save must succeed.
        File(sourceHost.pathManager.stagingDir, "classes/com/demo/Main.dex").apply {
            parentFile.mkdirs()
            writeText("committed-dex-artifact")
        }
        val copier = CompileCacheCopier(logger)
        val targetHost = FakeHostBridge(target, liveSources = mapOf(repo.canonicalFile to sourceHost.asLiveSource()))
        val liveCopy = copier.copyProjectCache(repo, targetHost)
        assertTrue("Expected live copy after committed deploy to succeed: $liveCopy", liveCopy.isSuccess)
        assertTrue(copier.exportCurrentProjectToBundle(sourceHost, tempFolder.newFolder("save-after-deploy")).isSuccess)
    }

    @Test
    fun `a rejected import retains pending output and leaves concurrent staging intact`() {
        val a = initGitAndroidProject("repo-rollback-a")
        val b = addLinkedWorktree(a, "repo-rollback-b", "feature")
        seedFullBuildBaseline(a)
        seedFullBuildBaseline(b)
        val copier = CompileCacheCopier(logger)
        val target = FakeHostBridge(b)
        val paths = target.pathManager
        val staleImport = File(paths.cacheImportTempDir, "import_deadbeefcafe/backup/stale").apply {
            parentFile.mkdirs()
            writeText("stale")
        }
        val other = File(paths.cacheImportTempDir, "copy_abc/bundle/keep").apply { parentFile.mkdirs(); writeText("busy") }
        val stage = File(paths.stagingDir, "classes.dex").apply { parentFile.mkdirs(); writeText("old-dex") }
        val input = File(b, "app/src/main/java/com/demo/Main.kt")
        val mod = ProjectInfoSerializer(paths.gradleProjectInfoFile, logger).loadPreservingFile()!!.modules.getValue("app")
        target.deployFileManager.updateUncompiledFiles(
            listOf(CompileFile(CompileFile.Type.Kotlin, input, mod.sourceDirs.first(), mod)), emptyList()
        )
        val bundle = tempFolder.newFolder("rollback")
        val manifest = requireNotNull(copier.exportCurrentProjectToBundle(FakeHostBridge(a), bundle).manifest)
        val result = copier.importBundleIntoTarget(bundle, manifest, target, false, false, null) { false }
        assertEquals("incompatible", result.reason)
        assertFalse("Stale import_* dir should be cleaned under project write lock", staleImport.exists())
        assertEquals("busy", other.readText())
        assertEquals("old-dex", stage.readText())
        assertTrue(target.deployHistoryManager.getForcedRecompilePaths().contains(input.relativeTo(b).invariantSeparatorsPath))
        assertTrue(target.deployFileManager.getUncompiledFiles().any { it.file.name == "Main.kt" })
    }

    @Test
    fun `import refuses same HEAD deletions during staging and retains staged edits on retry`() {
        val source = initGitAndroidProject("repo-edits")
        val target = addLinkedWorktree(source, "target-edits", "feature-edits")
        seedFullBuildBaseline(source)
        val bundle = tempFolder.newFolder("edits")
        val copier = CompileCacheCopier(logger)
        val manifest = requireNotNull(copier.exportCurrentProjectToBundle(FakeHostBridge(source), bundle).manifest)
        val host = FakeHostBridge(target)
        val file = File(target, "app/src/main/java/com/demo/Main.kt")
        val result = copier.importBundleIntoTarget(bundle, manifest, host, false, false, {
            check(file.delete())
            null
        }, postReloadValidator = null)
        assertEquals("incompatible", result.reason)
        assertEquals(0, host.reloadCount)
        file.writeText("package com.demo\nclass Main { fun staged() = 1 }")
        runGit(target, "add", "--", file.relativeTo(target).path)
        val retry = copier.importBundleIntoTarget(bundle, manifest, host, false, false, null, postReloadValidator = null)
        assertTrue(retry.message, retry.isSuccess)
        assertTrue(host.deployFileManager.getUncompiledFiles().any { it.file.name == "Main.kt" })
    }

    @Test
    fun `copy still rejects deleted native so, aidl, and custom gradle scripts`() {
        val repoNativeA = initGitAndroidProject("repo-native-a")
        File(repoNativeA, "app/src/main/jniLibs/arm64-v8a/libdemo.so").apply { parentFile.mkdirs(); writeText("so") }
        File(repoNativeA, "app/src/main/aidl/com/demo/IService.aidl").apply { parentFile.mkdirs(); writeText("interface IService {}") }
        File(repoNativeA, "app/dependencies.gradle").writeText("// custom gradle script\n")
        runGit(repoNativeA, "add", ".")
        runGit(repoNativeA, "commit", "-q", "-m", "Add native, aidl, and custom gradle inputs")
        seedFullBuildBaseline(repoNativeA)

        for ((idx, relPath) in listOf(
            "app/src/main/jniLibs/arm64-v8a/libdemo.so",
            "app/src/main/aidl/com/demo/IService.aidl",
            "app/dependencies.gradle",
        ).withIndex()) {
            val wt = addLinkedWorktree(repoNativeA, "repo-native-wt-$idx", "feat/del-$idx")
            assertTrue(File(wt, relPath).delete())
            runGit(wt, "add", "-A")
            runGit(wt, "commit", "-q", "-m", "Delete $relPath")
            val delRes = CompileCacheCopier(logger).copyProjectCache(repoNativeA, FakeHostBridge(wt))
            assertFalse("Deleting $relPath must reject cache copy", delRes.isSuccess)
            assertEquals("incompatible", delRes.reason)
        }
    }

    @Test
    fun `import succeeds when modeled Gradle virtual parent modules have no directory on disk`() {
        val repo = initGitAndroidProject("repo-virtual-parent")
        seedFullBuildBaseline(repo)
        val pathManager = JuggPathManager(repo)
        val existingInfo = requireNotNull(ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).loadPreservingFile())
        val updatedModules = LinkedHashMap(existingInfo.modules)
        for ((name, relDir) in listOf(
            "module_micro_service" to "module_micro_service",
            "P2PLive" to "P2PLive",
            "common.pay" to "common/pay",
            "common.router" to "common/router",
        )) {
            val missingDir = File(repo, relDir)
            assertFalse("Virtual parent dir should not exist on disk: $missingDir", missingDir.exists())
            updatedModules[name] = ModuleInfo.virtualModule.copy(
                name = name,
                moduleType = ModuleInfo.Type.Unknown,
                moduleRootDir = missingDir,
                projectRootDir = repo,
                sourceDirs = emptyList(),
                resourceDirs = emptyList(),
                assetsDirs = emptyList(),
                manifestFile = null,
                buildVariant = "debug",
                buildPathInfo = ModuleBuildPathInfo(repo, missingDir, "debug", buildDirRelativePath = "$relDir/build"),
                gradleModuleName = name.substringAfterLast('.'),
            )
        }
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger)
            .save(existingInfo.copy(modules = updatedModules))

        val copier = CompileCacheCopier(logger)
        val bundle = tempFolder.newFolder("virtual-parent-bundle")
        val export = copier.exportCurrentProjectToBundle(FakeHostBridge(repo), bundle)
        assertTrue("Export with virtual parent modules failed: ${export.message}", export.isSuccess)

        val targetHost = FakeHostBridge(repo)
        val imported = copier.importBundleIntoTarget(
            bundleDir = bundle,
            manifest = requireNotNull(export.manifest),
            targetHost = targetHost,
            alreadyHoldsTargetLock = false,
            requireTargetEmpty = false,
            verifyBeforeCommit = null,
            postReloadValidator = null,
        )
        assertTrue("Expected restore with virtual parent modules to succeed: ${imported.message}", imported.isSuccess)
        assertEquals("copied", imported.outcome)
        assertEquals(1, targetHost.reloadCount)
    }

    @Test
    fun `import fails fast via Git diff before commit when a real module or tracked input is deleted`() {
        val repo = initGitAndroidProject("repo-git-diff-failfast")
        File(repo, "settings.gradle").writeText("include ':app', ':feature'\n")
        File(repo, "feature/build.gradle").apply { parentFile.mkdirs(); writeText("// feature\n") }
        File(repo, "feature/src/main/java/com/demo/Feature.kt").apply {
            parentFile.mkdirs()
            writeText("package com.demo\nclass Feature\n")
        }
        File(repo, "app/src/main/java/com/demo/Extra.kt").apply {
            parentFile.mkdirs()
            writeText("package com.demo\nclass Extra\n")
        }
        runGit(repo, "add", ".")
        runGit(repo, "commit", "-q", "-m", "Add feature module and Extra.kt")
        seedFullBuildBaseline(repo)

        val pathManager = JuggPathManager(repo)
        val existingInfo = requireNotNull(ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).loadPreservingFile())
        val appModule = existingInfo.modules.getValue("app")
        val featureDir = File(repo, "feature")
        val featureModule = appModule.copy(
            name = "feature",
            moduleType = ModuleInfo.Type.Library,
            moduleRootDir = featureDir,
            sourceDirs = listOf(File(featureDir, "src/main/java")),
            resourceDirs = emptyList(),
            assetsDirs = emptyList(),
            manifestFile = null,
            buildPathInfo = ModuleBuildPathInfo(repo, featureDir, "debug", buildDirRelativePath = ""),
            applicationId = null,
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger)
            .save(existingInfo.copy(modules = existingInfo.modules + ("feature" to featureModule)))

        val copier = CompileCacheCopier(logger)
        val bundle = tempFolder.newFolder("git-diff-failfast-bundle")
        val manifest = requireNotNull(copier.exportCurrentProjectToBundle(FakeHostBridge(repo), bundle).manifest)

        // Case 1: Deleting a real module is caught by Git diff before entering commitPreparedToTarget.
        val wtDeletedModule = addLinkedWorktree(repo, "wt-deleted-module", "feat/delete-module")
        assertTrue(File(wtDeletedModule, "feature").deleteRecursively())
        runGit(wtDeletedModule, "add", "-A")
        runGit(wtDeletedModule, "commit", "-q", "-m", "Delete feature module")
        var commitBoundaryReached = false
        val deletedModuleRes = copier.importBundleIntoTarget(
            bundleDir = bundle,
            manifest = manifest,
            targetHost = FakeHostBridge(wtDeletedModule),
            alreadyHoldsTargetLock = false,
            requireTargetEmpty = false,
            verifyBeforeCommit = {
                commitBoundaryReached = true
                null
            },
            postReloadValidator = null,
        )
        assertFalse("Deleted real module must reject cache import", deletedModuleRes.isSuccess)
        assertEquals("incompatible", deletedModuleRes.reason)
        assertTrue(
            "Expected Git diff deletion message, got: ${deletedModuleRes.message}",
            deletedModuleRes.message.contains("deleted or renamed inputs"),
        )
        assertFalse("Expected fail-fast before commit boundary for deleted module", commitBoundaryReached)

        // Case 2: Deleting a single tracked source file inside an existing module also fails fast before commit boundary.
        val wtDeletedSource = addLinkedWorktree(repo, "wt-deleted-source", "feat/delete-source")
        assertTrue(File(wtDeletedSource, "app/src/main/java/com/demo/Extra.kt").delete())
        runGit(wtDeletedSource, "add", "-A")
        runGit(wtDeletedSource, "commit", "-q", "-m", "Delete Extra.kt")
        commitBoundaryReached = false
        val deletedSourceRes = copier.importBundleIntoTarget(
            bundleDir = bundle,
            manifest = manifest,
            targetHost = FakeHostBridge(wtDeletedSource),
            alreadyHoldsTargetLock = false,
            requireTargetEmpty = false,
            verifyBeforeCommit = {
                commitBoundaryReached = true
                null
            },
            postReloadValidator = null,
        )
        assertFalse("Deleted source file must reject cache import", deletedSourceRes.isSuccess)
        assertEquals("incompatible", deletedSourceRes.reason)
        assertFalse("Expected fail-fast before commit boundary for deleted source", commitBoundaryReached)
    }

    @Test
    fun `ANDROID_TEST baseline prefers Application module over androidTest library modules and falls back when no Application exists`() {
        val repo = initGitAndroidProject("repo-android-test-primary")
        seedFullBuildBaseline(repo)
        val pathManager = JuggPathManager(repo)
        val existingInfo = requireNotNull(ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).loadPreservingFile())
        val appModule = existingInfo.modules.getValue("app")

        val libDir = File(repo, "aaa_lib").apply { mkdirs() }
        val libTestClassesDir = File(libDir, "build/tmp/kotlin-classes/jooxDebugAndroidTest").apply { mkdirs() }
        File(libTestClassesDir, "LibTest.class").writeBytes(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
        val libMain = appModule.copy(
            name = "aaa_lib",
            moduleType = ModuleInfo.Type.Library,
            moduleRootDir = libDir,
            sourceDirs = listOf(File(libDir, "src/main/java")),
            resourceDirs = emptyList(),
            assetsDirs = emptyList(),
            manifestFile = null,
            buildVariant = "jooxDebug",
            buildPathInfo = ModuleBuildPathInfo(repo, libDir, "jooxDebug", buildDirRelativePath = ""),
            applicationId = null,
            instrumentationTargetPackage = null,
        )
        val libAndroidTest = libMain.copy(
            name = "aaa_lib.androidTest",
            sourceDirs = listOf(File(libDir, "src/androidTest/java")),
            buildVariant = "jooxDebugAndroidTest",
            buildPathInfo = ModuleBuildPathInfo(repo, libDir, "jooxDebugAndroidTest", buildDirRelativePath = ""),
            instrumentationTargetPackage = "com.demo.aaa_lib.test",
        )
        val appAndroidTest = appModule.copy(
            name = "app.androidTest",
            moduleType = ModuleInfo.Type.Library,
            sourceDirs = listOf(File(repo, "app/src/androidTest/java")),
            buildVariant = "debugAndroidTest",
            buildPathInfo = ModuleBuildPathInfo(repo, File(repo, "app"), "debugAndroidTest", buildDirRelativePath = ""),
            instrumentationTargetPackage = "com.demo",
        )

        // Place androidTest library modules BEFORE the Application module (as happens alphabetically in real projects).
        val mixedModules = linkedMapOf(
            "aaa_lib" to libMain,
            "aaa_lib.androidTest" to libAndroidTest,
            "app" to appModule,
            "app.androidTest" to appAndroidTest,
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).save(JuggProjectInfo(mixedModules, null))
        val compileContextDb = CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger)
        val baseApk = File(repo, "app/build/outputs/apk/debug/app-debug.apk")
        val apkInfos = listOf(ApkInfo(listOf(ApkFileUnit("com.demo", "app", true, baseApk)), "com.demo"))
        compileContextDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.ANDROID_TEST, System.currentTimeMillis()),
            apkInfos,
            mixedModules,
        )

        val host = FakeHostBridge(repo)
        val copier = CompileCacheCopier(logger)

        val switchOutcome = copier.inspectActiveBaselineForSwitchBackup(
            host,
            BuildTarget.ANDROID_TEST,
            "./gradlew :app:assembleProDebug",
        )
        assertTrue("Expected Ready switch inspection, got $switchOutcome", switchOutcome is SwitchBaselineInspectionOutcome.Ready)
        val switchReady = (switchOutcome as SwitchBaselineInspectionOutcome.Ready).inspection
        assertEquals("app", switchReady.appModuleName)
        assertEquals("debug", switchReady.buildVariant)
        assertEquals("ANDROID_TEST", switchReady.buildTarget)

        val manualOutcome = copier.inspectActiveBaselineForManualSave(host)
        assertTrue("Expected Ready manual save inspection, got $manualOutcome", manualOutcome is ManualSaveBaselineInspectionOutcome.Ready)
        val manualReady = (manualOutcome as ManualSaveBaselineInspectionOutcome.Ready).inspection
        assertEquals("app", manualReady.appModuleName)
        assertEquals("debug", manualReady.buildVariant)
        assertEquals("ANDROID_TEST", manualReady.buildTarget)

        val exportResult = copier.exportCurrentProjectToBundle(host, tempFolder.newFolder("android-test-bundle"))
        assertTrue("Expected ANDROID_TEST export to succeed: ${exportResult.message}", exportResult.isSuccess)
        val manifest = requireNotNull(exportResult.manifest)
        assertEquals("app", manifest.appModuleName)
        assertEquals("debug", manifest.buildVariant)
        assertEquals("ANDROID_TEST", manifest.buildTarget)

        // Pure library instrumentation project (no Application module) still falls back to the androidTest module.
        val libraryOnlyModules = linkedMapOf(
            "aaa_lib" to libMain,
            "aaa_lib.androidTest" to libAndroidTest,
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).save(JuggProjectInfo(libraryOnlyModules, null))
        compileContextDb.saveCompileContext(
            FullBuildInfo("./gradlew :aaa_lib:assembleJooxDebugAndroidTest", BuildTarget.ANDROID_TEST, System.currentTimeMillis()),
            apkInfos,
            libraryOnlyModules,
        )
        val libOnlyOutcome = copier.inspectActiveBaselineForManualSave(host)
        assertTrue("Expected Ready inspection for library-only project, got $libOnlyOutcome", libOnlyOutcome is ManualSaveBaselineInspectionOutcome.Ready)
        val libOnlyReady = (libOnlyOutcome as ManualSaveBaselineInspectionOutcome.Ready).inspection
        assertEquals("aaa_lib.androidTest", libOnlyReady.appModuleName)
        assertEquals("jooxDebugAndroidTest", libOnlyReady.buildVariant)
    }

    @Test
    fun `planImport and executeImport share single relocation pass and gate feasibility checks to auto-recovery only`() {
        val oldMaxPoints = JuggSettings.maxCompileSourceFilePoints
        try {
            JuggSettings.maxCompileSourceFilePoints = 5
            val repoA = initGitAndroidProject("repo-plan-exec-a")
            val repoB = addLinkedWorktree(repoA, "repo-plan-exec-b", "feature/plan-exec")
            File(repoB, "included_lib").mkdirs()
            seedFullBuildBaseline(
                projectDir = repoA,
                withIncludedBuild = true,
                withDeployedOutputs = true,
            )

            // Modify app/build.gradle and 2 Kotlin files in target B so auto-recovery feasibility checks reject,
            // while explicit copy/restore (checkAutoRecoveryFeasibility = false) still succeeds.
            File(repoB, "app/build.gradle").writeText("// target build.gradle edit\n")
            File(repoB, "app/src/main/java/com/demo/Extra1.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Extra1\n")
            }
            File(repoB, "app/src/main/java/com/demo/Extra2.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Extra2\n")
            }
            runGit(repoB, "add", ".")
            runGit(repoB, "commit", "-q", "-m", "Modify build.gradle and 2 kt files in B")

            val copier = CompileCacheCopier(logger)
            val bundle = tempFolder.newFolder("plan-exec-bundle")
            val manifest = requireNotNull(copier.exportCurrentProjectToBundle(FakeHostBridge(repoA), bundle).manifest)
            val targetHost = FakeHostBridge(repoB)

            // 1. Auto-recovery feasibility mode rejects build.gradle divergence silently.
            val autoBuildReject = copier.planImport(
                bundleDir = bundle,
                manifest = manifest,
                targetHost = targetHost,
                options = ImportPlanOptions(checkAutoRecoveryFeasibility = true, allowChangedBuildFiles = false),
            )
            assertTrue("Expected auto-recovery planImport to reject changed build.gradle, got $autoBuildReject", autoBuildReject is ImportPlanResult.Incompatible)
            assertTrue((autoBuildReject as ImportPlanResult.Incompatible).message.contains("Build files changed"))

            // 2. Auto-recovery feasibility mode with allowChangedBuildFiles=true still rejects TooManyChanges.
            val autoTmcReject = copier.planImport(
                bundleDir = bundle,
                manifest = manifest,
                targetHost = targetHost,
                options = ImportPlanOptions(checkAutoRecoveryFeasibility = true, allowChangedBuildFiles = true),
            )
            assertTrue("Expected auto-recovery planImport to reject TooManyChanges, got $autoTmcReject", autoTmcReject is ImportPlanResult.Incompatible)
            assertTrue((autoTmcReject as ImportPlanResult.Incompatible).message.contains("Too many changed source files"))

            // 3. Explicit restore/copy mode (default options) builds PreparedImportPlan with relocated models & executes once.
            val explicitPlanResult = copier.planImport(bundle, manifest, targetHost)
            assertTrue("Expected explicit planImport to succeed, got $explicitPlanResult", explicitPlanResult is ImportPlanResult.Ready)
            val plan = (explicitPlanResult as ImportPlanResult.Ready).plan
            assertEquals(repoB.canonicalFile, plan.targetProjectDir)
            assertEquals("feature/plan-exec", plan.targetBranch)
            assertEquals(1, plan.relocatedIncludedInfos.size)
            assertEquals(repoB.canonicalFile, plan.relocatedPrimary.modules.getValue("app").projectRootDir)

            val execResult = copier.executeImport(
                plan = plan,
                targetHost = targetHost,
                alreadyHoldsTargetLock = false,
                requireTargetEmpty = false,
                verifyBeforeCommit = null,
                postReloadValidator = null,
            )
            assertTrue("Expected executeImport to succeed: ${execResult.message}", execResult.isSuccess)
            assertEquals("copied", execResult.outcome)
            assertEquals(1, targetHost.reloadCount)
            assertEquals(
                "feature/plan-exec",
                DeployHistoryData.load(
                    File(targetHost.pathManager.deployHistoryDbDir, "deploy_history.json"),
                    isUseCache = false,
                )?.gitBranch,
            )
        } finally {
            JuggSettings.maxCompileSourceFilePoints = oldMaxPoints
        }
    }

    @Test
    fun `planImport rejects diverged build files even when bundle has stashed build_files and rejects path traversal`() {
        val repoA = initGitAndroidProject("repo-plan-build-files-a")
        val repoB = addLinkedWorktree(repoA, "repo-plan-build-files-b", "feature/plan-build-files")
        seedFullBuildBaseline(repoA)

        // Seed a non-empty build_files/ stash (e.g. stashed AndroidManifest.xml) in source before export.
        val sourceBuildFilesDir = File(JuggPathManager(repoA).deployHistoryDbDir, "build_files").apply { mkdirs() }
        File(sourceBuildFilesDir, "app_src_main_AndroidManifest.xml").writeText("<manifest package=\"com.demo\"/>\n")

        val copier = CompileCacheCopier(logger)
        val bundle = tempFolder.newFolder("plan-build-files-bundle")
        val manifest = requireNotNull(copier.exportCurrentProjectToBundle(FakeHostBridge(repoA), bundle).manifest)
        assertTrue(File(bundle, "build_files").listFiles()?.isNotEmpty() == true)

        // Modify app/build.gradle in target B.
        File(repoB, "app/build.gradle").writeText("// changed in target B\n")
        runGit(repoB, "add", "app/build.gradle")
        runGit(repoB, "commit", "-q", "-m", "Update app/build.gradle in B")

        val targetHost = FakeHostBridge(repoB)
        val rejected = copier.planImport(
            bundleDir = bundle,
            manifest = manifest,
            targetHost = targetHost,
            options = ImportPlanOptions(checkAutoRecoveryFeasibility = true, allowChangedBuildFiles = false),
        )
        assertTrue(
            "Diverged app/build.gradle must be rejected even when bundle build_files/ is non-empty, got $rejected",
            rejected is ImportPlanResult.Incompatible && rejected.message.contains("Build files changed"),
        )

        // Path traversal in manifest metadata must fail fast in planImport before reading files.
        val maliciousManifest = manifest.copy(includedBuildSnapshotNames = listOf("../escape.json"))
        val traversalRejected = copier.planImport(bundle, maliciousManifest, targetHost)
        assertTrue(
            "Unsafe includedBuildSnapshotNames must be rejected in planImport, got $traversalRejected",
            traversalRejected is ImportPlanResult.Incompatible && traversalRejected.reason == "sourceInvalid",
        )
    }

    @Test
    fun `copyProjectCache allows nested linked worktree under main repo while still rejecting same-checkout subproject`() {
        val mainRepo = initGitAndroidProject("abc-nested-main")
        seedFullBuildBaseline(mainRepo)

        // Create a linked worktree nested directly inside the main repository (abc/xxx).
        val nestedWorktree = File(mainRepo, "xxx")
        runGit(mainRepo, "worktree", "add", "-b", "feature/nested-copy", nestedWorktree.absolutePath)

        val copier = CompileCacheCopier(logger)
        val nestedResult = copier.copyProjectCache(mainRepo, FakeHostBridge(nestedWorktree))
        assertTrue(
            "Copying cache from main repo to nested linked worktree must succeed: $nestedResult",
            nestedResult.isSuccess,
        )
        assertEquals("copied", nestedResult.outcome)

        // Copying from main repo into a Gradle subproject inside the same checkout must still be rejected.
        val sameCheckoutSubproject = File(mainRepo, "app")
        val subprojectResult = copier.copyProjectCache(mainRepo, FakeHostBridge(sameCheckoutSubproject))
        assertFalse(subprojectResult.isSuccess)
        assertEquals("invalidTarget", subprojectResult.reason)
    }

    private fun initGitAndroidProject(name: String): File {
        val dir = tempFolder.newFolder(name)
        File(dir, "settings.gradle").writeText("include ':app'\n")
        File(dir, "app/build.gradle").apply { parentFile.mkdirs(); writeText("// app\n") }
        File(dir, "app/src/main/java/com/demo/Main.kt").apply {
            parentFile.mkdirs()
            writeText("package com.demo\nclass Main\n")
        }
        File(dir, "app/src/main/AndroidManifest.xml").apply {
            parentFile.mkdirs()
            writeText("<manifest package=\"com.demo\"/>\n")
        }
        runGit(dir, "init", "-b", "main")
        runGit(dir, "config", "user.email", "test@jugg.dev")
        runGit(dir, "config", "user.name", "Jugg Test")
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-q", "-m", "Initial commit")
        return dir
    }

    private fun addLinkedWorktree(mainRepo: File, dirName: String, branchName: String): File {
        val wtDir = File(tempFolder.root, dirName)
        runGit(mainRepo, "worktree", "add", "-b", branchName, wtDir.absolutePath)
        return wtDir
    }

    private fun seedFullBuildBaseline(
        projectDir: File,
        withSplitApk: Boolean = false,
        withIncludedBuild: Boolean = false,
        withDeployedOutputs: Boolean = false,
        fullCommitOverride: String? = null,
    ) {
        val pathManager = JuggPathManager(projectDir)
        val kotlinClasses = File(projectDir, "app/build/tmp/kotlin-classes/debug").apply { mkdirs() }
        File(kotlinClasses, "Main.class").writeBytes(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
        val apkDir = File(projectDir, "app/build/outputs/apk/debug").apply { mkdirs() }
        val baseApk = File(apkDir, "app-debug.apk").also { writeMinimalZipApk(it, "fake-base-apk") }
        val apkUnits = mutableListOf(ApkFileUnit("com.demo", "app", true, baseApk))
        if (withSplitApk) {
            val featureApk = File(apkDir, "feature-debug.apk").also { writeMinimalZipApk(it, "fake-feature-apk") }
            apkUnits += ApkFileUnit("com.demo", "feature", true, featureApk)
        }
        val apkInfos = listOf(ApkInfo(apkUnits, "com.demo"))

        val appModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            moduleRootDir = File(projectDir, "app"),
            projectRootDir = projectDir,
            sourceDirs = listOf(File(projectDir, "app/src/main/java")),
            resourceDirs = listOf(File(projectDir, "app/src/main/res")),
            assetsDirs = listOf(File(projectDir, "app/src/main/assets")),
            manifestFile = File(projectDir, "app/src/main/AndroidManifest.xml"),
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(
                projectRootDir = projectDir,
                moduleRootDir = File(projectDir, "app"),
                buildVariant = "debug",
                buildDirRelativePath = "",
            ),
            applicationId = "com.demo",
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger)
            .save(JuggProjectInfo(mapOf("app" to appModule), null))

        if (withIncludedBuild) {
            val incDir = File(projectDir, "included_lib").apply { mkdirs() }
            val incMod = appModule.copy(
                name = "included_lib",
                moduleType = ModuleInfo.Type.Library,
                moduleRootDir = incDir,
                sourceDirs = listOf(File(incDir, "src/main/java")),
                buildPathInfo = ModuleBuildPathInfo(projectDir, incDir, "debug", buildDirRelativePath = ""),
            )
            val incFile = File(pathManager.projectInfosDir, "include_build_1_gradle_project_infos.json")
            ProjectInfoSerializer(incFile, logger).save(JuggProjectInfo(mapOf("included_lib" to incMod), null))
            pathManager.gradleIncludeBuildsFile.writeText(incFile.absolutePath)
        }

        val compileContextDb = CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger)
        compileContextDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, System.currentTimeMillis()),
            apkInfos,
            mapOf("app" to appModule),
        )
        if (withDeployedOutputs) {
            val tmpDexDir = tempFolder.newFolder("tmp-dex-${System.nanoTime()}")
            val dexFile = File(tmpDexDir, "classes.dex").also { writeMinimalValidDex(it) }
            val tmpResDir = tempFolder.newFolder("tmp-res-${System.nanoTime()}")
            val arscFile = File(tmpResDir, "resources.arsc").apply { writeBytes("arsc-data".toByteArray()) }
            val outputs = mutableListOf(
                CompileOutput(CompileOutput.Type.Dex, dexFile, tmpDexDir),
                CompileOutput(CompileOutput.Type.Res, arscFile, tmpResDir, baseApk.path),
            )
            if (withSplitApk) {
                outputs += CompileOutput(CompileOutput.Type.Res, arscFile, tmpResDir, apkUnits[1].apkFile.path)
            }
            compileContextDb.updateDeployedData(outputs)
        }

        val commit = fullCommitOverride ?: (GitManager.createGitManagerAndTrySearchParent(projectDir) as GitManager).getLastCommitHash()!!
        DeployHistoryData(commit, emptyMap(), 0, emptyMap())
            .save(File(pathManager.deployHistoryDbDir, "deploy_history.json"))
        pathManager.historyProjectDirFile.parentFile.mkdirs()
        pathManager.historyProjectDirFile.writeText(projectDir.path)
    }

    private fun writeMinimalValidDex(target: File) {
        target.parentFile.mkdirs()
        // Valid 112-byte DEX 035 header with zero entries, proper endian tag, SHA-1, and Adler32 checksum.
        val bytes = ByteArray(112)
        val magic = byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte(), '0'.code.toByte(), '3'.code.toByte(), '5'.code.toByte(), 0)
        System.arraycopy(magic, 0, bytes, 0, magic.size)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(32, 112) // file_size
        buf.putInt(36, 112) // header_size
        buf.putInt(40, 0x12345678) // endian_tag
        val sha1 = MessageDigest.getInstance("SHA-1").apply { update(bytes, 32, bytes.size - 32) }.digest()
        System.arraycopy(sha1, 0, bytes, 12, 20)
        val adler = Adler32().apply { update(bytes, 12, bytes.size - 12) }.value.toInt()
        buf.putInt(8, adler)
        target.writeBytes(bytes)
    }

    private fun writeMinimalZipApk(target: File, payload: String) {
        target.parentFile.mkdirs()
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(payload.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    private fun createHistoryManager(projectDir: File): DeployHistoryManager {
        val pm = JuggPathManager(projectDir)
        return DeployHistoryManager(pm, FileChangesHandler(projectDir, pm.juggRootDir, logger), logger)
    }

    private fun runGit(dir: File, vararg args: String) {
        val proc = ProcessBuilder(listOf("git") + args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        check(code == 0) { "git ${args.joinToString(" ")} failed ($code): $output" }
    }

    private inner class FakeHostBridge(
        projectDir: File,
        private val liveSources: Map<File, ILiveCacheSourceHost> = emptyMap(),
        private val failReload: Boolean = false,
        private val compileTarget: Pair<BuildTarget, String>? = null,
    ) : ICompileCacheHostBridge {
        override val pathManager = JuggPathManager(projectDir)
        override fun currentCompileTarget(): Pair<BuildTarget, String>? = compileTarget
        private val fileChangesHandler = FileChangesHandler(projectDir, pathManager.juggRootDir, logger)
        override val deployHistoryManager: IDeployHistoryManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        private val taskRunner = TaskRunnerManager(
            logger = logger,
            deployStateManager = mock(IDeployStateManager::class.java),
            juggServer = mock(JuggServer::class.java),
            hostTaskExecutor = object : IHostTaskExecutor {
                override val isOnEdt = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager = pathManager,
            runtimeType = "standalone",
            runtimeVersion = "test",
            coroutineScope = scope,
        )
        override val deployFileManager = DeployFileManager(pathManager, taskRunner, logger).also { deployFileManagers += it }
        var reloadCount = 0

        override fun isCompiling(): Boolean = false

        override fun <T : Any> tryWithProjectWriteLocked(command: String, claimRuntimeOwner: Boolean, action: () -> T): T? {
            return taskRunner.tryRunProjectWriteLocked(command, claimRuntimeOwner, action)
        }

        override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
            reloadCount++
            if (failReload) return false
            val recover = deployHistoryManager.tryGetContextRecoverInfoFromDb(isOnInit = true) ?: return false
            val model = ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).loadPreservingFile() ?: return false
            deployFileManager.init(recover.compileContextInfo.apkInfos, recover.deployedFiles, null)
            deployFileManager.setForcedRecompilePaths(forcedRecompileRelativePaths.map { File(pathManager.projectDir, it) })
            val appModule = model.modules.values.first()
            val pending = recover.changedFiles.map { f ->
                ChangedFile(CompileFile.Type.Kotlin, f, appModule.sourceDirs.first(), appModule)
            }
            deployFileManager.addChangedFile(pending)
            return true
        }

        override fun clearRuntimeStateAfterCacheRollback() {
            deployFileManager.init(emptyList(), emptyList(), null)
        }

        override fun findLiveSourceHost(canonicalSourceProjectDir: File): ILiveCacheSourceHost? {
            return liveSources[canonicalSourceProjectDir]
        }

        fun awaitIdleProjectLock() {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val acquired = taskRunner.tryRunProjectWriteLocked("Wait for background source index", claimRuntimeOwner = false) { true }
                if (acquired == true) return
                Thread.sleep(20)
            }
        }

        fun asLiveSource(): ILiveCacheSourceHost = object : ILiveCacheSourceHost {
            override val pathManager: JuggPathManager get() = this@FakeHostBridge.pathManager
            override fun isCompiling(): Boolean = false
            override fun <T : Any> tryWithReadSnapshotLocked(command: String, action: (LiveCacheSourceState) -> T): T? {
                return taskRunner.tryRunProjectWriteLocked(command, claimRuntimeOwner = false) {
                    action(
                        LiveCacheSourceState(
                            pathManager = this@FakeHostBridge.pathManager,
                            ownsPendingCompileLog = deployHistoryManager.ownsPendingCompileLog,
                            compiledSinceLastDeployPaths = deployFileManager.getCompiledSinceLastDeployPaths(),
                            forcedRecompileRelativePaths = deployHistoryManager.getForcedRecompilePaths(),
                            hasPendingStagingOutputs = deployFileManager.getStagingFiles().isNotEmpty(),
                        )
                    )
                }
            }
        }
    }
}
