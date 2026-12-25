package com.sickworm.intellij.jugg.project.runtime

import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.actions.CacheMcpToolAction
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.JuggCompilerHelper
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.ICompileEnvironmentSource
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployHistoryData
import com.sickworm.intellij.jugg.deploy.DeployHistoryManager
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IHostDeployStateResolver
import com.sickworm.intellij.jugg.deploy.JuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.run.IdeDeployState
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.ide.bean.InvalidSettingValue
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.dependency.create
import com.sickworm.intellij.jugg.project.info.GradleProjectModelSource
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CompileCacheSnapshotStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val logger = JuggLogger.getGlobalLogger("CompileCacheSnapshotStoreTest")
    private val scopes = mutableListOf<CoroutineScope>()
    private val deployFileManagers = mutableListOf<DeployFileManager>()
    private var savedMaxCount = 5
    private var savedMaxSizeGiB = 10
    private val originalConstRef = JuggSettings.isEnableConstRefTasks

    @Before
    fun setUp() {
        JuggSettings.isEnableConstRefTasks = false
        savedMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        savedMaxSizeGiB = JuggSettings.maxCacheSnapshotSizeGiB
        JuggSettings.maxCacheSnapshotsPerProject = 5
        JuggSettings.maxCacheSnapshotSizeGiB = 10
    }

    @After
    fun tearDown() {
        JuggSettings.maxCacheSnapshotsPerProject = savedMaxCount
        JuggSettings.maxCacheSnapshotSizeGiB = savedMaxSizeGiB
        JuggSettings.isEnableConstRefTasks = originalConstRef
        deployFileManagers.forEach { runCatching { it.dispose() } }
        deployFileManagers.clear()
        scopes.forEach { runCatching { it.cancel() } }
        scopes.clear()
    }

    @Test
    fun `quota settings enforce positive integers and lowering quota does not invalidate baselines`() {
        val editor = JuggSettingsEditor()
        assertEquals(5, editor.get("maxCacheSnapshotsPerProject")["value"].toString().toInt())
        assertEquals(10, editor.get("maxCacheSnapshotSizeGiB")["value"].toString().toInt())

        val setCount = editor.set("maxCacheSnapshotsPerProject", "2")
        assertEquals(true, setCount["changed"])
        assertNull("Quota edits must not trigger project baseline invalidation", setCount["effects"])

        val setSize = editor.set("maxCacheSnapshotSizeGiB", "5")
        assertEquals(true, setSize["changed"])
        assertNull(setSize["effects"])

        var threwZero = false
        try {
            editor.set("maxCacheSnapshotsPerProject", "0")
        } catch (_: InvalidSettingValue) {
            threwZero = true
        }
        assertTrue(threwZero)

        var threwNeg = false
        try {
            editor.set("maxCacheSnapshotSizeGiB", "-1")
        } catch (_: InvalidSettingValue) {
            threwNeg = true
        }
        assertTrue(threwNeg)

        editor.reset("maxCacheSnapshotsPerProject")
        editor.reset("maxCacheSnapshotSizeGiB")
        assertEquals(5, JuggSettings.maxCacheSnapshotsPerProject)
        assertEquals(10, JuggSettings.maxCacheSnapshotSizeGiB)
    }

    @Test
    fun `default and named slots handle slashes dedup detached head eviction protection and orphaned drop`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-root")
        val repo = initGitRepo("snap-repo")
        val host = TestHostBridge(repo)
        val store = CompileCacheSnapshotStore(host, logger, snapshotsDir)
        JuggSettings.maxCacheSnapshotsPerProject = 3

        // Save on main -> default slot.
        seedBaseline(repo, "apk-main-v1")
        val saveMain1 = store.saveSnapshot(null)
        assertTrue("saveMain1 failed: $saveMain1", saveMain1.isSuccess)
        assertEquals("saved", saveMain1.outcome)
        val mainId1 = saveMain1.data["snapshotId"] as String

        // Identical content reuses same snapshot ID.
        val saveMainSame = store.saveSnapshot(null)
        assertTrue(saveMainSame.isSuccess)
        assertEquals("unchanged", saveMainSame.outcome)
        assertEquals(mainId1, saveMainSame.data["snapshotId"])

        // Same HEAD but DIFFERENT compiled artifact content produces a new ID and replaces old generation.
        seedBaseline(repo, "apk-main-v2")
        val saveMain2 = store.saveSnapshot(null)
        assertTrue(saveMain2.isSuccess)
        assertEquals("saved", saveMain2.outcome)
        val mainId2 = saveMain2.data["snapshotId"] as String
        assertNotEquals(mainId1, mainId2)
        assertEquals(mainId1, saveMain2.data["replacedSnapshotId"])

        // Branch with slash -> default slot.
        runGit(repo, "checkout", "-q", "-b", "feature/player")
        seedBaseline(repo, "apk-feature-player")
        val saveFeature = store.saveSnapshot(null)
        assertTrue(saveFeature.isSuccess)
        val featureId = saveFeature.data["snapshotId"] as String
        assertEquals("feature/player", saveFeature.data["branch"])

        // Named snapshot uses its own slot and follows uniform LRU eviction (no permanent lock).
        val saveNamed = store.saveSnapshot("release-cut")
        assertTrue(saveNamed.isSuccess)
        val namedId = saveNamed.data["snapshotId"] as String
        assertEquals(false, saveNamed.data["isProtected"])

        // Restore main so main's lastUsedAt becomes newer than feature/player!
        runGit(repo, "checkout", "-q", "main")
        Thread.sleep(15)
        val restoreMain = store.restoreSnapshot(null)
        assertTrue("restoreMain failed: $restoreMain", restoreMain.isSuccess)
        assertEquals("restored", restoreMain.outcome)

        // Now save a 4th branch (hotfix) with quota=3 -> must evict feature/player (oldest lastUsedAt, unnamed), keeping main & release-cut!
        runGit(repo, "checkout", "-q", "-b", "hotfix")
        seedBaseline(repo, "apk-hotfix")
        val saveHotfix = store.saveSnapshot(null)
        assertTrue("saveHotfix failed: $saveHotfix", saveHotfix.isSuccess)
        @Suppress("UNCHECKED_CAST")
        val evicted = saveHotfix.data["evictedSnapshotIds"] as List<String>
        assertEquals(listOf(featureId), evicted)

        // Detached HEAD supports default save under detached/<commit> and default restore.
        val headCommit = (GitManager.createGitManagerAndTrySearchParent(repo) as GitManager).getLastCommitHash()!!
        runGit(repo, "checkout", "-q", "--detach", headCommit)
        val detachedSave = store.saveSnapshot(null)
        assertTrue("Detached HEAD default save should succeed: $detachedSave", detachedSave.isSuccess)
        val detachedRestore = store.restoreSnapshot(null)
        assertTrue("Detached HEAD default restore should succeed: $detachedRestore", detachedRestore.isSuccess)

        // Named snapshot on detached HEAD works, and under quota=2 all snapshots (including named) follow uniform LRU eviction!
        JuggSettings.maxCacheSnapshotsPerProject = 2
        val named2 = store.saveSnapshot("second-named")
        assertTrue("Expected LRU eviction to fit named2: $named2", named2.isSuccess)
        val named2Id = named2.data["snapshotId"] as String
        Thread.sleep(15)
        val named3 = store.saveSnapshot("third-named")
        assertTrue("Named snapshots must participate in uniform LRU eviction: $named3", named3.isSuccess)
        @Suppress("UNCHECKED_CAST")
        val named3Evicted = named3.data["evictedSnapshotIds"] as List<String>
        assertEquals(1, named3Evicted.size)
        assertFalse("Newest named2 must survive LRU eviction", named2Id in named3Evicted)

        // Cross-project orphaned record: save from project2, delete project2 directory, list --all & drop from project1!
        val repo2 = initGitRepo("snap-repo-orphan")
        seedBaseline(repo2, "apk-orphan")
        val store2 = CompileCacheSnapshotStore(TestHostBridge(repo2), logger, snapshotsDir)
        val saveOrphan = store2.saveSnapshot("orphan-snap")
        assertTrue(saveOrphan.isSuccess)
        val orphanId = saveOrphan.data["snapshotId"] as String
        repo2.deleteRecursively()

        val listAll = store.listSnapshots(all = true)
        assertTrue(listAll.isSuccess)
        @Suppress("UNCHECKED_CAST")
        val allItems = listAll.data["snapshots"] as List<Map<String, Any?>>
        val orphanItem = allItems.first { it["id"] == orphanId }
        assertEquals(false, orphanItem["projectExists"])

        // Drop orphaned protected snapshot by exact ID from repo1!
        val dropOrphan = store.dropSnapshot(orphanId)
        assertTrue(dropOrphan.isSuccess)
        assertEquals("dropped", dropOrphan.outcome)

        // Dropping expired/unknown ID returns snapshotNotFound; bad format returns INVALID_PARAMS.
        assertEquals("snapshotNotFound", store.dropSnapshot(orphanId).reason)
        assertEquals("INVALID_PARAMS", store.dropSnapshot("../escape").reason)
    }

    @Test
    fun `concurrent saves never penetrate per-project snapshot quota`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-concurrent")
        val repo = initGitRepo("snap-concurrent")
        seedBaseline(repo, "apk-base")
        JuggSettings.maxCacheSnapshotsPerProject = 2

        val host = TestHostBridge(repo)
        val store = CompileCacheSnapshotStore(host, logger, snapshotsDir)
        JuggSettings.maxCacheSnapshotsPerProject = 3
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map { idx ->
                pool.submit(Callable {
                    store.saveSnapshot("concurrent-$idx")
                })
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }

        val listRes = store.listSnapshots(all = false)
        @Suppress("UNCHECKED_CAST")
        val snapshots = listRes.data["snapshots"] as List<Map<String, Any?>>
        assertTrue("Concurrent saves must never exceed maxCacheSnapshotsPerProject=2, got ${snapshots.size}", snapshots.size <= 2)
    }

    @Test
    fun `cache mcp action validates per-action arguments and enforces projectDir match`() {
        val action = CacheMcpToolAction()
        val runtime = mock(IMcpRuntime::class.java)
        `when`(runtime.projectDir).thenReturn("/tmp/project-b")
        `when`(runtime.logger).thenReturn(logger)

        val wrongProject = action.execute(mapOf("projectDir" to "/tmp/other", "action" to "list"), runtime)
        assertEquals(McpToolStatus.ERROR, wrongProject.status)
        assertEquals(McpErrorCode.PROJECT_NOT_INITIALIZED, wrongProject.errorCode)

        val badCopyArg = action.execute(
            mapOf("projectDir" to "/tmp/project-b", "action" to "copy", "sourceProjectDir" to "/tmp/a", "name" to "bad"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, badCopyArg.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, badCopyArg.errorCode)

        val missingDropId = action.execute(mapOf("projectDir" to "/tmp/project-b", "action" to "drop"), runtime)
        assertEquals(McpToolStatus.ERROR, missingDropId.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, missingDropId.errorCode)
    }

    @Test
    fun `auto recovery in JuggCompilerHelper restores once before fallback and skips ForceGradle or status`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-auto")
        val repo = initGitRepo("auto-recover-repo")
        seedBaseline(repo, "apk-branch-a", compileCommand = "./gradlew :app:assembleDebug")

        val pathManager = JuggPathManager(repo)
        val fileChangesHandler = FileChangesHandler(repo, pathManager.juggRootDir, logger)
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        val targetManager = mock(IDeployTargetManager::class.java)
        `when`(targetManager.getSelectedDevices()).thenReturn(emptyList())
        `when`(targetManager.getTargetDevices(null)).thenReturn(emptyList())
        val stateManager = DeployStateManager(
            targetManager,
            historyManager,
            IHostDeployStateResolver { _, _ -> IdeDeployState.ok },
            logger,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val juggServer = mock(JuggServer::class.java)
        val taskRunner = TaskRunnerManager(
            logger, stateManager, juggServer,
            object : IHostTaskExecutor {
                override val isOnEdt = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager, "standalone", "test", scope,
        )
        val deployFileManager = DeployFileManager(pathManager, taskRunner, logger).also { deployFileManagers += it }
        val depChangeManager = IDependencyChangeManager.create(logger)
        val fakeAndroidHome = tempFolder.newFolder("fake-android-sdk").also { sdk ->
            val androidJar = File(sdk, "platforms/android-34/android.jar").apply { parentFile.mkdirs() }
            ZipOutputStream(FileOutputStream(androidJar)).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                zip.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            File(sdk, "build-tools/34.0.0/aapt2").apply { parentFile.mkdirs(); writeText("") }
        }
        val envSource = object : ICompileEnvironmentSource {
            override fun getAndroidHome(logger: com.intellij.openapi.diagnostic.Logger): File = fakeAndroidHome
            override fun buildCompileEnv(logger: com.intellij.openapi.diagnostic.Logger): List<String> = emptyList()
        }
        val compileContextManager = CompileContextManager(
            pathManager,
            GradleProjectModelSource(pathManager, logger),
            deployFileManager,
            historyManager,
            com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager(repo, pathManager.customCompilerDir, juggServer, logger),
            envSource,
            com.sickworm.intellij.jugg.compiler.ICompileContext.Scene.IDE,
            logger,
        )
        val localFetchManager = GradleProjectInfoLocalFetchManager(
            pathManager, compileContextManager, taskRunner, depChangeManager, historyManager, envSource, logger,
        )
        val gitDetector = GitFileChangesDetector(historyManager, deployFileManager, taskRunner, logger)
        val runningStatus = JuggRunningTaskStatusManager()

        var reloadCalls = 0
        val bridge = object : ICompileCacheHostBridge {
            override val pathManager = pathManager
            override val deployHistoryManager: IDeployHistoryManager = historyManager
            override val deployFileManager: DeployFileManager = deployFileManager
            override fun isCompiling(): Boolean = false
            override fun <T : Any> tryWithProjectWriteLocked(command: String, claimRuntimeOwner: Boolean, action: () -> T): T? = action()
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                reloadCalls++
                historyManager.invalidateCache()
                val recover = historyManager.tryGetContextRecoverInfoFromDb(isOnInit = true) ?: return false
                compileContextManager.setCompileContext(recover.compileContextInfo, reloadProjectModel = true)
                deployFileManager.init(recover.compileContextInfo.apkInfos, recover.deployedFiles, null)
                fileChangesHandler.init(compileContextManager.compileContext)
                gitDetector.init(repo, compileContextManager.compileContext.modules)
                return true
            }
            override fun clearRuntimeStateAfterCacheRollback() {
                deployFileManager.init(emptyList(), emptyList(), null)
            }
        }
        val store = CompileCacheSnapshotStore(bridge, logger, snapshotsDir)
        val compilerHelper = JuggCompilerHelper(
            pathManager, juggServer, targetManager, stateManager, deployFileManager, historyManager,
            runningStatus, compileContextManager, fileChangesHandler, depChangeManager,
            localFetchManager, envSource, gitDetector, taskRunner, logger,
        )
        compilerHelper.cacheSnapshotStore = store

        // Save snapshot for branch main, then wipe active baseline (simulating another branch overwrote/cleaned cache).
        assertTrue(store.saveSnapshot(null).isSuccess)
        historyManager.deleteDeployHistory()
        assertFalse(historyManager.hasBeenFullCompiled)

        // 1. status checkFallback() must NOT trigger auto-recovery!
        assertNotNull(compilerHelper.checkFallback())
        assertEquals(0, reloadCalls)
        assertFalse(historyManager.hasBeenFullCompiled)

        // 2. Force Gradle must NOT trigger auto-recovery before entering Gradle fallback.
        class GradleFallbackStopped : RuntimeException()
        val options = createTestCompileOptions(repo, pathManager, "./gradlew :app:assembleDebug")
        val forceHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
            override var isForceGradleCompile: Boolean = true
            override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                if (isGradleCompile) throw GradleFallbackStopped()
            }
        }
        var forceEnteredGradle = false
        try {
            compilerHelper.compile(options, forceHandler)
        } catch (_: GradleFallbackStopped) {
            forceEnteredGradle = true
        }
        assertTrue("Force Gradle should proceed straight to Gradle fallback", forceEnteredGradle)
        assertEquals(0, reloadCalls)

        // 3. Unmatched compile command skips auto-recovery and falls through to Gradle fallback.
        val unmatchedOptions = createTestCompileOptions(repo, pathManager, "./gradlew :app:assembleRelease")
        val interceptGradleHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
            override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                if (isGradleCompile) throw GradleFallbackStopped()
            }
        }
        var unmatchedEnteredGradle = false
        try {
            compilerHelper.compile(unmatchedOptions, interceptGradleHandler)
        } catch (_: GradleFallbackStopped) {
            unmatchedEnteredGradle = true
        }
        assertTrue("Unmatched command should fall through to Gradle fallback", unmatchedEnteredGradle)
        assertEquals(0, reloadCalls)

        // 4. Matching command triggers single-shot auto-recovery, restores baseline, and enters incremental compile (no Gradle!).
        compilerHelper.juggCompiler = mock(com.sickworm.intellij.jugg.compiler.JuggCompiler::class.java)
        val hitRes = compilerHelper.compile(options, interceptGradleHandler)
        assertEquals("Unexpected reload calls; hitRes=$hitRes", 1, reloadCalls)
        assertTrue("Baseline must be restored after auto-recovery; hitRes=$hitRes", historyManager.hasBeenFullCompiled)
        assertTrue("Auto-recovery incremental compile should succeed; hitRes=$hitRes", hitRes.isSuccess)
        assertFalse("Auto-recovery must prevent Gradle fallback; hitRes=$hitRes", hitRes.isGradleCompile)
    }

    @Test
    fun `restore holds active lease blocking concurrent drop keeps lock inode on release and reclaims lock on drop`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-lease")
        val repo = initGitRepo("snap-lease-repo")
        seedBaseline(repo, "apk-lease-v1")

        val baseBridge = TestHostBridge(repo)
        val dropDuringRestoreResult = AtomicReference<CacheOperationResult?>()
        val lockExistedDuringRestore = AtomicReference<Boolean>(false)
        lateinit var store: CompileCacheSnapshotStore
        lateinit var savedId: String

        val observingBridge = object : ICompileCacheHostBridge by baseBridge {
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                val lockFile = File(snapshotsDir, "in_use/$savedId.lock")
                lockExistedDuringRestore.set(lockFile.isFile)
                dropDuringRestoreResult.set(store.dropSnapshot(savedId))
                return baseBridge.reloadAfterCacheImport(forcedRecompileRelativePaths)
            }
        }
        store = CompileCacheSnapshotStore(observingBridge, logger, snapshotsDir)

        val saveRes = store.saveSnapshot(null)
        assertTrue("save failed: $saveRes", saveRes.isSuccess)
        savedId = saveRes.data["snapshotId"] as String

        val restoreRes = store.restoreSnapshot(null)
        assertTrue("restore failed: $restoreRes", restoreRes.isSuccess)
        assertEquals(true, lockExistedDuringRestore.get())
        val dropWhileBusy = dropDuringRestoreResult.get()
        assertNotNull(dropWhileBusy)
        assertFalse("Concurrent drop while restore holds lease must fail", dropWhileBusy!!.isSuccess)
        assertEquals("snapshotBusy", dropWhileBusy.reason)

        // Lease release must not unlink an active snapshot's lock inode.
        val lockFile = File(snapshotsDir, "in_use/$savedId.lock")
        assertTrue("Releasing lease must keep lock file inode until snapshot is removed from index", lockFile.isFile)

        // Once snapshot is dropped and no longer re-acquirable, lock file must be reclaimed.
        val dropAfter = store.dropSnapshot(savedId)
        assertTrue("drop after restore failed: $dropAfter", dropAfter.isSuccess)
        assertFalse("Lock file must be reclaimed once snapshot is removed from index and unheld", lockFile.exists())
    }

    @Test
    fun `tryAutoRecover rejects candidate dropped before global lease acquisition without recreating lock`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-auto-race")
        val repo = initGitRepo("snap-auto-race")
        seedBaseline(repo, "apk-auto-race")

        val baseBridge = TestHostBridge(repo)
        var reloadInvoked = false
        val bridge = object : ICompileCacheHostBridge by baseBridge {
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                reloadInvoked = true
                return baseBridge.reloadAfterCacheImport(forcedRecompileRelativePaths)
            }
        }
        val store = CompileCacheSnapshotStore(bridge, logger, snapshotsDir)
        val saveRes = store.saveSnapshot(null)
        assertTrue(saveRes.isSuccess)
        val candidate = store.findAutoRecoveryCandidate(BuildTarget.APP, "./gradlew :app:assembleDebug")
        assertNotNull(candidate)

        // Simulate the race window where dropSnapshot already removed candidate from index.json
        // before its bundle directory finished deleting on disk.
        val indexFile = File(snapshotsDir, "index.json")
        indexFile.writeText("""{"version": 1, "snapshots": [], "pendingCleanup": []}""")
        val bundleDir = File(snapshotsDir, candidate!!.relativeDir)
        assertTrue("Bundle directory is still on disk during race window", bundleDir.isDirectory)

        val recoverRes = store.tryAutoRecover(candidate) { true }
        assertFalse("Dropped candidate must be rejected after global index recheck even if files still exist", recoverRes.isRecovered)
        assertFalse("Rejected candidate must never trigger host reload", reloadInvoked)
        assertFalse(
            "Rejected candidate must not create lock file",
            File(snapshotsDir, "in_use/${candidate.id}.lock").exists(),
        )
    }

    @Test
    fun `save deduplication verifies bundle integrity outside lock and replaces snapshot when class file is deleted`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-dedup-integrity")
        val repo = initGitRepo("snap-dedup-integrity")
        seedBaseline(repo, "apk-dedup-v1")

        val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)
        val save1 = store.saveSnapshot(null)
        assertTrue("save1 failed: $save1", save1.isSuccess)
        val id1 = save1.data["snapshotId"] as String

        // Corrupt existing snapshot by deleting a compiled class file while keeping manifest.json intact.
        val snapshotDir = snapshotsDir.walkTopDown().first { it.isDirectory && it.name == id1 }
        val classFile = snapshotDir.walkTopDown().first { it.isFile && it.name == "Main.class" }
        assertTrue("Failed to delete class file in snapshot", classFile.delete())
        assertTrue(File(snapshotDir, "manifest.json").isFile)

        val save2 = store.saveSnapshot(null)
        assertTrue("save2 failed: $save2", save2.isSuccess)
        assertEquals("Damaged snapshot must not be deduplicated as unchanged", "saved", save2.outcome)
        val id2 = save2.data["snapshotId"] as String
        assertNotEquals("Damaged snapshot must be replaced with a new ID", id1, id2)
        assertEquals(id1, save2.data["replacedSnapshotId"])

        // Intact generation is still deduplicated on subsequent save.
        val save3 = store.saveSnapshot(null)
        assertTrue("save3 failed: $save3", save3.isSuccess)
        assertEquals("unchanged", save3.outcome)
        assertEquals(id2, save3.data["snapshotId"])
    }

    @Test
    fun `corrupt index is preserved without overwriting and treated as miss by auto recovery`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-corrupt-index")
        val repo = initGitRepo("snap-corrupt-index")
        seedBaseline(repo, "apk-corrupt-idx")

        val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)
        val save1 = store.saveSnapshot("keep-me")
        assertTrue(save1.isSuccess)
        val id1 = save1.data["snapshotId"] as String
        val savedDir = snapshotsDir.walkTopDown().first { it.isDirectory && it.name == id1 }

        val indexFile = File(snapshotsDir, "index.json")
        val corruptContent = "{corrupt json"
        indexFile.writeText(corruptContent)

        val saveAfter = store.saveSnapshot("new-snap")
        assertFalse(saveAfter.isSuccess)
        assertEquals("indexCorrupted", saveAfter.reason)

        val dropAfter = store.dropSnapshot(id1)
        assertFalse(dropAfter.isSuccess)
        assertEquals("indexCorrupted", dropAfter.reason)

        val restoreAfter = store.restoreSnapshot("keep-me")
        assertFalse(restoreAfter.isSuccess)
        assertEquals("indexCorrupted", restoreAfter.reason)

        val listAfter = store.listSnapshots(all = true)
        assertFalse(listAfter.isSuccess)
        assertEquals("indexCorrupted", listAfter.reason)

        assertNull(store.findAutoRecoveryCandidate(BuildTarget.APP, "./gradlew :app:assembleDebug"))

        assertEquals("Corrupt index.json must never be overwritten as empty", corruptContent, indexFile.readText())
        assertTrue("Existing snapshot directory must not be deleted when index is corrupt", savedDir.isDirectory)
    }

    @Test
    fun `save cleans up unindexed orphan snapshots and leaked staging dirs while preserving active staging`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-orphan-staging")
        val repo = initGitRepo("snap-orphan-staging")
        seedBaseline(repo, "apk-orphan-base")

        val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)
        val save1 = store.saveSnapshot("healthy")
        assertTrue(save1.isSuccess)
        val healthyId = save1.data["snapshotId"] as String
        val healthyDir = snapshotsDir.walkTopDown().first { it.isDirectory && it.name == healthyId }

        // Plant an unindexed orphan snapshot directory (simulating crash after publish rename before index write).
        val orphanDir = File(healthyDir.parentFile, "snap_20260101000000_deadbeef").apply {
            mkdirs()
            File(this, "stale.bin").writeBytes(ByteArray(128))
        }

        // Plant a leaked staging directory without an active lock.
        val leakedStagingDir = File(snapshotsDir, ".staging/save_aaaaaaaaaaaa").apply {
            mkdirs()
            File(this, "partial.bin").writeBytes(ByteArray(64))
        }

        // Plant an active staging directory guarded by an active lock file.
        val activeStagingDir = File(snapshotsDir, ".staging/save_bbbbbbbbbbbb").apply {
            mkdirs()
            File(this, "in_progress.bin").writeBytes(ByteArray(64))
        }
        val activeStagingLockFile = File(snapshotsDir, ".staging/save_bbbbbbbbbbbb.lock")
        FileChannel.open(
            activeStagingLockFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
        ).use { ch ->
            ch.lock().use {
                val save2 = store.saveSnapshot("after-cleanup")
                assertTrue("save2 failed: $save2", save2.isSuccess)
                assertTrue("Healthy snapshot must remain intact", healthyDir.isDirectory)
                assertFalse("Unindexed orphan snapshot must be cleaned up", orphanDir.exists())
                assertFalse("Leaked staging directory must be cleaned up", leakedStagingDir.exists())
                assertTrue("Active locked staging directory must be preserved", activeStagingDir.isDirectory)
            }
        }
    }

    @Test
    fun `unsafe or symlinked cleanup paths never escape snapshots root`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-path-safety")
        val outsideVictim = tempFolder.newFolder("outside-victim")
        val victimFile = File(outsideVictim, "important.txt").apply { writeText("do-not-delete") }

        val repo = initGitRepo("snap-path-safety")
        seedBaseline(repo, "apk-path-safety")
        val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)
        val save1 = store.saveSnapshot("safe-one")
        assertTrue(save1.isSuccess)
        val id1 = save1.data["snapshotId"] as String
        val snapDir = snapshotsDir.walkTopDown().first { it.isDirectory && it.name == id1 }
        val relDir = snapDir.relativeTo(snapshotsDir).invariantSeparatorsPath

        // Case 1: Tampered index.json with traversal path in pendingCleanup must be rejected as corrupt without deleting target.
        val indexFile = File(snapshotsDir, "index.json")
        val validIndexJson = indexFile.readText()
        val tamperedJson = validIndexJson.replace(
            "\"pendingCleanup\": []",
            "\"pendingCleanup\": [\"../../outside-victim\"]",
        )
        assertNotEquals(validIndexJson, tamperedJson)
        indexFile.writeText(tamperedJson)

        val saveWithTraversal = store.saveSnapshot("after-traversal")
        assertFalse(saveWithTraversal.isSuccess)
        assertEquals("indexCorrupted", saveWithTraversal.reason)
        assertTrue("Traversal path must not delete outside victim", victimFile.isFile)

        // Case 2: Valid-shaped relativeDir replaced on disk by a symlink to outsideVictim must not follow or delete target.
        indexFile.writeText(validIndexJson)
        snapDir.deleteRecursively()
        Files.createSymbolicLink(snapDir.toPath(), outsideVictim.toPath())

        val dropSymlinked = store.dropSnapshot(id1)
        assertTrue("drop of valid index entry should remove index metadata: $dropSymlinked", dropSymlinked.isSuccess)
        assertTrue("Symlink target outside snapshots root must never be deleted", victimFile.isFile)
        assertEquals("do-not-delete", victimFile.readText())
        assertTrue("Failed symlink cleanup path $relDir must not silently follow target", outsideVictim.isDirectory)
    }

    @Test
    fun `auto recovery treats damaged candidate as miss and propagates rollback failure exception`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-auto-errors")
        val repo = initGitRepo("snap-auto-errors")
        seedBaseline(repo, "apk-auto-errors")

        val baseBridge = TestHostBridge(repo)
        val store = CompileCacheSnapshotStore(baseBridge, logger, snapshotsDir)
        val save1 = store.saveSnapshot(null)
        assertTrue(save1.isSuccess)
        val id1 = save1.data["snapshotId"] as String

        // Damage candidate bundle by removing a class file -> auto-recovery must return miss without throwing.
        val candidate1 = store.findAutoRecoveryCandidate(BuildTarget.APP, "./gradlew :app:assembleDebug")
        assertNotNull(candidate1)
        val snap1Dir = snapshotsDir.walkTopDown().first { it.isDirectory && it.name == id1 }
        val classFile = snap1Dir.walkTopDown().first { it.isFile && it.name == "Main.class" }
        assertTrue(classFile.delete())

        val damagedRes = store.tryAutoRecover(candidate1!!) { true }
        assertFalse("Damaged candidate must be treated as miss", damagedRes.isRecovered)
        assertNotNull(damagedRes.failureReason)

        // Re-save a healthy snapshot, then simulate rollback failure during auto-recovery.
        val save2 = store.saveSnapshot(null)
        assertTrue(save2.isSuccess)
        val id2 = save2.data["snapshotId"] as String
        baseBridge.deployHistoryManager.deleteDeployHistory()

        val failingRollbackBridge = object : ICompileCacheHostBridge by baseBridge {
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean = false
            override fun clearRuntimeStateAfterCacheRollback() {
                throw IllegalStateException("simulated rollback failure")
            }
        }
        val failingStore = CompileCacheSnapshotStore(failingRollbackBridge, logger, snapshotsDir)
        val candidate2 = failingStore.findAutoRecoveryCandidate(BuildTarget.APP, "./gradlew :app:assembleDebug")
        assertNotNull(candidate2)
        assertEquals(id2, candidate2!!.id)

        var thrown: Throwable? = null
        try {
            failingStore.tryAutoRecover(candidate2) { true }
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull("Rollback failure exception must propagate out of tryAutoRecover", thrown)
        val allMessages = generateSequence(thrown) { it.cause }
            .flatMap { sequenceOf(it) + it.suppressed.asSequence() }
            .mapNotNull { it.message }
            .toList()
        assertTrue(
            "Expected rollback failure message in exception chain, got $allMessages",
            allMessages.any { it.contains("simulated rollback failure") || it.contains("rollback") },
        )

        // Even when rollback throws, the snapshot use lease must be released cleanly so drop succeeds.
        val dropAfter = store.dropSnapshot(id2)
        assertTrue("Lease must be released after rollback exception; drop=$dropAfter", dropAfter.isSuccess)
    }

    @Test
    fun `same variant with different compile commands keep separate default slots`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-cmd-slots")
        val repo = initGitRepo("snap-cmd-slots")
        val bridge = TestHostBridge(repo)
        val store = CompileCacheSnapshotStore(bridge, logger, snapshotsDir)

        val cmdDev = "./gradlew :app:assembleDebug -Penv=dev"
        val cmdProd = "./gradlew :app:assembleDebug -Penv=prod"

        seedBaseline(repo, "apk-dev", compileCommand = cmdDev)
        val saveDev = store.saveSnapshot(null)
        assertTrue("saveDev failed: $saveDev", saveDev.isSuccess)

        seedBaseline(repo, "apk-prod", compileCommand = cmdProd)
        val saveProd = store.saveSnapshot(null)
        assertTrue("saveProd failed: $saveProd", saveProd.isSuccess)

        val listed = store.listSnapshots(all = false)
        assertEquals(2, listed.data["count"])
        assertNotNull(store.findAutoRecoveryCandidate(BuildTarget.APP, cmdDev))
        assertNotNull(store.findAutoRecoveryCandidate(BuildTarget.APP, cmdProd))

        // No-arg restore prefers the host's currently selected compile target.
        val targetedBridge = object : ICompileCacheHostBridge by bridge {
            override fun currentCompileTarget(): Pair<BuildTarget, String> = BuildTarget.APP to cmdDev
        }
        val targetedStore = CompileCacheSnapshotStore(targetedBridge, logger, snapshotsDir)
        val restored = targetedStore.restoreSnapshot(null)
        assertTrue("Expected restore to succeed: $restored", restored.isSuccess)
        assertEquals(cmdDev, bridge.deployHistoryManager.getFullBuildInfo()?.compileCommand)
    }

    @Test
    fun `compile command switch supports ask auto never rpc fast dedup quota warning and target protection`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-switch-flow")
        val repo = initGitRepo("snap-switch-flow")
        val cmd1 = "./gradlew :app:assembleEnv1Debug"
        val cmd2 = "./gradlew :app:assembleEnv2Debug"
        val cmd3 = "./gradlew :app:assembleEnv3Debug"
        seedBaseline(repo, "apk-env1", compileCommand = cmd1)

        val pathManager = JuggPathManager(repo)
        val fileChangesHandler = FileChangesHandler(repo, pathManager.juggRootDir, logger)
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val juggServer = mock(JuggServer::class.java)
        val stateManager = mock(IDeployStateManager::class.java)
        `when`(stateManager.updateDeployState()).thenReturn(com.sickworm.intellij.jugg.deploy.JuggDeployState.READY)
        val targetManager = mock(IDeployTargetManager::class.java)
        val depChangeManager = IDependencyChangeManager.create(logger)
        val taskRunner = TaskRunnerManager(
            logger, stateManager, juggServer,
            object : IHostTaskExecutor {
                override val isOnEdt = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager, "ide", "test", scope,
        )
        val deployFileManager = DeployFileManager(pathManager, taskRunner, logger).also { deployFileManagers += it }
        val fakeAndroidHome = tempFolder.newFolder("fake-android-sdk-switch").also { sdk ->
            val androidJar = File(sdk, "platforms/android-34/android.jar").apply { parentFile.mkdirs() }
            ZipOutputStream(FileOutputStream(androidJar)).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                zip.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            File(sdk, "build-tools/34.0.0/aapt2").apply { parentFile.mkdirs(); writeText("") }
        }
        val envSource = object : ICompileEnvironmentSource {
            override fun getAndroidHome(logger: com.intellij.openapi.diagnostic.Logger): File = fakeAndroidHome
            override fun buildCompileEnv(logger: com.intellij.openapi.diagnostic.Logger): List<String> = emptyList()
        }
        val compileContextManager = CompileContextManager(
            pathManager,
            GradleProjectModelSource(pathManager, logger),
            deployFileManager,
            historyManager,
            com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager(repo, pathManager.customCompilerDir, juggServer, logger),
            envSource,
            com.sickworm.intellij.jugg.compiler.ICompileContext.Scene.IDE,
            logger,
        )
        val localFetchManager = GradleProjectInfoLocalFetchManager(
            pathManager, compileContextManager, taskRunner, depChangeManager, historyManager, envSource, logger,
        )
        val gitDetector = GitFileChangesDetector(historyManager, deployFileManager, taskRunner, logger)
        val runningStatus = JuggRunningTaskStatusManager()

        var simulatingHostCompiling = true
        val bridge = object : ICompileCacheHostBridge {
            override val pathManager = pathManager
            override val deployHistoryManager: IDeployHistoryManager = historyManager
            override val deployFileManager: DeployFileManager = deployFileManager
            override fun isCompiling(): Boolean = simulatingHostCompiling
            override fun <T : Any> tryWithProjectWriteLocked(command: String, claimRuntimeOwner: Boolean, action: () -> T): T? = action()
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                historyManager.invalidateCache()
                val recover = historyManager.tryGetContextRecoverInfoFromDb(isOnInit = true) ?: return false
                compileContextManager.setCompileContext(recover.compileContextInfo, reloadProjectModel = true)
                deployFileManager.init(recover.compileContextInfo.apkInfos, recover.deployedFiles, null)
                fileChangesHandler.init(compileContextManager.compileContext)
                gitDetector.init(repo, compileContextManager.compileContext.modules)
                return true
            }
            override fun clearRuntimeStateAfterCacheRollback() {
                deployFileManager.init(emptyList(), emptyList(), null)
            }
        }
        val store = CompileCacheSnapshotStore(bridge, logger, snapshotsDir)
        val compilerHelper = JuggCompilerHelper(
            pathManager, juggServer, targetManager, stateManager, deployFileManager, historyManager,
            runningStatus, compileContextManager, fileChangesHandler, depChangeManager,
            localFetchManager, envSource, gitDetector, taskRunner, logger,
        )
        compilerHelper.cacheSnapshotStore = store
        compilerHelper.juggCompiler = mock(com.sickworm.intellij.jugg.compiler.JuggCompiler::class.java)
        assertTrue(bridge.reloadAfterCacheImport(emptySet()))

        class GradleFallbackStopped : RuntimeException()
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        val oldMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        try {
            // 1. RPC mode never prompts or backs up even when policy is "auto".
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_AUTO
            var rpcPrompted = false
            val rpcHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override val isRpcMode: Boolean = true
                override fun confirmBackupOnCompileCommandChange(info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    rpcPrompted = true
                    return com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
                }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) throw GradleFallbackStopped()
                }
            }
            var enteredGradle = false
            try {
                compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd2), rpcHandler)
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertFalse("RPC mode must never prompt", rpcPrompted)
            assertEquals(0, store.listSnapshots(false).data["count"])

            // 2. Build target changed does NOT prompt or back up.
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            var targetSwitchPrompted = false
            val targetSwitchHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun confirmBackupOnCompileCommandChange(info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    targetSwitchPrompted = true
                    return com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
                }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) throw GradleFallbackStopped()
                }
            }
            val androidTestOptions = createTestCompileOptions(repo, pathManager, cmd1).copy(buildTarget = BuildTarget.ANDROID_TEST)
            enteredGradle = false
            try {
                compilerHelper.compile(androidTestOptions, targetSwitchHandler)
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertFalse("Build target switch must not trigger backup prompt", targetSwitchPrompted)
            assertEquals(0, store.listSnapshots(false).data["count"])

            // 3. IDE "ask" mode prompts with cmd1 -> cmd2, backs up cmd1 via runWithCacheProgress (even while host.isCompiling() == true), then enters Gradle for cmd2.
            val prompts = mutableListOf<com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo>()
            val progressTitles = mutableListOf<String>()
            val askBackupHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun confirmBackupOnCompileCommandChange(info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    prompts += info
                    return com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
                }
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    progressTitles += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) throw GradleFallbackStopped()
                }
            }
            enteredGradle = false
            try {
                compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd2), askBackupHandler)
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertEquals(1, prompts.size)
            assertEquals(cmd1, prompts[0].currentCompileCommand)
            assertEquals(cmd2, prompts[0].nextCompileCommand)
            assertFalse(prompts[0].willEvictByCount)
            assertEquals(listOf("Backing up Jugg cache for main (debug)"), progressTitles)
            assertNotNull("cmd1 must be saved before Gradle overwrites baseline", store.findAutoRecoveryCandidate(BuildTarget.APP, cmd1))

            // Simulate cmd2 full Gradle compile completing.
            seedBaseline(repo, "apk-env2", compileCommand = cmd2)
            assertTrue(bridge.reloadAfterCacheImport(emptySet()))

            // 4. Switch back to cmd1 in "auto" mode -> backs up cmd2 without prompting, then auto-recovers cmd1 without Gradle!
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_AUTO
            prompts.clear()
            progressTitles.clear()
            val recoverCmd1 = compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd1), askBackupHandler)
            assertTrue("Switching back to cmd1 should succeed incrementally: $recoverCmd1", recoverCmd1.isSuccess)
            assertFalse(recoverCmd1.isGradleCompile)
            assertTrue("auto mode must not prompt", prompts.isEmpty())
            assertEquals(
                listOf("Backing up Jugg cache for main (debug)", "Restoring Jugg cache for main (debug)"),
                progressTitles,
            )
            assertEquals(cmd1, historyManager.getFullBuildInfo()?.compileCommand)
            assertNotNull("cmd2 must be backed up before restoring cmd1", store.findAutoRecoveryCandidate(BuildTarget.APP, cmd2))

            // 5. Immediately switch back to cmd2 with NO changes on cmd1 -> fast dedup skips BOTH prompt and backup!
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            prompts.clear()
            progressTitles.clear()
            val recoverCmd2 = compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd2), askBackupHandler)
            assertTrue("Switching back to cmd2 should succeed incrementally: $recoverCmd2", recoverCmd2.isSuccess)
            assertFalse(recoverCmd2.isGradleCompile)
            assertTrue("Fast dedup must skip prompt when active baseline matches existing snapshot", prompts.isEmpty())
            assertEquals("Fast dedup must skip backup and only show restore progress", listOf("Restoring Jugg cache for main (debug)"), progressTitles)
            assertEquals(cmd2, historyManager.getFullBuildInfo()?.compileCommand)

            // 6. Quota limit = 2, active is cmd3 (unsaved), oldest snapshot is cmd1, newer snapshot is cmd2.
            //    Switching from cmd3 -> cmd1 must warn about count limit (2/2), evict cmd2 (NOT incoming target cmd1!), and still auto-recover cmd1!
            JuggSettings.maxCacheSnapshotsPerProject = 2
            seedBaseline(repo, "apk-env3", compileCommand = cmd3)
            assertTrue(bridge.reloadAfterCacheImport(emptySet()))
            prompts.clear()
            progressTitles.clear()
            val recoverOldestCmd1 = compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd1), askBackupHandler)
            assertTrue("Target snapshot cmd1 must survive outgoing backup eviction and recover: $recoverOldestCmd1", recoverOldestCmd1.isSuccess)
            assertFalse(recoverOldestCmd1.isGradleCompile)
            assertEquals(1, prompts.size)
            assertTrue("Dialog prompt must report count limit reached", prompts[0].willEvictByCount)
            assertEquals(2, prompts[0].maxSnapshotsPerProject)
            assertTrue("Evicted snapshot must be cmd2, not incoming target cmd1", prompts[0].evictedSnapshotLabels.any { it.contains("assembleEnv2Debug") })
            assertEquals(cmd1, historyManager.getFullBuildInfo()?.compileCommand)
            assertNotNull("cmd3 should have been saved", store.findAutoRecoveryCandidate(BuildTarget.APP, cmd3))
            assertNull("cmd2 should have been evicted instead of cmd1", store.findAutoRecoveryCandidate(BuildTarget.APP, cmd2))

            // 7. Canceling during backup progress aborts compile cleanly without entering Gradle.
            seedBaseline(repo, "apk-env3-cancel", compileCommand = cmd3)
            assertTrue(bridge.reloadAfterCacheImport(emptySet()))
            var canceledFlag = false
            var enteredGradleOnCancel = false
            val cancelingHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override val isCanceled: Boolean get() = canceledFlag
                override fun cancel() { canceledFlag = true }
                override fun confirmBackupOnCompileCommandChange(info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo) =
                    com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    return action(object : com.sickworm.intellij.jugg.compiler.CacheProgressReporter {
                        override val isCanceled: Boolean = true
                    })
                }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) enteredGradleOnCancel = true
                }
            }
            val canceledRes = compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd2), cancelingHandler)
            assertFalse(canceledRes.isSuccess)
            assertTrue("User cancel during backup must cancel compile", canceledFlag)
            assertFalse("User cancel must not fall through to Gradle", enteredGradleOnCancel)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
            JuggSettings.maxCacheSnapshotsPerProject = oldMaxCount
            simulatingHostCompiling = false
        }
    }

    private fun createTestCompileOptions(
        projectDir: File,
        pathManager: JuggPathManager,
        compileCommand: String,
    ): JuggGradleCompileOptions {
        return JuggGradleCompileOptions(
            projectRootPath = projectDir.absolutePath,
            localClasspathStoragePath = pathManager.localClasspathStoragePathManager,
            initGradleFilePath = pathManager.initGradleFilePath.absolutePath,
            compileCommand = compileCommand,
            outputApkName = "app/build/outputs/apk/debug/*.apk",
            isRemoteCompile = false,
            isSyncAllProjects = false,
            remoteSshUser = "",
            remoteSshPassword = "",
            remoteSshIp = "",
            remoteSshPort = 22,
            localToRemoteIftConfigName = "",
            localToRemoteSyncPath = "",
            remoteSyncPath = "",
            remoteToLocalIftConfigName = "",
            remoteToLocalSyncPath = "",
            httpProxyIp = "",
            httpProxyPort = 0,
            syncMode = SyncMode.RSYNC_SIMPLE,
            environmentVariables = "",
            buildTarget = BuildTarget.APP,
        )
    }

    private fun initGitRepo(name: String): File {
        val dir = tempFolder.newFolder(name)
        File(dir, "settings.gradle").writeText("include ':app'\n")
        File(dir, "app/build.gradle").apply { parentFile.mkdirs(); writeText("// app\n") }
        File(dir, "app/src/main/java/com/demo/Main.kt").apply {
            parentFile.mkdirs()
            writeText("package com.demo\nclass Main\n")
        }
        runGit(dir, "init", "-b", "main")
        runGit(dir, "config", "user.email", "test@jugg.dev")
        runGit(dir, "config", "user.name", "Jugg Test")
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-q", "-m", "Initial commit")
        return dir
    }

    private fun seedBaseline(
        projectDir: File,
        apkPayload: String,
        compileCommand: String = "./gradlew :app:assembleDebug",
        buildTarget: BuildTarget = BuildTarget.APP,
    ) {
        val pm = JuggPathManager(projectDir)
        val classesDir = File(projectDir, "app/build/tmp/kotlin-classes/debug").apply { mkdirs() }
        File(classesDir, "Main.class").writeBytes(apkPayload.toByteArray())
        val apkFile = File(projectDir, "app/build/outputs/apk/debug/app-debug.apk").also { target ->
            target.parentFile.mkdirs()
            ZipOutputStream(FileOutputStream(target)).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(apkPayload.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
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
            buildPathInfo = ModuleBuildPathInfo(projectDir, File(projectDir, "app"), "debug", buildDirRelativePath = ""),
            applicationId = "com.demo",
        )
        ProjectInfoSerializer(pm.gradleProjectInfoFile, logger)
            .save(JuggProjectInfo(mapOf("app" to appModule), null))
        CompileContextDb(pm.juggRootDir, pm.compileContextDbDir, logger).saveCompileContext(
            FullBuildInfo(compileCommand, buildTarget, System.currentTimeMillis()),
            listOf(ApkInfo(listOf(ApkFileUnit("com.demo", "app", true, apkFile)), "com.demo")),
            mapOf("app" to appModule),
        )
        val gitManager = GitManager.createGitManagerAndTrySearchParent(projectDir) as GitManager
        val head = gitManager.getLastCommitHash()!!
        val branch = gitManager.getCurrentBranchName()
        File(pm.deployHistoryDbDir, "logs").deleteRecursively()
        File(pm.deployHistoryDbDir, "forced_recompile_paths.json").delete()
        DeployHistoryData(head, emptyMap(), 0, emptyMap(), gitBranch = branch)
            .save(File(pm.deployHistoryDbDir, "deploy_history.json"))
        pm.historyProjectDirFile.parentFile.mkdirs()
        pm.historyProjectDirFile.writeText(projectDir.path)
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

    @Test
    fun `cross-worktree auto-recovery on detached HEAD, restore by id, and strict target match`() {
        val mainRepo = initGitRepo("snap-xwt-main")
        val headCommit = (GitManager.createGitManagerAndTrySearchParent(mainRepo) as GitManager).getLastCommitHash()!!
        seedBaseline(mainRepo, "apk-main", compileCommand = "./gradlew :app:assembleDebug")
        val snapshotsDir = tempFolder.newFolder("xwt-snapshots")
        val mainStore = CompileCacheSnapshotStore(TestHostBridge(mainRepo), logger, snapshotsDir)
        val saved = mainStore.saveSnapshot(null)
        assertTrue("save main snapshot failed: $saved", saved.isSuccess)
        val savedId = saved.data["snapshotId"] as String

        val wtDir = File(tempFolder.root, "snap-xwt-child")
        runGit(mainRepo, "worktree", "add", "--detach", wtDir.absolutePath, headCommit)
        val wtHost = TestHostBridge(wtDir, compileTarget = BuildTarget.APP to "./gradlew :app:assembleDebug")
        val wtStore = CompileCacheSnapshotStore(wtHost, logger, snapshotsDir)

        // Detached worktree finds sibling snapshot via exact HEAD + buildTarget + compileCommand.
        val candidate = wtStore.findAutoRecoveryCandidate(BuildTarget.APP, "./gradlew :app:assembleDebug")
        assertNotNull("Expected sibling snapshot candidate on detached HEAD", candidate)
        assertEquals(savedId, candidate?.id)
        val autoRecovered = wtStore.tryAutoRecover(candidate!!) { true }
        assertTrue("Expected auto-recovery to succeed: $autoRecovered", autoRecovered.isRecovered)

        // Default restore must NOT silently fall back to mismatched buildTarget when currentCompileTarget is known.
        val wtAndroidTestHost = TestHostBridge(wtDir, compileTarget = BuildTarget.ANDROID_TEST to "./gradlew :app:assembleDebug")
        val wtAndroidTestStore = CompileCacheSnapshotStore(wtAndroidTestHost, logger, snapshotsDir)
        val mismatchedRestore = wtAndroidTestStore.restoreSnapshot(name = null, id = null)
        assertFalse("Default restore should not silently pick APP snapshot for ANDROID_TEST", mismatchedRestore.isSuccess)
        assertEquals("snapshotNotFound", mismatchedRestore.reason)

        // Explicit restore --id works across worktrees.
        val byIdRestore = wtAndroidTestStore.restoreSnapshot(name = null, id = savedId)
        assertTrue("Explicit restore --id should succeed: $byIdRestore", byIdRestore.isSuccess)
        assertEquals(savedId, byIdRestore.data["snapshotId"])
    }

    @Test
    fun `copyFrom falls back to source saved snapshot when active cache has incompatible added source`() {
        val mainRepo = initGitRepo("snap-fallback-main")
        val headCommit = (GitManager.createGitManagerAndTrySearchParent(mainRepo) as GitManager).getLastCommitHash()!!
        seedBaseline(mainRepo, "apk-clean")
        val snapshotsDir = tempFolder.newFolder("fallback-snapshots")
        val mainStore = CompileCacheSnapshotStore(TestHostBridge(mainRepo), logger, snapshotsDir)
        val saved = mainStore.saveSnapshot(null)
        assertTrue("save clean snapshot failed: $saved", saved.isSuccess)
        val cleanSnapId = saved.data["snapshotId"] as String

        // Add an untracked source file in main and record it in active deploy_history.json.
        val extraFile = File(mainRepo, "app/src/main/java/com/demo/MainOnly.kt").apply {
            parentFile.mkdirs()
            writeText("class MainOnly")
        }
        assertTrue(extraFile.isFile)
        val historyFile = File(JuggPathManager(mainRepo).deployHistoryDbDir, "deploy_history.json")
        DeployHistoryData(
            headCommit,
            emptyMap(),
            1,
            mapOf("app/src/main/java/com/demo/MainOnly.kt" to 123L),
        ).save(historyFile)
        DeployHistoryData.invalidateCache(historyFile)

        val wtDir = File(tempFolder.root, "snap-fallback-wt")
        runGit(mainRepo, "worktree", "add", "--detach", wtDir.absolutePath, headCommit)
        val wtStore = CompileCacheSnapshotStore(
            TestHostBridge(wtDir, compileTarget = BuildTarget.APP to "./gradlew :app:assembleDebug"),
            logger,
            snapshotsDir,
        )

        val copyResult = wtStore.copyFrom(mainRepo.path)
        assertTrue("Expected copyFrom to fall back to clean snapshot: $copyResult", copyResult.isSuccess)
        assertEquals("copied", copyResult.outcome)
        assertEquals(cleanSnapId, copyResult.data["sourceSnapshotId"])
        assertEquals("incompatible", copyResult.data["fallbackReason"])
    }

    @Test
    fun `MVCC save replaces slot while reader holds in-use lease and defers directory cleanup`() {
        val repo = initGitRepo("snap-mvcc-repo")
        val headCommit = (GitManager.createGitManagerAndTrySearchParent(repo) as GitManager).getLastCommitHash()!!
        val readerWt = File(tempFolder.root, "snap-mvcc-reader-wt")
        runGit(repo, "worktree", "add", "--detach", readerWt.absolutePath, headCommit)
        seedBaseline(repo, "apk-v1")
        val snapshotsDir = tempFolder.newFolder("mvcc-snapshots")
        val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)
        val save1 = store.saveSnapshot("shared-slot")
        assertTrue(save1.isSuccess)
        val snap1Id = save1.data["snapshotId"] as String

        val indexBefore = File(snapshotsDir, "index.json").readText(Charsets.UTF_8)
        assertTrue(indexBefore.contains(snap1Id))
        val snap1Dir = snapshotsDir.walkTopDown().first { it.isDirectory && it.name == snap1Id }

        seedBaseline(repo, "apk-v2")
        val readerEntered = java.util.concurrent.CountDownLatch(1)
        val releaseReader = java.util.concurrent.CountDownLatch(1)
        val blockingHost = object : ICompileCacheHostBridge by TestHostBridge(readerWt) {
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                readerEntered.countDown()
                assertTrue(releaseReader.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return true
            }
        }
        val readerStore = CompileCacheSnapshotStore(blockingHost, logger, snapshotsDir)
        var restoreRes: CacheOperationResult? = null
        val readerThread = Thread {
            restoreRes = readerStore.restoreSnapshot(name = "shared-slot")
        }.apply { start() }
        assertTrue(readerEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // While another worktree reader is mid-restore holding snap1's shared lease, saving v2 to the same slot
        // MUST succeed via MVCC publish (no snapshotBusy), keeping snap1Dir intact until the reader releases.
        val save2 = store.saveSnapshot("shared-slot")
        assertTrue("MVCC save should not fail with snapshotBusy while reader holds lease: $save2", save2.isSuccess)
        val snap2Id = save2.data["snapshotId"] as String
        assertTrue("Expected new immutable snapshot id", snap2Id != snap1Id)
        assertTrue("Old snapshot dir must remain intact while reader lease is held", snap1Dir.isDirectory)

        releaseReader.countDown()
        readerThread.join(5000)
        assertTrue("Concurrent reader restore must succeed: $restoreRes", restoreRes?.isSuccess == true)

        // Next save triggers pendingCleanup maintenance now that reader lease is released.
        seedBaseline(repo, "apk-v3")
        val save3 = store.saveSnapshot("shared-slot")
        assertTrue(save3.isSuccess)
        assertFalse("Old snapshot dir should be reaped once all reader leases release", snap1Dir.exists())
    }

    @Test
    fun `restore by id rejects unrelated repo, copyFrom falls back to target-matching snapshot and preserves targetConflict, and save updates headCommit on doc-only commit`() {
        val repoA = initGitRepo("snap-guard-repo-a")
        val repoOther = initGitRepo("snap-guard-repo-other")
        val snapshotsDir = tempFolder.newFolder("guard-snapshots")

        // 1. Save ANDROID_TEST snapshot on repoA, then overwrite active cache on repoA with APP.
        seedBaseline(repoA, "apk-test", compileCommand = "./gradlew :app:assembleDebug", buildTarget = BuildTarget.ANDROID_TEST)
        val storeA = CompileCacheSnapshotStore(TestHostBridge(repoA), logger, snapshotsDir)
        val saveTest = storeA.saveSnapshot("android-test-snap")
        assertTrue(saveTest.isSuccess)
        val testSnapId = saveTest.data["snapshotId"] as String

        // 2. Unrelated repo must NOT be able to restore repoA's snapshot by id.
        val storeOther = CompileCacheSnapshotStore(TestHostBridge(repoOther), logger, snapshotsDir)
        val crossRepoRestore = storeOther.restoreSnapshot(id = testSnapId)
        assertFalse("Unrelated repo must not restore another repo's snapshot by id", crossRepoRestore.isSuccess)
        assertEquals("snapshotNotFound", crossRepoRestore.reason)

        // 3. Target worktree wanting ANDROID_TEST copies from repoA (whose active cache is APP) -> falls back to ANDROID_TEST snapshot!
        seedBaseline(repoA, "apk-app", compileCommand = "./gradlew :app:assembleDebug", buildTarget = BuildTarget.APP)
        val headA = (GitManager.createGitManagerAndTrySearchParent(repoA) as GitManager).getLastCommitHash()!!
        val wtTest = File(tempFolder.root, "snap-guard-wt-test")
        runGit(repoA, "worktree", "add", "--detach", wtTest.absolutePath, headA)
        val wtStore = CompileCacheSnapshotStore(
            TestHostBridge(wtTest, compileTarget = BuildTarget.ANDROID_TEST to "./gradlew :app:assembleDebug"),
            logger,
            snapshotsDir,
        )
        val fallbackCopy = wtStore.copyFrom(repoA.path)
        assertTrue("Expected target mismatch on live cache to fall back to ANDROID_TEST snapshot: $fallbackCopy", fallbackCopy.isSuccess)
        assertEquals(testSnapId, fallbackCopy.data["sourceSnapshotId"])

        // 4. Target-side failure during source snapshot fallback must NOT be swallowed as sourceBusy/incompatible.
        val wtBusy = File(tempFolder.root, "snap-guard-wt-busy")
        runGit(repoA, "worktree", "add", "--detach", wtBusy.absolutePath, headA)
        val busyLock = FileExecutionLockManager(JuggPathManager(wtBusy), RuntimeIdentity("standalone", "test"), logger)
        val busyCopy = busyLock.withProjectLock("Hold target lock") {
            CompileCacheSnapshotStore(
                TestHostBridge(wtBusy, compileTarget = BuildTarget.ANDROID_TEST to "./gradlew :app:assembleDebug"),
                logger,
                snapshotsDir,
            ).copyFrom(repoA.path)
        }
        assertFalse(busyCopy.isSuccess)
        assertEquals("targetBusy", busyCopy.reason)

        // 5. Doc-only new commit keeps identical cache contentFingerprint, so saveSnapshot must still advance headCommit.
        val saveBeforeDoc = storeA.saveSnapshot(null)
        assertTrue(saveBeforeDoc.isSuccess)
        File(repoA, "README.md").writeText("doc update\n")
        runGit(repoA, "add", "README.md")
        runGit(repoA, "commit", "-q", "-m", "Doc-only commit")
        val newHead = (GitManager.createGitManagerAndTrySearchParent(repoA) as GitManager).getLastCommitHash()!!
        assertTrue(newHead != headA)
        val saveAfterDoc = storeA.saveSnapshot(null)
        assertTrue(saveAfterDoc.isSuccess)
        val wtNewHead = File(tempFolder.root, "snap-guard-wt-newhead")
        runGit(repoA, "worktree", "add", "--detach", wtNewHead.absolutePath, newHead)
        val newHeadCandidate = CompileCacheSnapshotStore(TestHostBridge(wtNewHead), logger, snapshotsDir)
            .findAutoRecoveryCandidate(BuildTarget.APP, "./gradlew :app:assembleDebug")
        assertNotNull("Detached worktree on doc-only commit must find snapshot with updated headCommit", newHeadCandidate)
        assertEquals(newHead, newHeadCandidate?.headCommit)

        // 6. tryAutoRecover refuses recovery if target HEAD changed after candidate lookup.
        File(wtNewHead, "NOTE.md").writeText("diverged\n")
        runGit(wtNewHead, "add", "NOTE.md")
        runGit(wtNewHead, "commit", "-q", "-m", "Move detached HEAD")
        val staleRecovery = CompileCacheSnapshotStore(TestHostBridge(wtNewHead), logger, snapshotsDir)
            .tryAutoRecover(newHeadCandidate!!) { true }
        assertFalse("tryAutoRecover must reject candidate after HEAD moved concurrently", staleRecovery.isRecovered)
    }

    @Test
    fun `JuggCompilerHelper auto-recovers once when last Gradle full compile failed`() {
        val repo = initGitRepo("snap-failed-full-recover")
        val pathManager = JuggPathManager(repo)
        val snapshotsDir = tempFolder.newFolder("failed-full-snapshots")
        val cmd = "./gradlew :app:assembleDebug"
        seedBaseline(repo, "apk-clean", compileCommand = cmd)

        val fileChangesHandler = FileChangesHandler(repo, pathManager.juggRootDir, logger)
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val juggServer = mock(JuggServer::class.java)
        val stateManager = mock(IDeployStateManager::class.java)
        val targetManager = mock(IDeployTargetManager::class.java)
        val depChangeManager = IDependencyChangeManager.create(logger)
        val taskRunner = TaskRunnerManager(
            logger, stateManager, juggServer,
            object : IHostTaskExecutor {
                override val isOnEdt = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager, "standalone", "test", scope,
        )
        val deployFileManager = DeployFileManager(pathManager, taskRunner, logger).also { deployFileManagers += it }
        val fakeAndroidHome = tempFolder.newFolder("fake-android-sdk-failed-recover").also { sdk ->
            val androidJar = File(sdk, "platforms/android-34/android.jar").apply { parentFile.mkdirs() }
            ZipOutputStream(FileOutputStream(androidJar)).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                zip.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            File(sdk, "build-tools/34.0.0/aapt2").apply { parentFile.mkdirs(); writeText("") }
        }
        val envSource = object : ICompileEnvironmentSource {
            override fun getAndroidHome(logger: com.intellij.openapi.diagnostic.Logger): File = fakeAndroidHome
            override fun buildCompileEnv(logger: com.intellij.openapi.diagnostic.Logger): List<String> = emptyList()
        }
        val compileContextManager = CompileContextManager(
            pathManager,
            GradleProjectModelSource(pathManager, logger),
            deployFileManager,
            historyManager,
            com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager(repo, pathManager.customCompilerDir, juggServer, logger),
            envSource,
            com.sickworm.intellij.jugg.compiler.ICompileContext.Scene.IDE,
            logger,
        )
        val localFetchManager = GradleProjectInfoLocalFetchManager(
            pathManager, compileContextManager, taskRunner, depChangeManager, historyManager, envSource, logger,
        )
        val gitDetector = GitFileChangesDetector(historyManager, deployFileManager, taskRunner, logger)
        val runningStatus = JuggRunningTaskStatusManager()

        val bridge = object : ICompileCacheHostBridge {
            override val pathManager = pathManager
            override val deployHistoryManager: IDeployHistoryManager = historyManager
            override val deployFileManager: DeployFileManager = deployFileManager
            override fun isCompiling() = false
            override fun <T : Any> tryWithProjectWriteLocked(command: String, claimRuntimeOwner: Boolean, action: () -> T): T? =
                action()
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                historyManager.invalidateCache()
                val recover = historyManager.tryGetContextRecoverInfoFromDb(isOnInit = true) ?: return false
                compileContextManager.setCompileContext(recover.compileContextInfo, reloadProjectModel = true)
                deployFileManager.init(recover.compileContextInfo.apkInfos, recover.deployedFiles, null)
                fileChangesHandler.init(compileContextManager.compileContext)
                gitDetector.init(repo, compileContextManager.compileContext.modules)
                return true
            }
            override fun clearRuntimeStateAfterCacheRollback() {
                deployFileManager.init(emptyList(), emptyList(), null)
            }
        }
        val store = CompileCacheSnapshotStore(bridge, logger, snapshotsDir)
        assertTrue(bridge.reloadAfterCacheImport(emptySet()))
        assertTrue(store.saveSnapshot(null).isSuccess)

        // Simulate a failed Gradle full build leaving last_full_compile_failed_flag behind.
        File(pathManager.compileContextDbDir, "last_full_compile_failed_flag").writeText("failed")
        assertTrue(historyManager.isLastFullCompileFailed)
        `when`(stateManager.updateDeployState()).thenAnswer {
            if (historyManager.isLastFullCompileFailed) {
                com.sickworm.intellij.jugg.deploy.JuggDeployState(
                    com.sickworm.intellij.jugg.deploy.JuggDeployState.State.READY_FULL_COMPILE,
                    "Last Gradle full compile failed",
                    com.sickworm.intellij.jugg.deploy.run.IdeDeployState.ok,
                )
            } else {
                com.sickworm.intellij.jugg.deploy.JuggDeployState.READY
            }
        }

        val compilerHelper = JuggCompilerHelper(
            pathManager, juggServer, targetManager, stateManager, deployFileManager, historyManager,
            runningStatus, compileContextManager, fileChangesHandler, depChangeManager,
            localFetchManager, envSource, gitDetector, taskRunner, logger,
        )
        compilerHelper.cacheSnapshotStore = store
        compilerHelper.juggCompiler = mock(com.sickworm.intellij.jugg.compiler.JuggCompiler::class.java)

        val result = compilerHelper.compile(createTestCompileOptions(repo, pathManager, cmd), CompileUiHandler.DEFAULT)
        assertTrue("Expected auto-recovery to clear failed full-build state and skip Gradle: $result", result.isSuccess)
        assertFalse("Must not fall back to Gradle after snapshot auto-recovery", result.isGradleCompile)
        assertFalse("last_full_compile_failed_flag must be cleared", historyManager.isLastFullCompileFailed)
    }

    private class BranchSwitchTestFixture(
        val repo: File,
        val pathManager: JuggPathManager,
        val snapshotsDir: File,
        val fileChangesHandler: FileChangesHandler,
        val stateManager: IDeployStateManager,
        val deployFileManager: DeployFileManager,
        val historyManager: DeployHistoryManager,
        val compileContextManager: CompileContextManager,
        val depChangeManager: IDependencyChangeManager,
        val store: CompileCacheSnapshotStore,
        val compilerHelper: JuggCompilerHelper,
        private val setHostCompilingAction: (Boolean) -> Unit,
        private val reloadAction: () -> Boolean,
        private val resetBuildStateAction: () -> Unit,
    ) {
        fun setHostCompiling(value: Boolean) = setHostCompilingAction(value)
        fun reload(): Boolean = reloadAction()
        fun resetBuildState() = resetBuildStateAction()
    }

    private fun createBranchSwitchFixture(name: String, cmd: String): BranchSwitchTestFixture {
        val repo = initGitRepo(name).canonicalFile
        val pathManager = JuggPathManager(repo)
        val snapshotsDir = tempFolder.newFolder("$name-snapshots")
        seedBaseline(repo, "apk-initial", compileCommand = cmd)

        val fileChangesHandler = FileChangesHandler(repo, pathManager.juggRootDir, logger)
        val historyManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val juggServer = mock(JuggServer::class.java)
        val stateManager = mock(IDeployStateManager::class.java)
        `when`(stateManager.isInitializingIncrementalCompile).thenReturn(false)
        `when`(stateManager.hasPendingFileProcessing()).thenReturn(false)
        var buildFileChanged = false
        var whatBuildFileChanged = ""
        `when`(stateManager.isBuildFileChanged).thenAnswer { buildFileChanged }
        `when`(stateManager.whatBuildFileChanged).thenAnswer { whatBuildFileChanged }
        org.mockito.Mockito.doAnswer { inv -> buildFileChanged = inv.getArgument(0); null }.`when`(stateManager).isBuildFileChanged = org.mockito.ArgumentMatchers.anyBoolean()
        org.mockito.Mockito.doAnswer { inv -> whatBuildFileChanged = inv.getArgument(0); null }.`when`(stateManager).whatBuildFileChanged = org.mockito.ArgumentMatchers.anyString()
        `when`(stateManager.updateDeployState()).thenAnswer {
            if (buildFileChanged) {
                com.sickworm.intellij.jugg.deploy.JuggDeployState(
                    com.sickworm.intellij.jugg.deploy.JuggDeployState.State.READY_FULL_COMPILE,
                    "$whatBuildFileChanged changed",
                    com.sickworm.intellij.jugg.deploy.run.IdeDeployState.ok,
                )
            } else {
                com.sickworm.intellij.jugg.deploy.JuggDeployState.READY
            }
        }
        val targetManager = mock(IDeployTargetManager::class.java)
        val depChangeManager = IDependencyChangeManager.create(logger)
        val taskRunner = TaskRunnerManager(
            logger, stateManager, juggServer,
            object : IHostTaskExecutor {
                override val isOnEdt = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager, "standalone", "test", scope,
        )
        val deployFileManager = DeployFileManager(pathManager, taskRunner, logger).also { deployFileManagers += it }
        val fakeAndroidHome = tempFolder.newFolder("fake-android-sdk-$name").also { sdk ->
            val androidJar = File(sdk, "platforms/android-34/android.jar").apply { parentFile.mkdirs() }
            ZipOutputStream(FileOutputStream(androidJar)).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                zip.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            File(sdk, "build-tools/34.0.0/aapt2").apply { parentFile.mkdirs(); writeText("") }
        }
        val envSource = object : ICompileEnvironmentSource {
            override fun getAndroidHome(logger: com.intellij.openapi.diagnostic.Logger): File = fakeAndroidHome
            override fun buildCompileEnv(logger: com.intellij.openapi.diagnostic.Logger): List<String> = emptyList()
        }
        val compileContextManager = CompileContextManager(
            pathManager,
            GradleProjectModelSource(pathManager, logger),
            deployFileManager,
            historyManager,
            com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager(repo, pathManager.customCompilerDir, juggServer, logger),
            envSource,
            com.sickworm.intellij.jugg.compiler.ICompileContext.Scene.IDE,
            logger,
        )
        val localFetchManager = GradleProjectInfoLocalFetchManager(
            pathManager, compileContextManager, taskRunner, depChangeManager, historyManager, envSource, logger,
        )
        val gitDetector = GitFileChangesDetector(historyManager, deployFileManager, taskRunner, logger)
        val fileChangeManager = com.sickworm.intellij.jugg.project.change.FileChangeManager(
            fileChangesHandler, deployFileManager, depChangeManager, gitDetector, stateManager, taskRunner, logger,
        )
        gitDetector.startListen(object : com.sickworm.intellij.jugg.project.change.FileChangesListener {
            override fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>) {
                fileChangeManager.processFileChanges(
                    changedFiles,
                    deletedFiles,
                    com.sickworm.intellij.jugg.project.change.FileChangeSource.GIT,
                )
            }
        })
        val runningStatus = JuggRunningTaskStatusManager()

        var hostCompilingFlag = true
        val bridge = object : ICompileCacheHostBridge {
            override val pathManager = pathManager
            override val deployHistoryManager: IDeployHistoryManager = historyManager
            override val deployFileManager: DeployFileManager = deployFileManager
            override fun isCompiling() = hostCompilingFlag
            override fun <T : Any> tryWithProjectWriteLocked(command: String, claimRuntimeOwner: Boolean, action: () -> T): T? = action()
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                historyManager.invalidateCache()
                val recover = historyManager.tryGetContextRecoverInfoFromDb(isOnInit = true) ?: return false
                compileContextManager.setCompileContext(recover.compileContextInfo, reloadProjectModel = true)
                deployFileManager.init(recover.compileContextInfo.apkInfos, recover.deployedFiles, null)
                fileChangesHandler.init(compileContextManager.compileContext)
                depChangeManager.init(repo, compileContextManager.compileContext)
                buildFileChanged = false
                whatBuildFileChanged = ""
                gitDetector.init(repo, compileContextManager.compileContext.modules)
                return true
            }
            override fun clearRuntimeStateAfterCacheRollback() {
                deployFileManager.init(emptyList(), emptyList(), null)
            }
            override fun customBuildFileRules(): List<String> = fileChangesHandler.getCustomBuildFileRules()
            override fun doNotIgnoreModulePaths(): List<String> = fileChangesHandler.getDoNotIgnoreModulePaths()
        }
        val store = CompileCacheSnapshotStore(bridge, logger, snapshotsDir)
        val compilerHelper = JuggCompilerHelper(
            pathManager, juggServer, targetManager, stateManager, deployFileManager, historyManager,
            runningStatus, compileContextManager, fileChangesHandler, depChangeManager,
            localFetchManager, envSource, gitDetector, taskRunner, logger,
        )
        compilerHelper.cacheSnapshotStore = store
        compilerHelper.juggCompiler = mock(com.sickworm.intellij.jugg.compiler.JuggCompiler::class.java)
        assertTrue(bridge.reloadAfterCacheImport(emptySet()))

        return BranchSwitchTestFixture(
            repo = repo,
            pathManager = pathManager,
            snapshotsDir = snapshotsDir,
            fileChangesHandler = fileChangesHandler,
            stateManager = stateManager,
            deployFileManager = deployFileManager,
            historyManager = historyManager,
            compileContextManager = compileContextManager,
            depChangeManager = depChangeManager,
            store = store,
            compilerHelper = compilerHelper,
            setHostCompilingAction = { hostCompilingFlag = it },
            reloadAction = { bridge.reloadAfterCacheImport(emptySet()) },
            resetBuildStateAction = {
                depChangeManager.onEndBuilding(isSuccess = false, isCancelled = true)
                depChangeManager.init(repo, compileContextManager.compileContext)
                buildFileChanged = false
                whatBuildFileChanged = ""
            },
        )
    }

    @Test
    fun `branch switch prompts before fallback, skips same-branch pull and build-target switch, and isolates snapshot slots`() {
        val cmd = "./gradlew :app:assembleDebug"
        val fixture = createBranchSwitchFixture("snap-branch-fallback", cmd)
        val repo = fixture.repo
        val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager

        runGit(repo, "checkout", "-q", "-b", "feature1")
        File(repo, "app/build.gradle").writeText("// feature1 build change\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "feature1 build change")

        runGit(repo, "checkout", "-q", "main")
        seedBaseline(repo, "apk-main-v1", compileCommand = cmd)
        assertTrue(fixture.reload())

        class GradleFallbackStopped : RuntimeException()
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        val oldMaxFilePoints = JuggSettings.maxCompileSourceFilePoints
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            val prompts = mutableListOf<com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo>()
            val progressTitles = mutableListOf<String>()
            val dialogOrder = mutableListOf<String>()
            var buildChoice = com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.FALLBACK
            var tooManyChoice = com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult.FALLBACK
            var backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
            var rpcMode = false
            var fallbackBalloonCount = 0
            var canceledFlag = false

            fun makeHandler(): CompileUiHandler {
                canceledFlag = false
                return object : CompileUiHandler by CompileUiHandler.DEFAULT {
                    override val isRpcMode: Boolean get() = rpcMode
                    override val isCanceled: Boolean get() = canceledFlag
                    override fun cancel() { canceledFlag = true }
                    override fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>): com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult {
                        dialogOrder += "buildChanges"
                        return buildChoice
                    }
                    override fun confirmTooManyChanges(info: com.sickworm.intellij.jugg.compiler.TooManyChangesInfo): com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult {
                        dialogOrder += "tooManyChanges"
                        return tooManyChoice
                    }
                    override fun confirmBackupOnCompileCommandChange(
                        info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo,
                    ): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                        dialogOrder += "backup"
                        prompts += info
                        return backupChoice
                    }
                    override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                        progressTitles += title
                        return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                    }
                    override fun notifyFallbackByBalloon(reason: String) { fallbackBalloonCount++ }
                    override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                        if (isGradleCompile) throw GradleFallbackStopped()
                    }
                }
            }

            // 1. Same-branch BuildTarget switch with a DIFFERENT compile command must NOT prompt or back up.
            val androidTestDiffCmd = createTestCompileOptions(repo, fixture.pathManager, "./gradlew :app:assembleDebugAndroidTest")
                .copy(buildTarget = BuildTarget.ANDROID_TEST)
            var enteredGradle = false
            try {
                fixture.compilerHelper.compile(androidTestDiffCmd, makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue("Same-branch BuildTarget switch should fall back to Gradle", enteredGradle)
            assertTrue("Same-branch BuildTarget switch with different command must not prompt", prompts.isEmpty())
            assertEquals(0, fixture.store.listSnapshots(false).data["count"])

            // 2. Same-branch pull/commit causing build.gradle fallback must NOT prompt or back up.
            File(repo, "app/build.gradle").writeText("// main pull build change\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "main pull")
            val mainPullCommit = git.getLastCommitHash()!!
            dialogOrder.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue("Same-branch pull build.gradle change should fall back to Gradle", enteredGradle)
            assertTrue("Same-branch pull must NOT trigger branch-switch backup prompt", prompts.isEmpty())
            assertEquals(listOf("buildChanges"), dialogOrder)
            assertEquals(0, fixture.store.listSnapshots(false).data["count"])

            seedBaseline(repo, "apk-main-v2", compileCommand = cmd)
            assertTrue(fixture.reload())

            // 3. Switch main -> feature1 (no feature1 snapshot yet): backup dialog MUST precede Build file changes;
            //    canceling backup stops immediately BEFORE Build file changes, fallback balloon, and Gradle.
            runGit(repo, "checkout", "-q", "feature1")
            buildChoice = com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.FALLBACK
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.CANCEL
            fallbackBalloonCount = 0
            prompts.clear()
            dialogOrder.clear()
            enteredGradle = false
            val cancelBackupRes = try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
                null
            }
            assertNotNull(cancelBackupRes)
            assertFalse(cancelBackupRes!!.isSuccess)
            assertFalse("Canceling backup dialog must not enter Gradle", enteredGradle)
            assertEquals(0, fallbackBalloonCount)
            assertTrue(canceledFlag)
            assertEquals("Backup dialog must precede and short-circuit Build file changes on Cancel", listOf("backup"), dialogOrder)
            assertEquals(1, prompts.size)
            assertTrue(prompts[0].isBranchChanged)
            assertFalse(prompts[0].isCompileCommandChanged)
            assertFalse(prompts[0].hasIncomingRecoveryCandidate)
            assertEquals("main", prompts[0].currentBranch)
            assertEquals("feature1", prompts[0].nextBranch)

            // 4. Skip backup then CANCEL Build file changes -> backup runs first, then Build file changes aborts cleanly without re-prompting.
            fixture.resetBuildState()
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.SKIP
            buildChoice = com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.CANCEL
            prompts.clear()
            dialogOrder.clear()
            enteredGradle = false
            val cancelBuildRes = try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
                null
            }
            assertNotNull(cancelBuildRes)
            assertFalse(cancelBuildRes!!.isSuccess)
            assertFalse("Canceling Build file changes must not enter Gradle", enteredGradle)
            assertTrue(canceledFlag)
            assertEquals(listOf("backup", "buildChanges"), dialogOrder)
            assertEquals(1, prompts.size)
            assertEquals(0, fixture.store.listSnapshots(false).data["count"])

            // 5. RPC mode never prompts or backs up on branch switch.
            fixture.resetBuildState()
            rpcMode = true
            buildChoice = com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.FALLBACK
            prompts.clear()
            dialogOrder.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertTrue("RPC mode must never prompt on branch switch", prompts.isEmpty())
            assertEquals(listOf("buildChanges"), dialogOrder)
            assertEquals(0, fixture.store.listSnapshots(false).data["count"])
            rpcMode = false

            // 6. Confirm backup then fallback in Build file changes -> prompts backup ONCE before Build file changes,
            //    saves main under main's slot with main's commit (never falsely matches feature1!), and does NOT re-prompt before Gradle.
            fixture.resetBuildState()
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
            buildChoice = com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.FALLBACK
            prompts.clear()
            progressTitles.clear()
            dialogOrder.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertEquals(listOf("backup", "buildChanges"), dialogOrder)
            assertEquals(1, prompts.size)
            assertEquals(listOf("Backing up Jugg cache for main (debug)"), progressTitles)
            assertNull(
                "Main's backed-up snapshot must NOT falsely match feature1 by headCommit or branch",
                fixture.store.findAutoRecoveryCandidate(BuildTarget.APP, cmd),
            )
            @Suppress("UNCHECKED_CAST")
            val listed = fixture.store.listSnapshots(false).data["snapshots"] as List<Map<String, Any?>>
            assertEquals(1, listed.size)
            assertEquals("main", listed[0]["branch"])
            assertEquals(mainPullCommit, listed[0]["headCommit"])

            // 7. TooManyChanges on branch switch (no target snapshot yet): backup dialog MUST also precede TooManyChanges.
            runGit(repo, "checkout", "-q", "main")
            runGit(repo, "checkout", "-q", "-b", "feature2")
            File(repo, "app/src/main/java/com/demo/Feature2.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Feature2\n")
            }
            runGit(repo, "add", "app/src/main/java/com/demo/Feature2.kt")
            runGit(repo, "commit", "-q", "-m", "feature2 kotlin change")

            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-v3", compileCommand = cmd)
            assertTrue(fixture.reload())
            JuggSettings.maxCompileSourceFilePoints = 1

            // 7a. Cancel backup on TooManyChanges -> stops BEFORE confirmTooManyChanges and Gradle.
            runGit(repo, "checkout", "-q", "feature2")
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.CANCEL
            tooManyChoice = com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult.FALLBACK
            fallbackBalloonCount = 0
            prompts.clear()
            dialogOrder.clear()
            enteredGradle = false
            val cancelTooManyBackupRes = try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
                null
            }
            assertNotNull(cancelTooManyBackupRes)
            assertFalse(cancelTooManyBackupRes!!.isSuccess)
            assertFalse("Canceling backup before TooManyChanges must not enter Gradle", enteredGradle)
            assertEquals(0, fallbackBalloonCount)
            assertTrue(canceledFlag)
            assertEquals("Backup dialog must precede and short-circuit TooManyChanges on Cancel", listOf("backup"), dialogOrder)
            assertEquals(1, prompts.size)
            assertEquals("main", prompts[0].currentBranch)
            assertEquals("feature2", prompts[0].nextBranch)

            // 7b. Confirm backup then FALLBACK in TooManyChanges -> prompts backup ONCE before TooManyChanges, then enters Gradle.
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
            tooManyChoice = com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult.FALLBACK
            prompts.clear()
            progressTitles.clear()
            dialogOrder.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertEquals(listOf("backup", "tooManyChanges"), dialogOrder)
            assertEquals(1, prompts.size)
            assertEquals(listOf("Backing up Jugg cache for main (debug)"), progressTitles)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
            JuggSettings.maxCompileSourceFilePoints = oldMaxFilePoints
        }
    }

    @Test
    fun `branch ping-pong protects incoming target under quota eviction, same-slot conflict, and fast dedup`() {
        val cmd = "./gradlew :app:assembleDebug"
        val fixture = createBranchSwitchFixture("snap-branch-pingpong", cmd)
        val repo = fixture.repo
        val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager
        val mainCommitA = git.getLastCommitHash()!!

        // Create branch "other" and branch "feature1" with distinct build.gradle files.
        runGit(repo, "checkout", "-q", "-b", "other")
        File(repo, "app/build.gradle").writeText("// other build\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "other build")

        runGit(repo, "checkout", "-q", "-b", "feature1", "main")
        File(repo, "app/build.gradle").writeText("// feature1 build\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "feature1 build")

        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        val oldMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            JuggSettings.maxCacheSnapshotsPerProject = 2

            // Save oldest snapshot = main@A, newer snapshot = other.
            fixture.setHostCompiling(false)
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-a", compileCommand = cmd)
            assertTrue(fixture.reload())
            val saveMain = fixture.store.saveSnapshot(null)
            assertTrue("save main failed: $saveMain", saveMain.isSuccess)
            val mainSnapId = saveMain.data["snapshotId"] as String

            Thread.sleep(20)
            runGit(repo, "checkout", "-q", "other")
            seedBaseline(repo, "apk-other", compileCommand = cmd)
            assertTrue(fixture.reload())
            assertTrue(fixture.store.saveSnapshot(null).isSuccess)
            fixture.setHostCompiling(true)

            // Active baseline is now unsaved feature1. Returning to main under quota=2 MUST evict "other", NOT incoming "main"!
            runGit(repo, "checkout", "-q", "feature1")
            seedBaseline(repo, "apk-feature1", compileCommand = cmd)
            assertTrue(fixture.reload())

            val prompts = mutableListOf<com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo>()
            val progressTitles = mutableListOf<String>()
            val handler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun confirmBackupOnCompileCommandChange(
                    info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo,
                ): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    prompts += info
                    return com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
                }
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    progressTitles += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
            }

            runGit(repo, "checkout", "-q", "main")
            val returnMain = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Returning to main must auto-recover despite quota=2: $returnMain", returnMain.isSuccess)
            assertFalse(returnMain.isGradleCompile)
            assertEquals(1, prompts.size)
            assertTrue("Returning to main with a saved snapshot must flag hasIncomingRecoveryCandidate", prompts[0].hasIncomingRecoveryCandidate)
            assertTrue("Quota pressure (2/2) must trigger eviction warning", prompts[0].willEvictByCount)
            assertTrue("Evicted snapshot must be 'other', not incoming 'main'", prompts[0].evictedSnapshotLabels.any { it.contains("other") })
            assertEquals(
                listOf("Backing up Jugg cache for feature1 (debug)", "Restoring Jugg cache for main (debug)"),
                progressTitles,
            )
            assertEquals("main", DeployHistoryData.load(File(fixture.pathManager.deployHistoryDbDir, "deploy_history.json"), isUseCache = false)?.gitBranch)

            // Immediately switch back to feature1 -> fast dedup skips prompt & backup for unchanged main!
            runGit(repo, "checkout", "-q", "feature1")
            prompts.clear()
            progressTitles.clear()
            val returnFeature = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Returning to feature1 must auto-recover: $returnFeature", returnFeature.isSuccess)
            assertFalse(returnFeature.isGradleCompile)
            assertTrue("Fast dedup must skip prompt for unchanged main", prompts.isEmpty())
            assertEquals(listOf("Restoring Jugg cache for feature1 (debug)"), progressTitles)

            // Same-slot conflict protection: advance main to commit B (rebuilt, unsaved) while mainSnapId (commit A)
            // still occupies main's slot. Checking out detached commit A must preserve mainSnapId and auto-recover it!
            runGit(repo, "checkout", "-q", "main")
            File(repo, "app/build.gradle").writeText("// main commit B build\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "main commit B")
            seedBaseline(repo, "apk-main-b", compileCommand = cmd)
            assertTrue(fixture.reload())

            runGit(repo, "checkout", "-q", "--detach", mainCommitA)
            prompts.clear()
            progressTitles.clear()
            val recoverSameSlot = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Detached commit A must auto-recover mainSnapId without replacing it: $recoverSameSlot", recoverSameSlot.isSuccess)
            assertFalse(recoverSameSlot.isGradleCompile)
            assertTrue("Same-slot protected candidate must skip outgoing backup prompt", prompts.isEmpty())
            assertEquals(listOf("Restoring Jugg cache for main (debug)"), progressTitles)
            assertEquals(mainSnapId, fixture.store.findAutoRecoveryCandidate(BuildTarget.APP, cmd)?.id)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
            JuggSettings.maxCacheSnapshotsPerProject = oldMaxCount
        }
    }

    @Test
    fun `branch switch backup handles detached HEAD, combined command switch, dialog-time external clean, and worktree copy`() {
        val cmd = "./gradlew :app:assembleDebug"
        val cmdOther = "./gradlew :app:assembleRelease"
        val fixture = createBranchSwitchFixture("snap-branch-edges", cmd)
        val repo = fixture.repo
        val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager
        val mainBaseCommit = git.getLastCommitHash()!!

        runGit(repo, "checkout", "-q", "-b", "feature1")
        File(repo, "app/build.gradle").writeText("// feature1 build\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "feature1 build")
        val feature1Commit = git.getLastCommitHash()!!

        class GradleFallbackStopped : RuntimeException()
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            val prompts = mutableListOf<com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo>()
            var onConfirmHook: (() -> Unit)? = null
            var backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.SKIP
            val balloons = mutableListOf<String>()

            fun makeHandler(): CompileUiHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>) =
                    com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.FALLBACK
                override fun confirmBackupOnCompileCommandChange(
                    info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo,
                ): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    prompts += info
                    onConfirmHook?.invoke()
                    return backupChoice
                }
                override fun notifyByBalloon(text: String) { balloons += text }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) throw GradleFallbackStopped()
                }
            }

            // 1. Combined branch + compile command change prompts ONCE with both flags set.
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-combined", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "feature1")
            prompts.clear()
            var enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmdOther), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertEquals("Combined branch + command switch must prompt only once", 1, prompts.size)
            assertTrue(prompts[0].isBranchChanged)
            assertTrue(prompts[0].isCompileCommandChanged)
            assertEquals("main", prompts[0].currentBranch)
            assertEquals("feature1", prompts[0].nextBranch)
            assertEquals(cmd, prompts[0].currentCompileCommand)
            assertEquals(cmdOther, prompts[0].nextCompileCommand)

            // 2. Named branch -> detached HEAD prompts with nextBranch = null.
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-detach", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "--detach", feature1Commit)
            prompts.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertEquals(1, prompts.size)
            assertTrue(prompts[0].isBranchChanged)
            assertEquals("main", prompts[0].currentBranch)
            assertNull(prompts[0].nextBranch)

            // 3. Baseline built on detached HEAD (gitBranch == null) must NOT prompt when switching to named branch.
            seedBaseline(repo, "apk-detached-base", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "main")
            prompts.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertTrue("Detached baseline must not prompt branch-switch backup", prompts.isEmpty())

            // 4. External gradle clean BEFORE assessment skips backup prompt.
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-preclean", compileCommand = cmd)
            assertTrue(fixture.reload())
            File(repo, "app/build/tmp").deleteRecursively()
            runGit(repo, "checkout", "-q", "feature1")
            prompts.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue(enteredGradle)
            assertTrue("Externally cleaned baseline must skip backup prompt", prompts.isEmpty())

            // 5. External gradle clean WHILE dialog is open must abort export cleanly without publishing empty snapshot.
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-midclean", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "feature1")
            prompts.clear()
            balloons.clear()
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
            onConfirmHook = { File(repo, "app/build/tmp").deleteRecursively() }
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            } finally {
                onConfirmHook = null
            }
            assertTrue("Gradle fallback should still proceed after mid-dialog clean", enteredGradle)
            assertEquals(1, prompts.size)
            assertEquals("Must NOT publish a broken snapshot after dialog-time external clean", 0, fixture.store.listSnapshots(false).data["count"])
            assertTrue("Expected cache backup skipped warning balloon", balloons.any { it.contains("Cache backup skipped") })

            // 6. Cross-worktree copyFrom records target worktree's own branch in target deploy_history.json.
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-copy", compileCommand = cmd)
            val wtDir = File(tempFolder.root, "wt-branch-copy-edges").canonicalFile
            runGit(repo, "worktree", "add", "-b", "feature-wt", wtDir.absolutePath, mainBaseCommit)
            val wtHost = TestHostBridge(wtDir, compileTarget = BuildTarget.APP to cmd)
            val wtStore = CompileCacheSnapshotStore(wtHost, logger, fixture.snapshotsDir)
            val copyRes = wtStore.copyFrom(repo.absolutePath)
            assertTrue("copyFrom failed: $copyRes", copyRes.isSuccess)
            val wtHistory = DeployHistoryData.load(File(wtHost.pathManager.deployHistoryDbDir, "deploy_history.json"), isUseCache = false)
            assertEquals("feature-wt", wtHistory?.gitBranch)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `ask mode skips re-prompt after incremental source deploys on same full baseline, prompts on build-file or new full build, and auto mode still updates`() {
        val cmd = "./gradlew :app:assembleDebug"
        val fixture = createBranchSwitchFixture("snap-baseline-dedup", cmd)
        val repo = fixture.repo

        runGit(repo, "checkout", "-q", "-b", "feature1")
        File(repo, "app/build.gradle").writeText("// feature1 build\n")
        val featureKt = File(repo, "app/src/main/java/com/demo/Feature1.kt").apply {
            parentFile.mkdirs()
            writeText("package com.demo\nclass Feature1 { fun v() = 1 }\n")
        }
        runGit(repo, "add", "app/build.gradle", "app/src/main/java/com/demo/Feature1.kt")
        runGit(repo, "commit", "-q", "-m", "feature1 build and source")

        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            fixture.setHostCompiling(false)
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-base", compileCommand = cmd)
            assertTrue(fixture.reload())
            assertTrue(fixture.store.saveSnapshot(null).isSuccess)

            runGit(repo, "checkout", "-q", "feature1")
            seedBaseline(repo, "apk-feature1-base", compileCommand = cmd)
            assertTrue(fixture.reload())
            val saveFeature = fixture.store.saveSnapshot(null)
            assertTrue("save feature1 failed: $saveFeature", saveFeature.isSuccess)
            val featureSnapId = saveFeature.data["snapshotId"] as String
            fixture.setHostCompiling(true)

            val prompts = mutableListOf<com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo>()
            val progressTitles = mutableListOf<String>()
            var backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.SKIP
            val handler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun confirmBackupOnCompileCommandChange(
                    info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo,
                ): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    prompts += info
                    return backupChoice
                }
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    progressTitles += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
            }

            // Simulate incremental Kotlin source deploy on feature1 (same full baseline, changedFiles now includes Feature1.kt).
            val appModule = fixture.compileContextManager.compileContext.modules.getValue("app")
            val incSourceFile = com.sickworm.intellij.jugg.project.change.ChangedFile(
                com.sickworm.intellij.jugg.compiler.CompileFile.Type.Kotlin,
                featureKt,
                File(repo, "app/src/main/java"),
                appModule,
            )
            fixture.historyManager.beforeIncrementalCompile(listOf(incSourceFile))
            fixture.historyManager.updateHistoryOnAfterDeployed(emptyList())
            val updatedHistory = DeployHistoryData.load(
                File(fixture.pathManager.deployHistoryDbDir, "deploy_history.json"),
                isUseCache = false,
            )
            assertTrue(
                "Expected incremental deploy to record Feature1.kt in changedFiles",
                updatedHistory?.changedFiles?.keys?.any { it.endsWith("Feature1.kt") } == true,
            )

            // 1. In ask mode, switching feature1 -> main must NOT re-prompt when only incremental source deploys happened.
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            runGit(repo, "checkout", "-q", "main")
            prompts.clear()
            progressTitles.clear()
            val askRes = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Expected auto-recovery to main: $askRes", askRes.isSuccess)
            assertFalse(askRes.isGradleCompile)
            assertTrue("ask mode must NOT re-prompt after incremental source deploy on same full baseline", prompts.isEmpty())
            assertEquals(listOf("Restoring Jugg cache for main (debug)"), progressTitles)

            // 2. Legacy snapshot compatibility: strip baselineStateKey from index.json & manifest.json -> ask mode still skips!
            runGit(repo, "checkout", "-q", "feature1")
            assertTrue(fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler).isSuccess)
            fixture.historyManager.beforeIncrementalCompile(listOf(incSourceFile))
            fixture.historyManager.updateHistoryOnAfterDeployed(emptyList())
            val indexFile = File(fixture.snapshotsDir, "index.json")
            indexFile.writeText(
                indexFile.readText(Charsets.UTF_8).replace(Regex(""",?\s*"baselineStateKey"\s*:\s*"[^"]*""""), ""),
                Charsets.UTF_8,
            )
            fixture.snapshotsDir.walkTopDown().filter { it.name == "manifest.json" }.forEach { mf ->
                mf.writeText(
                    mf.readText(Charsets.UTF_8).replace(Regex(""",?\s*"baselineStateKey"\s*:\s*"[^"]*""""), ""),
                    Charsets.UTF_8,
                )
            }
            runGit(repo, "checkout", "-q", "main")
            prompts.clear()
            progressTitles.clear()
            val legacyAskRes = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Legacy snapshot without baselineStateKey should still skip re-prompt: $legacyAskRes", legacyAskRes.isSuccess)
            assertTrue("Legacy snapshot derived baselineStateKey must skip ask prompt", prompts.isEmpty())
            assertEquals(listOf("Restoring Jugg cache for main (debug)"), progressTitles)

            // 3. In auto mode, incremental source deploys DO still silently refresh feature1's snapshot.
            runGit(repo, "checkout", "-q", "feature1")
            assertTrue(fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler).isSuccess)
            fixture.historyManager.beforeIncrementalCompile(listOf(incSourceFile))
            fixture.historyManager.updateHistoryOnAfterDeployed(emptyList())
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_AUTO
            runGit(repo, "checkout", "-q", "main")
            prompts.clear()
            progressTitles.clear()
            val autoRes = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Expected auto mode recovery to main: $autoRes", autoRes.isSuccess)
            assertTrue("auto mode must not prompt", prompts.isEmpty())
            assertEquals(
                "auto mode should still update snapshot after incremental source deploy",
                listOf("Backing up Jugg cache for feature1 (debug)", "Restoring Jugg cache for main (debug)"),
                progressTitles,
            )
            val refreshedFeatureSnapId = fixture.store.listSnapshots(false).let { res ->
                @Suppress("UNCHECKED_CAST")
                (res.data["snapshots"] as List<Map<String, Any?>>).first { it["branch"] == "feature1" }["id"] as String
            }
            assertNotEquals("auto mode should publish updated feature1 snapshot", featureSnapId, refreshedFeatureSnapId)

            // 4. Dependency incremental (build_files/ modified without full build) MUST prompt in ask mode.
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            runGit(repo, "checkout", "-q", "feature1")
            assertTrue(fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler).isSuccess)
            val buildFilesDir = File(fixture.pathManager.deployHistoryDbDir, "build_files").apply { mkdirs() }
            File(buildFilesDir, "app_build.gradle").writeText("// dependency incremental update\n")
            runGit(repo, "checkout", "-q", "main")
            prompts.clear()
            progressTitles.clear()
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.SKIP
            val depIncRes = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue(depIncRes.isSuccess)
            assertEquals("Dependency incremental build_files change must prompt in ask mode", 1, prompts.size)

            // 5. New full Gradle build on feature1 (new fullBuildInfo.createdAt) MUST prompt in ask mode.
            runGit(repo, "checkout", "-q", "feature1")
            Thread.sleep(10)
            seedBaseline(repo, "apk-feature1-rebuilt", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "main")
            prompts.clear()
            progressTitles.clear()
            backupChoice = com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
            val newFullRes = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue(newFullRes.isSuccess)
            assertEquals("New full build baseline must prompt in ask mode", 1, prompts.size)
            assertEquals(
                listOf("Backing up Jugg cache for feature1 (debug)", "Restoring Jugg cache for main (debug)"),
                progressTitles,
            )
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `loadManagedInventory returns cross-repo snapshots with safe dirs and degrades cleanly on corrupt index`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-managed-inventory")
        val repo1 = initGitRepo("managed-repo-1")
        seedBaseline(repo1, "apk-repo1")
        val store1 = CompileCacheSnapshotStore(TestHostBridge(repo1), logger, snapshotsDir)
        val save1 = store1.saveSnapshot(null)
        assertTrue(save1.isSuccess)
        val snap1Id = save1.data["snapshotId"] as String

        val repo2 = initGitRepo("managed-repo-2")
        seedBaseline(repo2, "apk-repo2")
        val store2 = CompileCacheSnapshotStore(TestHostBridge(repo2), logger, snapshotsDir)
        val save2 = store2.saveSnapshot("release-base")
        assertTrue(save2.isSuccess)
        val snap2Id = save2.data["snapshotId"] as String
        repo2.deleteRecursively()

        val inventory = store1.loadManagedInventory()
        assertNull(inventory.indexError)
        assertEquals(snapshotsDir, inventory.snapshotsRootDir)
        assertEquals(2, inventory.snapshots.size)
        // Current project snapshots are ordered before other projects.
        assertEquals(snap1Id, inventory.snapshots[0].id)
        assertTrue(inventory.snapshots[0].isCurrentProject)
        assertTrue(inventory.snapshots[0].projectExists)
        assertTrue(inventory.snapshots[0].snapshotDir?.isDirectory == true)
        assertEquals("main", inventory.snapshots[0].branchName)

        assertEquals(snap2Id, inventory.snapshots[1].id)
        assertFalse(inventory.snapshots[1].isCurrentProject)
        assertFalse(inventory.snapshots[1].projectExists)
        assertEquals("release-base", inventory.snapshots[1].name)
        assertFalse(inventory.snapshots[1].isProtected)
        assertTrue(inventory.snapshots[1].snapshotDir?.isDirectory == true)

        // Corrupt index degrades cleanly to indexError without throwing.
        File(snapshotsDir, "index.json").writeText("{not-valid-json")
        val corrupted = store1.loadManagedInventory()
        assertNotNull(corrupted.indexError)
        assertTrue(corrupted.snapshots.isEmpty())
    }

    @Test
    fun `measureDirectorySizeBytes counts regular files skips symlinks and rejects escaping paths`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-measure-dir")
        val repo = initGitRepo("managed-repo-size")
        seedBaseline(repo, "apk-size")
        val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)
        val saved = store.saveSnapshot(null)
        assertTrue(saved.isSuccess)

        val inventory = store.loadManagedInventory()
        val snapDir = inventory.snapshots.single().snapshotDir!!
        val baselineSize = store.measureDirectorySizeBytes(snapDir)
        assertNotNull(baselineSize)

        val extraFile = File(snapDir, "nested/extra.bin").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(4096) { 1 })
        }
        val withExtraFile = store.measureDirectorySizeBytes(snapDir)
        assertEquals(baselineSize!! + 4096L, withExtraFile)

        // Adding file and directory symlinks pointing to outside files must not change measured size.
        val outsideFile = tempFolder.newFile("outside-large.bin").apply {
            writeBytes(ByteArray(16384) { 2 })
        }
        val outsideDir = tempFolder.newFolder("outside-large-dir")
        File(outsideDir, "nested-outside.bin").writeBytes(ByteArray(32768) { 3 })
        Files.createSymbolicLink(File(snapDir, "escape-file-link").toPath(), outsideFile.toPath())
        Files.createSymbolicLink(File(snapDir, "escape-dir-link").toPath(), outsideDir.toPath())

        val afterSymlinks = store.measureDirectorySizeBytes(snapDir)
        assertEquals("Symlinked files and directories must be excluded from size calculation", withExtraFile, afterSymlinks)

        extraFile.delete()
        assertEquals(baselineSize, store.measureDirectorySizeBytes(snapDir))

        // Missing directory inside root returns null; root itself or outside directories are rejected (null).
        assertNull(store.measureDirectorySizeBytes(File(snapshotsDir, "does-not-exist")))
        assertNull(store.measureDirectorySizeBytes(snapshotsDir))
        assertNull(store.measureDirectorySizeBytes(tempFolder.root))
    }

    @Test
    fun `formatCacheProgressTitle includes branch and variant context with clean fallbacks`() {
        assertEquals(
            "Restoring Jugg cache for main (debug)",
            JuggCompilerHelper.formatCacheProgressTitle("Restoring Jugg cache", "main", "debug"),
        )
        assertEquals(
            "Backing up Jugg cache for feature/pay",
            JuggCompilerHelper.formatCacheProgressTitle("Backing up Jugg cache", "feature/pay", ""),
        )
        assertEquals(
            "Restoring Jugg cache for proDebug",
            JuggCompilerHelper.formatCacheProgressTitle("Restoring Jugg cache", null, "proDebug"),
        )
        assertEquals(
            "Restoring Jugg cache",
            JuggCompilerHelper.formatCacheProgressTitle("Restoring Jugg cache", "  ", null),
        )
    }

    @Test
    fun `assessManualSave reports clean, overwrite, eviction, and quotaBlocked states and saveSnapshot reports evicted labels`() {
        val snapshotsDir = tempFolder.newFolder("snapshots-manual-assess")
        val repo = initGitRepo("manual-assess-repo")
        val cmd = "./gradlew :app:assembleDebug"
        val oldMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        try {
            JuggSettings.maxCacheSnapshotsPerProject = 2
            val store = CompileCacheSnapshotStore(TestHostBridge(repo), logger, snapshotsDir)

            // Before any baseline exists, manual save assessment reports not exportable cleanly.
            val missingBaseline = store.assessManualSave(null)
            assertFalse(missingBaseline.isExportable)
            assertNotNull(missingBaseline.notExportableReason)

            // Invalid name is rejected before export.
            seedBaseline(repo, "apk-main", compileCommand = cmd)
            val invalidName = store.assessManualSave("bad/name")
            assertFalse(invalidName.isExportable)
            assertTrue(invalidName.notExportableReason?.contains("name", ignoreCase = true) == true)

            // Clean first save (0/2 -> 1/2): exportable, no overwrite, no eviction.
            val firstAssess = store.assessManualSave(null)
            assertTrue(firstAssess.isExportable)
            assertFalse(firstAssess.willOverwriteExistingSlot)
            assertFalse(firstAssess.willEvictByCount)
            assertFalse(firstAssess.quotaBlocked)
            assertEquals(0, firstAssess.currentProjectSnapshotCount)
            assertEquals(2, firstAssess.maxSnapshotsPerProject)

            assertTrue(store.saveSnapshot(null).isSuccess)

            // Saving same branch default slot again -> overwrite without eviction.
            val overwriteAssess = store.assessManualSave(null)
            assertTrue(overwriteAssess.isExportable)
            assertTrue(overwriteAssess.willOverwriteExistingSlot)
            assertNotNull(overwriteAssess.existingSlotLabel)
            assertFalse(overwriteAssess.willEvictByCount)
            assertFalse(overwriteAssess.quotaBlocked)

            // Add a named snapshot on main (now 2/2: default main + named "keep").
            Thread.sleep(20)
            assertTrue(store.saveSnapshot("keep").isSuccess)

            // Switch to feature branch and rebuild -> saving default feature hits 2/2 and will evict oldest default main.
            runGit(repo, "checkout", "-q", "-b", "feature/ui")
            seedBaseline(repo, "apk-feature", compileCommand = cmd)
            val evictAssess = store.assessManualSave(null)
            assertTrue(evictAssess.isExportable)
            assertFalse(evictAssess.willOverwriteExistingSlot)
            assertTrue(evictAssess.willEvictByCount)
            assertFalse(evictAssess.quotaBlocked)
            assertEquals(2, evictAssess.currentProjectSnapshotCount)
            assertEquals(listOf("main · :app:assembleDebug"), evictAssess.evictedSnapshotLabels)

            // Saving with eviction includes readable evicted label (without nested parens) in both message and structured data.
            val saveEvicted = store.saveSnapshot(null)
            assertTrue("Save with eviction should succeed: $saveEvicted", saveEvicted.isSuccess)
            assertTrue(
                "Save message must include evicted snapshot label: ${saveEvicted.message}",
                saveEvicted.message.contains("main · :app:assembleDebug"),
            )
            @Suppress("UNCHECKED_CAST")
            val evictedLabels = saveEvicted.data["evictedSnapshotLabels"] as? List<String>
            assertEquals(listOf("main · :app:assembleDebug"), evictedLabels)
            @Suppress("UNCHECKED_CAST")
            val evictedSnapshots = saveEvicted.data["evictedSnapshots"] as? List<Map<String, Any?>>
            assertEquals(1, evictedSnapshots?.size)
            assertEquals("main · :app:assembleDebug", evictedSnapshots?.first()?.get("label"))

            // Saving another named snapshot ("keep2") evicts oldest named "keep" via uniform LRU!
            Thread.sleep(20)
            val namedEvictAssess = store.assessManualSave("keep2")
            assertTrue(namedEvictAssess.isExportable)
            assertTrue(namedEvictAssess.willEvictByCount)
            assertFalse("Named snapshots must be LRU-evictable", namedEvictAssess.quotaBlocked)
            assertEquals(listOf("keep"), namedEvictAssess.evictedSnapshotLabels)
            assertTrue(store.saveSnapshot("keep2").isSuccess)

            // When max=1 and the sole existing snapshot is actively being restored (in-use lease), assessment reports quotaBlocked.
            JuggSettings.maxCacheSnapshotsPerProject = 1
            val keep2Only = store.saveSnapshot("keep2-active")
            assertTrue(keep2Only.isSuccess)
            val headCommit = (GitManager.createGitManagerAndTrySearchParent(repo) as GitManager).getLastCommitHash()!!
            val readerWt = File(tempFolder.root, "manual-assess-reader-wt")
            runGit(repo, "worktree", "add", "--detach", readerWt.absolutePath, headCommit)
            val readerEntered = java.util.concurrent.CountDownLatch(1)
            val releaseReader = java.util.concurrent.CountDownLatch(1)
            val blockingHost = object : ICompileCacheHostBridge by TestHostBridge(readerWt) {
                override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                    readerEntered.countDown()
                    assertTrue(releaseReader.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    return true
                }
            }
            val readerThread = Thread {
                CompileCacheSnapshotStore(blockingHost, logger, snapshotsDir).restoreSnapshot(name = "keep2-active")
            }.apply { start() }
            try {
                assertTrue(readerEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val blockedAssess = store.assessManualSave("blocked-while-active")
                assertTrue(blockedAssess.isExportable)
                assertTrue("Active in-use snapshot under max=1 must report quotaBlocked", blockedAssess.quotaBlocked)
                assertNotNull(blockedAssess.quotaBlockedReason)
            } finally {
                releaseReader.countDown()
                readerThread.join(5000)
            }
        } finally {
            JuggSettings.maxCacheSnapshotsPerProject = oldMaxCount
        }
    }

    @Test
    fun `switch backup auto mode short-circuits quotaBlocked, notifies on eviction, and ask mode reassesses after manage`() {
        val cmd = "./gradlew :app:assembleDebug"
        val fixture = createBranchSwitchFixture("snap-switch-quota-ux", cmd)
        val repo = fixture.repo

        runGit(repo, "checkout", "-q", "-b", "branch-a")
        File(repo, "app/build.gradle").writeText("// branch-a\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "branch-a")

        runGit(repo, "checkout", "-q", "-b", "branch-b", "main")
        File(repo, "app/build.gradle").writeText("// branch-b\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "branch-b")

        runGit(repo, "checkout", "-q", "-b", "branch-c", "main")
        File(repo, "app/build.gradle").writeText("// branch-c\n")
        runGit(repo, "add", "app/build.gradle")
        runGit(repo, "commit", "-q", "-m", "branch-c")

        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        val oldMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        try {
            // Under max=1 with 1 saved snapshot on branch-c, switching from unsaved branch-b -> branch-c
            // makes branch-c the protected incoming recovery candidate -> outgoing backup is quotaBlocked!
            JuggSettings.maxCacheSnapshotsPerProject = 1
            fixture.setHostCompiling(false)
            runGit(repo, "checkout", "-q", "branch-c")
            seedBaseline(repo, "apk-c", compileCommand = cmd)
            assertTrue(fixture.reload())
            assertTrue(fixture.store.saveSnapshot(null).isSuccess)
            fixture.setHostCompiling(true)

            runGit(repo, "checkout", "-q", "branch-b")
            seedBaseline(repo, "apk-b", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "branch-c")

            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_AUTO
            val progressCalls = mutableListOf<String>()
            val quotaBlockedEvents = mutableListOf<Triple<String, Int, Int>>()
            val evictedEvents = mutableListOf<Pair<String, List<String>>>()
            val autoHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    progressCalls += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
                override fun notifyCacheBackupQuotaBlocked(reason: String, currentCount: Int, maxCount: Int) {
                    quotaBlockedEvents += Triple(reason, currentCount, maxCount)
                }
                override fun notifyCacheBackupEvicted(savedLabel: String, evictedLabels: List<String>, currentCount: Int, maxCount: Int) {
                    evictedEvents += savedLabel to evictedLabels
                }
            }

            // AUTO mode must SHORT-CIRCUIT outgoing backup before runWithCacheProgress, notify quota blocked,
            // and still auto-recover incoming branch-c cleanly!
            val recoverAfterShortCircuit = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), autoHandler)
            assertTrue("Incoming branch-c should still auto-recover after backup short-circuit: $recoverAfterShortCircuit", recoverAfterShortCircuit.isSuccess)
            assertEquals("Only restore progress must run; backup export must short-circuit", listOf("Restoring Jugg cache for branch-c (debug)"), progressCalls)
            assertEquals(1, quotaBlockedEvents.size)
            assertEquals(1, quotaBlockedEvents[0].second)
            assertEquals(1, quotaBlockedEvents[0].third)
            assertTrue(evictedEvents.isEmpty())

            // Now test ASK mode: active unsaved branch-b switching to branch-c under max=1 sees quotaBlocked=true ->
            // user raises maxCacheSnapshotsPerProject to 2 in Manage snapshots -> RETRY_AFTER_MANAGE reassesses ->
            // backs up branch-b AND auto-recovers branch-c!
            runGit(repo, "checkout", "-q", "branch-b")
            seedBaseline(repo, "apk-b-v2", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "branch-c")

            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            val askPrompts = mutableListOf<com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo>()
            progressCalls.clear()
            val askManageHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override fun confirmBackupOnCompileCommandChange(
                    info: com.sickworm.intellij.jugg.compiler.CacheSwitchBackupPromptInfo,
                ): com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult {
                    askPrompts += info
                    return if (askPrompts.size == 1) {
                        assertTrue("First prompt must report quotaBlocked", info.quotaBlocked)
                        JuggSettings.maxCacheSnapshotsPerProject = 2
                        com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE
                    } else {
                        assertFalse("Reassessed prompt after raising limit must clear quotaBlocked", info.quotaBlocked)
                        assertFalse("Reassessed prompt must clear count eviction", info.willEvictByCount)
                        com.sickworm.intellij.jugg.compiler.CacheSwitchBackupConfirmResult.BACKUP
                    }
                }
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    progressCalls += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
            }

            val recoverAfterManage = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), askManageHandler)
            assertTrue("Should back up branch-b and auto-recover branch-c: $recoverAfterManage", recoverAfterManage.isSuccess)
            assertEquals("Dialog must re-prompt once after manage", 2, askPrompts.size)
            assertEquals(2, progressCalls.size)
            assertEquals(2, fixture.store.listSnapshots(false).data["count"])

            // Now snapshots are [branch-b (older), branch-c (newer)] under max=2.
            // Active baseline is unsaved branch-a. Switching to branch-c in AUTO mode evicts branch-b and calls
            // notifyCacheBackupEvicted with branch-only core labels (no nested parentheses)!
            runGit(repo, "checkout", "-q", "branch-a")
            seedBaseline(repo, "apk-a", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "branch-c")
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_AUTO
            progressCalls.clear()
            quotaBlockedEvents.clear()
            evictedEvents.clear()
            val recoverBranchC = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), autoHandler)
            assertTrue("Should auto-recover branch-c while evicting branch-b: $recoverBranchC", recoverBranchC.isSuccess)
            assertTrue(quotaBlockedEvents.isEmpty())
            assertEquals("Auto mode eviction must trigger post-save notification", 1, evictedEvents.size)
            assertEquals("branch-a", evictedEvents[0].first)
            assertEquals(listOf("branch-b"), evictedEvents[0].second)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
            JuggSettings.maxCacheSnapshotsPerProject = oldMaxCount
        }
    }

    @Test
    fun `global size limit saves without scanning while under cap and evicts oldest back under cap on next save`() {
        val oldMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        val oldMaxSizeGiB = JuggSettings.maxCacheSnapshotSizeGiB
        try {
            JuggSettings.maxCacheSnapshotsPerProject = 5
            JuggSettings.maxCacheSnapshotSizeGiB = 1
            val snapshotsDir = tempFolder.newFolder("snapshots-delayed-size-evict")
            val repo = initGitRepo("repo-delayed-size")
            val cmd = "./gradlew :app:assembleDebug"
            runGit(repo, "checkout", "-q", "-b", "branch-1")
            seedBaseline(repo, "apk-1", compileCommand = cmd)

            val host = TestHostBridge(repo, compileTarget = BuildTarget.APP to cmd)
            val store = CompileCacheSnapshotStore(host, logger, snapshotsDir)
            val save1 = store.saveSnapshot(null)
            assertTrue(save1.isSuccess)
            val id1 = save1.data["snapshotId"] as String

            // Inflate s1 to 700 MiB (still <= 1 GiB limit): saving s2 must NOT evict s1 or report quotaBlocked.
            val indexFile = File(snapshotsDir, "index.json")
            val gson = com.google.gson.Gson()
            val root1 = com.google.gson.JsonParser.parseString(indexFile.readText()).asJsonObject
            root1.getAsJsonArray("snapshots").get(0).asJsonObject.addProperty("logicalSizeBytes", 700L * 1024L * 1024L)
            indexFile.writeText(gson.toJson(root1))

            runGit(repo, "checkout", "-q", "-b", "branch-2")
            seedBaseline(repo, "apk-2", compileCommand = cmd)
            val assess2 = store.assessManualSave(null)
            assertTrue(assess2.isExportable)
            assertFalse("Under 1 GiB existing total must not trigger size eviction", assess2.willEvictBySize)
            assertFalse(assess2.quotaBlocked)
            val save2 = store.saveSnapshot(null)
            assertTrue(save2.isSuccess)
            val id2 = save2.data["snapshotId"] as String

            // Simulate total existing snapshots now exceeding 1 GiB (s1=700 MiB older + s2=600 MiB newer = 1.3 GiB > 1 GiB).
            val root2 = com.google.gson.JsonParser.parseString(indexFile.readText()).asJsonObject
            val snaps2 = root2.getAsJsonArray("snapshots")
            for (el in snaps2) {
                val obj = el.asJsonObject
                when (obj.get("id").asString) {
                    id1 -> {
                        obj.addProperty("logicalSizeBytes", 700L * 1024L * 1024L)
                        obj.addProperty("lastUsedAt", 1_000L)
                    }
                    id2 -> {
                        obj.addProperty("logicalSizeBytes", 600L * 1024L * 1024L)
                        obj.addProperty("lastUsedAt", 2_000L)
                    }
                }
            }
            indexFile.writeText(gson.toJson(root2))

            // On the next save (branch-3), preview and publish both evict s1 (oldest) to bring existing size
            // from 1.3 GiB down to 600 MiB <= 1 GiB while keeping s2 intact.
            runGit(repo, "checkout", "-q", "-b", "branch-3")
            seedBaseline(repo, "apk-3", compileCommand = cmd)
            val assess3 = store.assessManualSave(null)
            assertTrue(assess3.isExportable)
            assertFalse(assess3.willEvictByCount)
            assertTrue("Over 1 GiB existing total must predict size eviction", assess3.willEvictBySize)
            assertFalse(assess3.quotaBlocked)
            assertEquals(listOf("branch-1 · :app:assembleDebug"), assess3.evictedSnapshotLabels)

            val save3 = store.saveSnapshot(null)
            assertTrue(save3.isSuccess)
            @Suppress("UNCHECKED_CAST")
            val remainingIds = (store.listSnapshots(false).data["snapshots"] as List<Map<String, Any?>>)
                .map { it["id"] as String }
                .toSet()
            assertFalse("Oldest snapshot s1 must be evicted to drop below 1 GiB", id1 in remainingIds)
            assertTrue("Newer snapshot s2 must be retained once total is <= 1 GiB", id2 in remainingIds)
            assertTrue((save3.data["snapshotId"] as String) in remainingIds)

            // When existing snapshots exceed 1 GiB and belong to another project (not evictable here),
            // both assessment and save report quotaBlocked / quotaExceeded consistently.
            val otherRepo = initGitRepo("repo-delayed-size-other")
            seedBaseline(otherRepo, "apk-other", compileCommand = cmd)
            val otherStore = CompileCacheSnapshotStore(
                TestHostBridge(otherRepo, compileTarget = BuildTarget.APP to cmd),
                logger,
                snapshotsDir,
            )
            val root3 = com.google.gson.JsonParser.parseString(indexFile.readText()).asJsonObject
            root3.getAsJsonArray("snapshots").get(0).asJsonObject.addProperty("logicalSizeBytes", 1_200L * 1024L * 1024L)
            indexFile.writeText(gson.toJson(root3))

            val blockedAssess = otherStore.assessManualSave(null)
            assertTrue("Un-evictable >1 GiB existing total must report quotaBlocked", blockedAssess.quotaBlocked)
            assertNotNull(blockedAssess.quotaBlockedReason)
            val blockedSave = otherStore.saveSnapshot(null)
            assertFalse(blockedSave.isSuccess)
            assertEquals("quotaExceeded", blockedSave.reason)
        } finally {
            JuggSettings.maxCacheSnapshotsPerProject = oldMaxCount
            JuggSettings.maxCacheSnapshotSizeGiB = oldMaxSizeGiB
        }
    }

    @Test
    fun `same-branch git pull skips redundant or stale auto-recovery while still recovering newer or broken baselines`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            val cmd = "./gradlew :app:assembleDebug"
            val fixture = createBranchSwitchFixture("repo-git-pull-no-restore", cmd)
            val repo = fixture.repo
            val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager
            runGit(repo, "checkout", "-q", "-b", "release/10.1.5")
            seedBaseline(repo, "apk-c1", compileCommand = cmd)
            assertTrue(fixture.reload())
            val commitC1 = git.getLastCommitHash()!!

            // Save snapshot S1 of the active baseline C1 on release/10.1.5.
            fixture.setHostCompiling(false)
            val save1 = fixture.store.saveSnapshot(null)
            assertTrue("Expected S1 save to succeed: $save1", save1.isSuccess)
            fixture.setHostCompiling(true)

            // 1. Simulate `git pull` on the SAME branch modifying build.gradle (C1 -> C2).
            //    Active baseline is already the intact C1 baseline matching S1: Jugg must NOT pop "Restoring Jugg cache".
            File(repo, "app/build.gradle").writeText("// pulled build.gradle change C2\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "Pull build.gradle change C2")
            val commitC2 = git.getLastCommitHash()!!
            assertNotEquals(commitC1, commitC2)

            val progressTitles = mutableListOf<String>()
            val dialogOrder = mutableListOf<String>()
            var canceled: Boolean
            fun makeHandler(): CompileUiHandler {
                canceled = false
                return object : CompileUiHandler by CompileUiHandler.DEFAULT {
                    override val isRpcMode: Boolean get() = false
                    override val isCanceled: Boolean get() = canceled
                    override fun cancel() { canceled = true }
                    override fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>): com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult {
                        dialogOrder += "buildChanges"
                        return com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.CANCEL
                    }
                    override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                        progressTitles += title
                        return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                    }
                }
            }

            val res1 = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            assertFalse(res1.isSuccess)
            assertTrue(
                "Same-branch git pull must not show Restoring Jugg cache for the already-active baseline, got: $progressTitles",
                progressTitles.isEmpty(),
            )
            assertEquals(listOf("buildChanges"), dialogOrder)

            // 2. Active baseline advances via a fresh full build at C2 (newer than older snapshot S1 from C1),
            //    then another `git pull` advances to C3 modifying build.gradle.
            //    Jugg must NOT roll back the healthy C2 baseline to stale snapshot S1 (C1).
            fixture.resetBuildState()
            Thread.sleep(20)
            seedBaseline(repo, "apk-c2", compileCommand = cmd)
            assertTrue(fixture.reload())
            File(repo, "app/build.gradle").writeText("// pulled build.gradle change C3\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "Pull build.gradle change C3")
            val commitC3 = git.getLastCommitHash()!!
            assertNotEquals(commitC2, commitC3)

            progressTitles.clear()
            dialogOrder.clear()
            val res2 = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            assertFalse(res2.isSuccess)
            assertTrue(
                "Same-branch git pull must not show Restoring Jugg cache for an older stale snapshot, got: $progressTitles",
                progressTitles.isEmpty(),
            )
            assertEquals(listOf("buildChanges"), dialogOrder)

            // 3. Counter-case A: When a sibling worktree already built C3 and saved S3 (matching HEAD=C3),
            //    auto-recovery MUST trigger and restore S3 without falling back.
            fixture.resetBuildState()
            val siblingWt = File(tempFolder.root, "repo-git-pull-sibling-wt")
            runGit(repo, "worktree", "add", "--detach", siblingWt.absolutePath, commitC3)
            seedBaseline(siblingWt, "apk-c3", compileCommand = cmd)
            val siblingStore = CompileCacheSnapshotStore(
                TestHostBridge(siblingWt, compileTarget = BuildTarget.APP to cmd),
                logger,
                fixture.snapshotsDir,
            )
            val save3 = siblingStore.saveSnapshot(null)
            assertTrue("Sibling snapshot at C3 should save: $save3", save3.isSuccess)

            progressTitles.clear()
            dialogOrder.clear()
            val res3 = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            assertTrue("Newer sibling snapshot matching HEAD=C3 must auto-recover: $res3", res3.isSuccess)
            assertFalse(res3.isGradleCompile)
            assertTrue("Auto-recovery from newer C3 snapshot should show restore progress", progressTitles.any { it.startsWith("Restoring Jugg cache") })
            assertTrue("Build file dialog must be skipped after auto-recovering C3", dialogOrder.isEmpty())

            // 4. Counter-case B: When active baseline is broken (complete_flag missing),
            //    auto-recovery MUST still restore the matching snapshot S3 even though same commit/branch.
            fixture.resetBuildState()
            File(fixture.pathManager.compileContextDbDir, "complete_flag").delete()
            assertFalse(fixture.reload())
            progressTitles.clear()
            dialogOrder.clear()
            val res4 = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            assertTrue("Broken active baseline must still auto-recover from matching snapshot: $res4", res4.isSuccess)
            assertTrue(progressTitles.any { it.startsWith("Restoring Jugg cache") })
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `incompatible snapshot after failed Gradle build skips modal restore UI silently via preflight`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_ASK
            val cmd = "./gradlew :app:assembleDebug"
            val fixture = createBranchSwitchFixture("repo-preflight-failed-gradle", cmd)
            val repo = fixture.repo
            runGit(repo, "checkout", "-q", "-b", "release/10.1.5")

            // Add an extra compilable Kotlin file in baseline commit C1 so a later pull can delete it.
            val extraSource = File(repo, "app/src/main/java/com/demo/Extra.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Extra\n")
            }
            runGit(repo, "add", "app/src/main/java/com/demo/Extra.kt")
            runGit(repo, "commit", "-q", "-m", "Add Extra.kt at C1")
            seedBaseline(repo, "apk-c1", compileCommand = cmd)
            assertTrue(fixture.reload())

            fixture.setHostCompiling(false)
            val save1 = fixture.store.saveSnapshot(null)
            assertTrue("Expected S1 save to succeed: $save1", save1.isSuccess)
            fixture.setHostCompiling(true)

            val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager
            val commitC1 = git.getLastCommitHash()!!

            // 1. Pull deletes Extra.kt AND previous Gradle full build failed (leaving last_full_compile_failed_flag).
            //    Preflight must reject S1 silently without popping "Restoring Jugg cache".
            assertTrue(extraSource.delete())
            runGit(repo, "rm", "-q", "app/src/main/java/com/demo/Extra.kt")
            runGit(repo, "commit", "-q", "-m", "Pull deleting Extra.kt")

            val failedFlag = File(fixture.pathManager.compileContextDbDir, "last_full_compile_failed_flag")
            failedFlag.writeText("failed")
            fixture.historyManager.invalidateCache()
            assertTrue(fixture.historyManager.isLastFullCompileFailed)

            class GradleFallbackStopped : RuntimeException()
            val progressTitles = mutableListOf<String>()
            fun makeHandler(): CompileUiHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override val isRpcMode: Boolean get() = false
                override fun <T> runWithCacheProgress(title: String, action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T): T {
                    progressTitles += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) throw GradleFallbackStopped()
                }
            }

            var enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue("Should fall back to Gradle directly", enteredGradle)
            assertTrue(
                "Incompatible snapshot (deleted input) must be rejected before showing Restoring Jugg cache UI, got: $progressTitles",
                progressTitles.isEmpty(),
            )

            // 2. Pull only modifies app/build.gradle (no deleted file) while last_full_compile_failed_flag is set.
            //    Preflight must also reject S1 silently without popping "Restoring Jugg cache".
            runGit(repo, "reset", "-q", "--hard", commitC1)
            File(repo, "app/build.gradle").writeText("// pulled build.gradle change while failed flag is set\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "Pull modifying build.gradle only")
            failedFlag.writeText("failed")
            fixture.historyManager.invalidateCache()

            progressTitles.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue("Should fall back to Gradle directly when build.gradle diverged", enteredGradle)
            assertTrue(
                "Incompatible snapshot (changed build.gradle) must be rejected before showing Restoring Jugg cache UI, got: $progressTitles",
                progressTitles.isEmpty(),
            )

            // 3. Counter-case: Resetting back to compatible commit C1 while last_full_compile_failed_flag is set
            //    MUST pass preflight, show restore UI, clear failed flag, and skip Gradle.
            runGit(repo, "reset", "-q", "--hard", commitC1)
            failedFlag.writeText("failed")
            fixture.historyManager.invalidateCache()

            progressTitles.clear()
            val recovered = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            assertTrue("Compatible snapshot at C1 must auto-recover after failed Gradle build: $recovered", recovered.isSuccess)
            assertFalse(recovered.isGradleCompile)
            assertTrue(progressTitles.any { it.startsWith("Restoring Jugg cache") })
            assertFalse(fixture.historyManager.isLastFullCompileFailed)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `ordered candidate fallback skips incompatible top candidate and auto-recovers next compatible candidate`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_NEVER
            val cmd = "./gradlew :app:assembleDebug"
            val fixture = createBranchSwitchFixture("repo-ordered-fallback", cmd)
            val repo = fixture.repo
            val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager

            // C1 on release/order: contains RemovedLater.kt and build.gradle v1.
            runGit(repo, "checkout", "-q", "-b", "release/order")
            val removedLater = File(repo, "app/src/main/java/com/demo/RemovedLater.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass RemovedLater\n")
            }
            runGit(repo, "add", "app/src/main/java/com/demo/RemovedLater.kt")
            runGit(repo, "commit", "-q", "-m", "C1 add RemovedLater.kt")
            val commitC1 = git.getLastCommitHash()!!

            // C2 on release/order: deletes RemovedLater.kt and updates build.gradle to v2.
            assertTrue(removedLater.delete())
            runGit(repo, "rm", "-q", "app/src/main/java/com/demo/RemovedLater.kt")
            File(repo, "app/build.gradle").writeText("// build v2\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "C2 delete RemovedLater and update build.gradle")
            val commitC2 = git.getLastCommitHash()!!

            // Save compatible snapshot S_compat FIRST at C2 (older savedAt, named slot).
            fixture.setHostCompiling(false)
            seedBaseline(repo, "apk-c2-compat", compileCommand = cmd)
            assertTrue(fixture.reload())
            val saveCompat = fixture.store.saveSnapshot("compat-c2")
            assertTrue("Expected S_compat save to succeed: $saveCompat", saveCompat.isSuccess)
            val compatSnapId = saveCompat.data["snapshotId"] as String

            // Move release/order back to C1 and save incompatible snapshot S_incompat SECOND (newer savedAt -> ranks #1!).
            Thread.sleep(25)
            runGit(repo, "reset", "-q", "--hard", commitC1)
            seedBaseline(repo, "apk-c1-incompat", compileCommand = cmd)
            assertTrue(fixture.reload())
            val saveIncompat = fixture.store.saveSnapshot(null)
            assertTrue("Expected S_incompat save to succeed: $saveIncompat", saveIncompat.isSuccess)
            val incompatSnapId = saveIncompat.data["snapshotId"] as String
            fixture.setHostCompiling(true)

            // Advance release/order to C3 based on C2 (adding SmallEdit.kt; RemovedLater.kt absent, build.gradle v2).
            runGit(repo, "reset", "-q", "--hard", commitC2)
            File(repo, "app/src/main/java/com/demo/SmallEdit.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass SmallEdit\n")
            }
            runGit(repo, "add", "app/src/main/java/com/demo/SmallEdit.kt")
            runGit(repo, "commit", "-q", "-m", "C3 add SmallEdit.kt")

            // Simulate a failed Gradle build so branch-level recovery evaluates all same-branch candidates.
            File(fixture.pathManager.compileContextDbDir, "last_full_compile_failed_flag").writeText("failed")
            fixture.historyManager.invalidateCache()

            // Verify candidate ranking puts S_incompat before S_compat.
            val ranked = fixture.store.findAutoRecoveryCandidates(BuildTarget.APP, cmd, filterByActiveBaseline = true)
            assertEquals(listOf(incompatSnapId, compatSnapId), ranked.map { it.id })

            val progressTitles = mutableListOf<String>()
            val handler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override val isRpcMode: Boolean get() = false
                override fun <T> runWithCacheProgress(
                    title: String,
                    action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T,
                ): T {
                    progressTitles += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
            }

            // Auto-recovery must silently reject S_incompat, fall through to S_compat, show restore UI ONCE, and succeed!
            val result = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), handler)
            assertTrue("Expected fallback to S_compat to succeed incrementally: $result", result.isSuccess)
            assertFalse("Must not fall back to Gradle when secondary candidate is compatible", result.isGradleCompile)
            assertEquals(
                "Restore progress UI must show exactly once for the compatible candidate",
                1,
                progressTitles.size,
            )
            assertEquals(
                "Restored baseline must come from S_compat (C2)",
                commitC2,
                DeployHistoryData.load(
                    File(fixture.pathManager.deployHistoryDbDir, "deploy_history.json"),
                    isUseCache = false,
                )?.fullCompileGitCommitHash,
            )
            // Lease on rejected candidate S_incompat must have been released immediately so dropSnapshot succeeds.
            val dropRejected = fixture.store.dropSnapshot(incompatSnapId)
            assertTrue("Lease on rejected top candidate must be released immediately: $dropRejected", dropRejected.isSuccess)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `planImport rejects TooManyChanges and custom buildFileRules silently before restore UI while ignoring reverted edits`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        val oldMaxPoints = JuggSettings.maxCompileSourceFilePoints
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_NEVER
            JuggSettings.maxCompileSourceFilePoints = 5
            val cmd = "./gradlew :app:assembleDebug"
            val fixture = createBranchSwitchFixture("repo-preflight-tmc", cmd)
            val repo = fixture.repo
            val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager

            runGit(repo, "checkout", "-q", "-b", "feature/tmc")
            val fileA = File(repo, "app/src/main/java/com/demo/FileA.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass FileA { fun v() = 1 }\n")
            }
            val fileB = File(repo, "app/src/main/java/com/demo/FileB.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass FileB { fun v() = 1 }\n")
            }
            val fileC = File(repo, "app/src/main/java/com/demo/FileC.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass FileC { fun v() = 1 }\n")
            }
            val customBuildFile = File(repo, "app/deps.custombuild").apply {
                writeText("v1\n")
            }
            runGit(repo, "add", "app/src/main/java/com/demo/FileA.kt", "app/src/main/java/com/demo/FileB.kt", "app/src/main/java/com/demo/FileC.kt", "app/deps.custombuild")
            runGit(repo, "commit", "-q", "-m", "C1 baseline with FileA/B/C and custom build file")
            val commitC1 = git.getLastCommitHash()!!

            fixture.setHostCompiling(false)
            seedBaseline(repo, "apk-tmc-c1", compileCommand = cmd)
            assertTrue(fixture.reload())
            val saveC1 = fixture.store.saveSnapshot(null)
            assertTrue("Expected S1 save to succeed: $saveC1", saveC1.isSuccess)
            fixture.setHostCompiling(true)

            class GradleFallbackStopped : RuntimeException()
            val progressTitles = mutableListOf<String>()
            fun makeHandler(): CompileUiHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override val isRpcMode: Boolean get() = false
                override fun <T> runWithCacheProgress(
                    title: String,
                    action: (com.sickworm.intellij.jugg.compiler.CacheProgressReporter) -> T,
                ): T {
                    progressTitles += title
                    return action(com.sickworm.intellij.jugg.compiler.CacheProgressReporter.NOOP)
                }
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    if (isGradleCompile) throw GradleFallbackStopped()
                }
            }

            // 1. Modify 2 Kotlin files (6 points > 5), NO deleted files, NO build-file changes, failed Gradle flag set.
            //    TooManyChanges pre-check in planImport must reject S1 silently BEFORE showing restore progress UI!
            fileA.writeText("package com.demo\nclass FileA { fun v() = 2 }\n")
            fileB.writeText("package com.demo\nclass FileB { fun v() = 2 }\n")
            runGit(repo, "add", "app/src/main/java/com/demo/FileA.kt", "app/src/main/java/com/demo/FileB.kt")
            runGit(repo, "commit", "-q", "-m", "C2 modify 2 kotlin files exceeding TooManyChanges")

            val failedFlag = File(fixture.pathManager.compileContextDbDir, "last_full_compile_failed_flag")
            failedFlag.writeText("failed")
            fixture.historyManager.invalidateCache()

            var enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue("Expected direct Gradle fallback when candidate fails TooManyChanges", enteredGradle)
            assertTrue(
                "TooManyChanges rejection must happen silently before Restoring Jugg cache UI, got: $progressTitles",
                progressTitles.isEmpty(),
            )

            // 2. Counter-case: at C1, modify 3 files in working tree then revert 2 of them back to C1 content
            //    so only 1 file (3 points <= 5) really changed. filterChangedFiles must ignore reverted edits!
            runGit(repo, "reset", "-q", "--hard", commitC1)
            fileA.writeText("package com.demo\nclass FileA { fun v() = 99 }\n")
            fileB.writeText("package com.demo\nclass FileB { fun v() = 99 }\n")
            fileA.writeText("package com.demo\nclass FileA { fun v() = 1 }\n")
            fileB.writeText("package com.demo\nclass FileB { fun v() = 1 }\n")
            fileC.writeText("package com.demo\nclass FileC { fun v() = 2 }\n")
            failedFlag.writeText("failed")
            fixture.historyManager.invalidateCache()

            progressTitles.clear()
            val recovered = fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            assertTrue("Reverted working-tree files must not trigger false TooManyChanges rejection: $recovered", recovered.isSuccess)
            assertFalse(recovered.isGradleCompile)
            assertEquals(1, progressTitles.size)

            // 3. Shared FileChangesHandler custom buildFileRules: changing *.custombuild must reject S1 silently!
            runGit(repo, "reset", "-q", "--hard", commitC1)
            fixture.fileChangesHandler.updateBuildFileRules(listOf("*.custombuild"), emptyList())
            customBuildFile.writeText("v2\n")
            runGit(repo, "add", "app/deps.custombuild")
            runGit(repo, "commit", "-q", "-m", "Modify custom build file")
            failedFlag.writeText("failed")
            fixture.historyManager.invalidateCache()

            progressTitles.clear()
            enteredGradle = false
            try {
                fixture.compilerHelper.compile(createTestCompileOptions(repo, fixture.pathManager, cmd), makeHandler())
            } catch (_: GradleFallbackStopped) {
                enteredGradle = true
            }
            assertTrue("Custom buildFileRule divergence must fall back to Gradle directly", enteredGradle)
            assertTrue(
                "Custom buildFileRule rejection must happen silently before restore UI, got: $progressTitles",
                progressTitles.isEmpty(),
            )
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
            JuggSettings.maxCompileSourceFilePoints = oldMaxPoints
        }
    }

    @Test
    fun `intact same-branch baseline disables branch-fuzzy matching regardless of sibling savedAt while preserving exact HEAD and broken-baseline recovery`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_NEVER
            val cmd = "./gradlew :app:assembleDebug"
            val fixture = createBranchSwitchFixture("repo-same-branch-rule", cmd)
            val repo = fixture.repo
            val git = GitManager.createGitManagerAndTrySearchParent(repo) as GitManager

            runGit(repo, "checkout", "-q", "-b", "release/strict")
            seedBaseline(repo, "apk-c1", compileCommand = cmd)
            assertTrue(fixture.reload())
            val commitC1 = git.getLastCommitHash()!!

            // Advance branch to C2 (source edit) and C3 (build.gradle edit) to simulate `git pull`.
            File(repo, "app/src/main/java/com/demo/Pulled.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Pulled\n")
            }
            runGit(repo, "add", "app/src/main/java/com/demo/Pulled.kt")
            runGit(repo, "commit", "-q", "-m", "C2 source commit")
            val commitC2 = git.getLastCommitHash()!!

            File(repo, "app/build.gradle").writeText("// C3 build.gradle change\n")
            runGit(repo, "add", "app/build.gradle")
            runGit(repo, "commit", "-q", "-m", "C3 build.gradle commit")
            val commitC3 = git.getLastCommitHash()!!
            assertNotEquals(commitC1, commitC2)
            assertNotEquals(commitC2, commitC3)

            // A sibling worktree builds C2 LATER (strictly newer savedAt & createdAt than active C1)
            // and attributes its snapshot to branch `release/strict` at headCommit = C2 (!= C3).
            Thread.sleep(25)
            val siblingWtC2 = File(tempFolder.root, "repo-same-branch-sibling-c2")
            runGit(repo, "worktree", "add", "--detach", siblingWtC2.absolutePath, commitC2)
            seedBaseline(siblingWtC2, "apk-sibling-c2", compileCommand = cmd)
            val siblingStoreC2 = CompileCacheSnapshotStore(
                TestHostBridge(siblingWtC2, compileTarget = BuildTarget.APP to cmd),
                logger,
                fixture.snapshotsDir,
            )
            val saveSiblingC2 = siblingStoreC2.saveSnapshotForSwitch(
                overrideSnapshotBranch = "release/strict",
                overrideSnapshotHeadCommit = commitC2,
            )
            assertTrue("Expected sibling C2 snapshot save to succeed: $saveSiblingC2", saveSiblingC2.isSuccess)
            val siblingC2Id = saveSiblingC2.data["snapshotId"] as String

            // 1. Active baseline is intact on `release/strict` + same target + same command:
            //    branch-level fuzzy matching MUST be disabled even though sibling C2 has a newer savedAt!
            val eligibleDuringPull = fixture.store.findAutoRecoveryCandidates(
                BuildTarget.APP,
                cmd,
                filterByActiveBaseline = true,
            )
            assertTrue(
                "Intact same-branch baseline must disable branch-fuzzy matching regardless of sibling savedAt, got: ${eligibleDuringPull.map { it.id }}",
                eligibleDuringPull.isEmpty(),
            )

            // 2. When a sibling worktree builds exact current HEAD=C3, Rule 1 (exact HEAD match) MUST accept it!
            val siblingWtC3 = File(tempFolder.root, "repo-same-branch-sibling-c3")
            runGit(repo, "worktree", "add", "--detach", siblingWtC3.absolutePath, commitC3)
            seedBaseline(siblingWtC3, "apk-sibling-c3", compileCommand = cmd)
            val siblingStoreC3 = CompileCacheSnapshotStore(
                TestHostBridge(siblingWtC3, compileTarget = BuildTarget.APP to cmd),
                logger,
                fixture.snapshotsDir,
            )
            val saveSiblingC3 = siblingStoreC3.saveSnapshot(null)
            assertTrue("Expected sibling C3 snapshot save to succeed: $saveSiblingC3", saveSiblingC3.isSuccess)
            val siblingC3Id = saveSiblingC3.data["snapshotId"] as String

            val eligibleWithHead = fixture.store.findAutoRecoveryCandidates(
                BuildTarget.APP,
                cmd,
                filterByActiveBaseline = true,
            )
            assertEquals(
                "Only exact currentHead match should be eligible while active baseline is intact on same branch",
                listOf(siblingC3Id),
                eligibleWithHead.map { it.id },
            )

            // 3. When active baseline is broken (complete_flag deleted), branch-level fuzzy match IS re-enabled
            //    so both exact HEAD (C3) and same-branch (C2) candidates become eligible in priority order!
            File(fixture.pathManager.compileContextDbDir, "complete_flag").delete()
            val eligibleWhenBroken = fixture.store.findAutoRecoveryCandidates(
                BuildTarget.APP,
                cmd,
                filterByActiveBaseline = true,
            )
            assertEquals(listOf(siblingC3Id, siblingC2Id), eligibleWhenBroken.map { it.id })

            // 4. Cross-branch switch (active baseline intact on `main`, checkout switched to `release/strict`):
            //    branch-level fuzzy match IS re-enabled even without an exact HEAD match!
            assertTrue(fixture.store.dropSnapshot(siblingC3Id).isSuccess)
            runGit(repo, "checkout", "-q", "main")
            seedBaseline(repo, "apk-main-intact", compileCommand = cmd)
            assertTrue(fixture.reload())
            runGit(repo, "checkout", "-q", "release/strict")
            val eligibleOnBranchSwitch = fixture.store.findAutoRecoveryCandidates(
                BuildTarget.APP,
                cmd,
                filterByActiveBaseline = true,
            )
            assertEquals(
                "Branch switch must enable same-branch fuzzy matching",
                listOf(siblingC2Id),
                eligibleOnBranchSwitch.map { it.id },
            )
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `preprocess clears stale isBuildFileChanged after build file is reverted`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        try {
            JuggSettings.cacheBackupOnCompileCommandChange = JuggSettings.CACHE_BACKUP_NEVER
            val cmd = "./gradlew :app:assembleDebug"
            val fixture = createBranchSwitchFixture("repo-stale-build-flag", cmd)

            // Run 1: modify app/build.gradle and decline build-change incremental compile so isBuildFileChanged = true.
            val buildGradle = File(fixture.repo, "app/build.gradle")
            val originalContent = buildGradle.readText()
            buildGradle.writeText("$originalContent\n// modified\n")
            val buildChangedFile = fixture.fileChangesHandler.filter(listOf(buildGradle))
            fixture.deployFileManager.addChangedFile(buildChangedFile)

            class CompileDispatched(val isGradle: Boolean) : RuntimeException()
            var dispatchedGradle: Boolean? = null
            val options = createTestCompileOptions(fixture.repo, fixture.pathManager, cmd)
            val uiHandler = object : CompileUiHandler by CompileUiHandler.DEFAULT {
                override val isRpcMode: Boolean = true
                override fun confirmBuildChanges(changedBuildFiles: List<Pair<File, File?>>) =
                    com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult.FALLBACK
                override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                    dispatchedGradle = isGradleCompile
                    throw CompileDispatched(isGradleCompile)
                }
            }
            try {
                fixture.compilerHelper.compile(options, uiHandler)
            } catch (_: CompileDispatched) {
                // Stop after preprocess decides Gradle vs incremental compile.
            }
            assertEquals("Expected Gradle fallback when app/build.gradle is changed", true, dispatchedGradle)
            assertTrue("Expected isBuildFileChanged to be set by Run 1", fixture.stateManager.isBuildFileChanged)

            // Revert app/build.gradle and edit a normal Kotlin file before Run 2.
            buildGradle.writeText(originalContent)
            fixture.deployFileManager.removeChangedFile(listOf(buildGradle))
            val mainKt = File(fixture.repo, "app/src/main/java/com/demo/Main.kt")
            mainKt.writeText("package com.demo\nclass Main { fun edited() = 1 }\n")
            fixture.deployFileManager.addChangedFile(fixture.fileChangesHandler.filter(listOf(mainKt)))

            dispatchedGradle = null
            try {
                fixture.compilerHelper.compile(options, uiHandler)
            } catch (_: CompileDispatched) {
                // Stop after preprocess decides Gradle vs incremental compile.
            }
            assertEquals("Run 2 must dispatch incremental compile after build.gradle revert", false, dispatchedGradle)
            assertFalse("Stale isBuildFileChanged flag must be cleared", fixture.stateManager.isBuildFileChanged)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
        }
    }

    @Test
    fun `linked worktree saves under main repo projectKey while keeping originating projectDir, shares list and quotas, and survives worktree removal`() {
        JuggSettings.maxCacheSnapshotsPerProject = 2
        val mainRepo = initGitRepo("habao-android")
        val snapshotsDir = tempFolder.newFolder("wt-penetrate-snapshots")
        val mainStore = CompileCacheSnapshotStore(TestHostBridge(mainRepo), logger, snapshotsDir)

        val wtGulper = File(tempFolder.root, "gulper")
        runGit(mainRepo, "worktree", "add", "-b", "orca/gulper", wtGulper.absolutePath)
        seedBaseline(wtGulper, "apk-gulper-v1")
        val wtGulperStore = CompileCacheSnapshotStore(TestHostBridge(wtGulper), logger, snapshotsDir)

        val saveFromWt = wtGulperStore.saveSnapshot("shared-base")
        assertTrue("Expected save from worktree to succeed: $saveFromWt", saveFromWt.isSuccess)
        val snap1Id = saveFromWt.data["snapshotId"] as String

        // Physical directory and index projectKey must match main repo's own projectKey byte-for-byte.
        val expectedMainKey = CompileCacheSnapshotStore.computeProjectKey(
            mainRepo.canonicalFile,
            GitManager.createGitManagerAndTrySearchParent(mainRepo) as GitManager,
        )
        val topDirs = snapshotsDir.listFiles()!!.filter { it.isDirectory && it.name !in setOf(".staging", "in_use") }
        assertEquals(1, topDirs.size)
        assertTrue(
            "Expected snapshot projectKey dir to start with habao-android_, got ${topDirs[0].name}",
            topDirs[0].name.startsWith("habao-android_"),
        )
        assertEquals(expectedMainKey, topDirs[0].name)

        // Main repo `cache list` (all = false and all = true) sees the worktree snapshot and counts it in project quotas.
        val mainList1 = mainStore.listSnapshots(all = false)
        assertTrue(mainList1.isSuccess)
        assertEquals(1, mainList1.data["count"])
        @Suppress("UNCHECKED_CAST")
        val quotasFalse = mainList1.data["quotas"] as Map<String, Any?>
        assertEquals(1, quotasFalse["projectSnapshotCount"])
        @Suppress("UNCHECKED_CAST")
        val quotasTrue = mainStore.listSnapshots(all = true).data["quotas"] as Map<String, Any?>
        assertEquals(1, quotasTrue["projectSnapshotCount"])
        @Suppress("UNCHECKED_CAST")
        val items1 = mainList1.data["snapshots"] as List<Map<String, Any?>>
        assertEquals(snap1Id, items1[0]["id"])
        assertEquals(wtGulper.canonicalFile.path, items1[0]["projectDir"])
        assertEquals(true, items1[0]["projectExists"])

        val managed1 = mainStore.loadManagedInventory()
        assertEquals(1, managed1.snapshots.size)
        assertTrue("Worktree snapshot must belong to current project in IDE inventory", managed1.snapshots[0].isCurrentProject)
        assertEquals(wtGulper.canonicalFile.path, managed1.snapshots[0].projectDir)

        // Saving the same named slot from main repo replaces the worktree's named slot instead of creating a duplicate.
        seedBaseline(mainRepo, "apk-main-v2")
        val saveSameNamedFromMain = mainStore.saveSnapshot("shared-base")
        assertTrue(saveSameNamedFromMain.isSuccess)
        assertEquals(snap1Id, saveSameNamedFromMain.data["replacedSnapshotId"])
        val snap2Id = saveSameNamedFromMain.data["snapshotId"] as String
        assertEquals(1, mainStore.listSnapshots(all = false).data["count"])

        // Fill quota (2/2) from gulper default slot, then save from a second worktree to verify shared LRU eviction.
        Thread.sleep(15)
        val saveWtDefault = wtGulperStore.saveSnapshot(null)
        assertTrue(saveWtDefault.isSuccess)
        assertEquals(2, mainStore.listSnapshots(all = false).data["count"])

        Thread.sleep(15)
        val wtTemp = File(tempFolder.root, "temp-wt")
        runGit(mainRepo, "worktree", "add", "-b", "orca/temp", wtTemp.absolutePath)
        seedBaseline(wtTemp, "apk-temp-wt")
        val wtTempStore = CompileCacheSnapshotStore(TestHostBridge(wtTemp), logger, snapshotsDir)
        val saveTempWt = wtTempStore.saveSnapshot(null)
        assertTrue(saveTempWt.isSuccess)
        val tempSnapId = saveTempWt.data["snapshotId"] as String
        assertEquals(listOf(snap2Id), saveTempWt.data["evictedSnapshotIds"])
        assertEquals(2, mainStore.listSnapshots(all = false).data["count"])

        // Remove temporary worktree; its snapshot must NOT become an invisible/unrestorable orphan in main repo.
        deployFileManagers.forEach { runCatching { it.dispose() } }
        runGit(mainRepo, "worktree", "remove", "--force", wtTemp.absolutePath)
        assertFalse(wtTemp.exists())

        val mainListAfterRemove = mainStore.listSnapshots(all = false)
        assertEquals(2, mainListAfterRemove.data["count"])
        @Suppress("UNCHECKED_CAST")
        val itemsAfterRemove = mainListAfterRemove.data["snapshots"] as List<Map<String, Any?>>
        val removedItem = itemsAfterRemove.first { it["id"] == tempSnapId }
        assertEquals(false, removedItem["projectExists"])

        val restoreDeletedWtSnap = mainStore.restoreSnapshot(id = tempSnapId)
        assertTrue("Snapshot from removed worktree must remain restorable in main repo: $restoreDeletedWtSnap", restoreDeletedWtSnap.isSuccess)
    }

    @Test
    fun `nested monorepo subproject worktrees and bare-repo worktrees unify snapshot projectKey`() {
        val snapshotsDir = tempFolder.newFolder("subproject-and-bare-snapshots")

        // 1. Nested Gradle subprojects inside a monorepo + linked worktree (without colliding unrelated subprojects).
        val monoMain = tempFolder.newFolder("mono-root")
        val mainSubApp = File(monoMain, "apps/habao-client").apply { mkdirs() }
        val mainOtherApp = File(monoMain, "apps/habao-admin").apply { mkdirs() }
        for (subDir in listOf(mainSubApp, mainOtherApp)) {
            File(subDir, "settings.gradle").writeText("include ':app'\n")
            File(subDir, "app/build.gradle").apply { parentFile.mkdirs(); writeText("// subapp\n") }
            File(subDir, "app/src/main/java/com/demo/Main.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Main\n")
            }
        }
        runGit(monoMain, "init", "-b", "main")
        runGit(monoMain, "config", "user.email", "test@jugg.dev")
        runGit(monoMain, "config", "user.name", "Jugg Test")
        runGit(monoMain, "add", ".")
        runGit(monoMain, "commit", "-q", "-m", "Init monorepo")

        val monoWt = File(tempFolder.root, "mono-wt-gulper")
        runGit(monoMain, "worktree", "add", "-b", "feat/sub", monoWt.absolutePath)
        val wtSubApp = File(monoWt, "apps/habao-client")
        seedBaseline(wtSubApp, "apk-subapp")

        val wtSubStore = CompileCacheSnapshotStore(TestHostBridge(wtSubApp), logger, snapshotsDir)
        val mainSubStore = CompileCacheSnapshotStore(TestHostBridge(mainSubApp), logger, snapshotsDir)
        val mainOtherStore = CompileCacheSnapshotStore(TestHostBridge(mainOtherApp), logger, snapshotsDir)
        val savedSub = wtSubStore.saveSnapshot("mono-snap")
        assertTrue("Expected monorepo worktree save to succeed: $savedSub", savedSub.isSuccess)

        val expectedSubKey = CompileCacheSnapshotStore.computeProjectKey(
            mainSubApp.canonicalFile,
            GitManager.createGitManagerAndTrySearchParent(mainSubApp) as GitManager,
        )
        val subTopDirs = snapshotsDir.listFiles()!!.filter { it.isDirectory && it.name !in setOf(".staging", "in_use") }
        assertEquals(1, subTopDirs.size)
        assertTrue(
            "Expected subproject name habao-client_ in projectKey, got ${subTopDirs[0].name}",
            subTopDirs[0].name.startsWith("habao-client_"),
        )
        assertEquals(expectedSubKey, subTopDirs[0].name)
        assertEquals(1, mainSubStore.listSnapshots(all = false).data["count"])
        assertEquals("Unrelated sibling subproject must not collide with habao-client", 0, mainOtherStore.listSnapshots(all = false).data["count"])
        assertTrue(mainSubStore.restoreSnapshot(name = "mono-snap").isSuccess)

        // 2. Bare repository with two linked worktrees (no main working tree on disk).
        val bareDir = File(tempFolder.root, "habao-bare.git")
        runGit(monoMain, "clone", "--bare", "-q", monoMain.absolutePath, bareDir.absolutePath)
        val bareWt1 = File(tempFolder.root, "bare-wt-alpha")
        val bareWt2 = File(tempFolder.root, "bare-wt-beta")
        runGit(bareDir, "worktree", "add", "-b", "bare/alpha", bareWt1.absolutePath, "main")
        runGit(bareDir, "worktree", "add", "-b", "bare/beta", bareWt2.absolutePath, "main")

        val bareSnapshotsDir = tempFolder.newFolder("bare-only-snapshots")
        val bareApp1 = File(bareWt1, "apps/habao-client")
        val bareApp2 = File(bareWt2, "apps/habao-client")
        val bareOtherApp2 = File(bareWt2, "apps/habao-admin")
        seedBaseline(bareApp1, "apk-bare-1")
        val bareStore1 = CompileCacheSnapshotStore(TestHostBridge(bareApp1), logger, bareSnapshotsDir)
        val bareStore2 = CompileCacheSnapshotStore(TestHostBridge(bareApp2), logger, bareSnapshotsDir)
        val bareOtherStore2 = CompileCacheSnapshotStore(TestHostBridge(bareOtherApp2), logger, bareSnapshotsDir)

        val savedBare = bareStore1.saveSnapshot("bare-shared")
        assertTrue("Expected bare worktree save to succeed: $savedBare", savedBare.isSuccess)
        assertEquals(1, bareStore2.listSnapshots(all = false).data["count"])
        assertEquals(0, bareOtherStore2.listSnapshots(all = false).data["count"])

        deployFileManagers.forEach { runCatching { it.dispose() } }
        runGit(bareDir, "worktree", "remove", "--force", bareWt1.absolutePath)
        assertEquals(1, bareStore2.listSnapshots(all = false).data["count"])
        assertTrue(bareStore2.restoreSnapshot(name = "bare-shared").isSuccess)

        // 3. Google .repo/projects/<rel>.git linked worktree unifies with .repo main checkout,
        //    whereas standalone `repo --reference` workspace keeps isolated projectKey/quotas and shares read-only.
        JuggSettings.maxCacheSnapshotsPerProject = 1
        val repoSnapshotsDir = tempFolder.newFolder("google-repo-snapshots")
        fun createGoogleRepoCheckout(wsName: String, referenceWs: File? = null): File {
            val ws = tempFolder.newFolder(wsName)
            val projectGitDir = File(ws, ".repo/projects/android.git").apply { mkdirs() }
            val projectDir = File(ws, "android").apply { mkdirs() }
            File(projectDir, "settings.gradle").writeText("include ':app'\n")
            File(projectDir, "app/build.gradle").apply { parentFile.mkdirs(); writeText("// android\n") }
            File(projectDir, "app/src/main/java/com/demo/Main.kt").apply {
                parentFile.mkdirs()
                writeText("package com.demo\nclass Main\n")
            }
            runGit(projectDir, "init", "-b", "main", "--separate-git-dir", projectGitDir.absolutePath)
            runGit(projectDir, "config", "user.email", "test@jugg.dev")
            runGit(projectDir, "config", "user.name", "Jugg Test")
            runGit(projectDir, "config", "remote.origin.url", "https://example.com/team/android")
            runGit(projectDir, "config", "remote.origin.projectname", "team/android")
            if (referenceWs != null) {
                val manifestsGitDir = File(ws, ".repo/manifests.git").apply { mkdirs() }
                File(manifestsGitDir, "config").writeText(
                    "[core]\n\trepositoryformatversion = 0\n[repo]\n\treference = ${referenceWs.canonicalPath}\n",
                    Charsets.UTF_8,
                )
                val alternatesFile = File(projectGitDir, "objects/info/alternates")
                alternatesFile.parentFile.mkdirs()
                alternatesFile.writeText(File(referenceWs, ".repo/projects/android.git/objects").canonicalPath + "\n", Charsets.UTF_8)
                runGit(projectDir, "fetch", "-q", File(referenceWs, "android").absolutePath, "main")
                runGit(projectDir, "reset", "-q", "--hard", "FETCH_HEAD")
            } else {
                runGit(projectDir, "add", ".")
                runGit(projectDir, "commit", "-q", "-m", "Init google repo project")
            }
            return ws
        }

        val mainWs = createGoogleRepoCheckout("google-repo-main")
        val mainAndroid = File(mainWs, "android")
        val nativeRepoWt = File(tempFolder.root, "google-repo-linked-wt")
        runGit(mainAndroid, "worktree", "add", "-b", "feat/repo-wt", nativeRepoWt.absolutePath)
        assertTrue(GitManager(nativeRepoWt).isLinkedWorktree)

        val refWs = createGoogleRepoCheckout("google-repo-ref", referenceWs = mainWs)
        val refAndroid = File(refWs, "android")
        assertTrue(GitManager(refAndroid).isRepoReferenceWorktree)
        assertFalse(GitManager(refAndroid).isLinkedWorktree)

        seedBaseline(nativeRepoWt, "apk-repo-wt")
        val mainRepoStore = CompileCacheSnapshotStore(TestHostBridge(mainAndroid), logger, repoSnapshotsDir)
        val nativeRepoWtStore = CompileCacheSnapshotStore(TestHostBridge(nativeRepoWt), logger, repoSnapshotsDir)
        val refRepoStore = CompileCacheSnapshotStore(TestHostBridge(refAndroid), logger, repoSnapshotsDir)

        val savedFromRepoWt = nativeRepoWtStore.saveSnapshot("repo-shared")
        assertTrue(savedFromRepoWt.isSuccess)
        val repoWtSnapId = savedFromRepoWt.data["snapshotId"] as String
        assertEquals("Linked worktree inside .repo must appear in .repo main checkout list", 1, mainRepoStore.listSnapshots(all = false).data["count"])

        // Standalone `repo --reference` workspace must NOT include upstream .repo snapshots in its own project list or quota pool.
        val refListBefore = refRepoStore.listSnapshots(all = false)
        assertEquals(0, refListBefore.data["count"])
        @Suppress("UNCHECKED_CAST")
        assertEquals(0, (refListBefore.data["quotas"] as Map<String, Any?>)["projectSnapshotCount"])
        assertFalse(refRepoStore.loadManagedInventory().snapshots.single().isCurrentProject)

        // Read-only cross-repo restore still finds upstream .repo snapshot before refAndroid saves its own.
        val borrowedRestore = refRepoStore.restoreSnapshot(name = "repo-shared")
        assertTrue("Expected repo --reference workspace to borrow upstream snapshot read-only: $borrowedRestore", borrowedRestore.isSuccess)
        assertEquals(repoWtSnapId, borrowedRestore.data["snapshotId"])

        // Saving in refAndroid with maxCacheSnapshotsPerProject = 1 must NOT evict or overwrite upstream .repo's snapshot,
        // and subsequent restore in refAndroid must prefer its own family snapshot over upstream repo --reference.
        seedBaseline(refAndroid, "apk-repo-ref-own")
        val savedFromRef = refRepoStore.saveSnapshot("repo-shared")
        assertTrue(savedFromRef.isSuccess)
        val refOwnSnapId = savedFromRef.data["snapshotId"] as String
        assertNotEquals(repoWtSnapId, refOwnSnapId)
        assertEquals(emptyList<String>(), savedFromRef.data["evictedSnapshotIds"])
        assertNull(savedFromRef.data["replacedSnapshotId"])
        assertEquals(1, mainRepoStore.listSnapshots(all = false).data["count"])
        assertEquals(1, refRepoStore.listSnapshots(all = false).data["count"])

        val preferOwnRestore = refRepoStore.restoreSnapshot(name = "repo-shared")
        assertTrue(preferOwnRestore.isSuccess)
        assertEquals("Own family snapshot must win over external repo --reference snapshot", refOwnSnapId, preferOwnRestore.data["snapshotId"])
    }

    @Test
    fun `legacy per-worktree projectKey snapshots remain visible in main repo list and migrate to main projectKey on resave`() {
        val mainRepo = initGitRepo("habao-legacy-main")
        val wtDir = File(tempFolder.root, "gulper-legacy")
        runGit(mainRepo, "worktree", "add", "-b", "orca/legacy", wtDir.absolutePath)
        seedBaseline(wtDir, "apk-legacy-v1")

        val snapshotsDir = tempFolder.newFolder("legacy-compat-snapshots")
        val wtStore = CompileCacheSnapshotStore(TestHostBridge(wtDir), logger, snapshotsDir)
        val mainStore = CompileCacheSnapshotStore(TestHostBridge(mainRepo), logger, snapshotsDir)

        // Save a snapshot first, then rewrite its index entry & folder to the legacy per-worktree projectKey ("gulper-legacy_<hash>").
        val initialSave = wtStore.saveSnapshot("legacy-slot")
        assertTrue(initialSave.isSuccess)
        val oldSnapId = initialSave.data["snapshotId"] as String

        val wtGit = GitManager.createGitManagerAndTrySearchParent(wtDir) as GitManager
        val legacyWtKey = run {
            val commonPath = wtGit.commonGitDir.canonicalPath
            val canonicalWt = wtDir.canonicalFile
            val hash = CompileCacheCopier.sha256String("$commonPath\n${canonicalWt.path}").take(16)
            "gulper-legacy_$hash"
        }
        val indexFile = File(snapshotsDir, "index.json")
        val gson = com.google.gson.GsonBuilder().setPrettyPrinting().create()
        val parsedIndex = gson.fromJson(indexFile.readText(Charsets.UTF_8), SnapshotIndex::class.java)
        val origEntry = parsedIndex.snapshots.single()
        assertNotEquals("New save must already differ from legacy per-worktree key", legacyWtKey, origEntry.projectKey)

        val legacyRelDir = "$legacyWtKey/${origEntry.slotKey}/$oldSnapId"
        val origDir = File(snapshotsDir, origEntry.relativeDir)
        val legacyDir = File(snapshotsDir, legacyRelDir).apply { parentFile.mkdirs() }
        assertTrue(origDir.renameTo(legacyDir))
        origDir.parentFile?.delete()
        origDir.parentFile?.parentFile?.delete()

        val legacyIndex = parsedIndex.copy(
            snapshots = listOf(origEntry.copy(projectKey = legacyWtKey, relativeDir = legacyRelDir)),
        )
        indexFile.writeText(gson.toJson(legacyIndex), Charsets.UTF_8)

        // Main repo `cache list` (all = false) and IDE inventory must see the legacy worktree snapshot read-only.
        val mainListed = mainStore.listSnapshots(all = false)
        assertEquals("Main repo list must include surviving sibling worktree legacy snapshots", 1, mainListed.data["count"])
        assertTrue(mainStore.loadManagedInventory().snapshots.single().isCurrentProject)
        assertTrue(mainStore.restoreSnapshot(name = "legacy-slot").isSuccess)

        // Re-saving the same slot with identical baseline content must NOT short-circuit as unchanged:
        // it must migrate storage to main projectKey and clean legacy dir.
        val resaved = wtStore.saveSnapshot("legacy-slot")
        assertTrue(resaved.isSuccess)
        assertEquals("saved", resaved.outcome)
        val newIndex = gson.fromJson(indexFile.readText(Charsets.UTF_8), SnapshotIndex::class.java)
        assertEquals(1, newIndex.snapshots.size)
        assertTrue(newIndex.snapshots.single().projectKey.startsWith("habao-legacy-main_"))
        assertFalse("Legacy per-worktree snapshot directory should be cleaned after slot migration", legacyDir.exists())

        // Multi-entry legacy slot migration under an active MVCC reader lease:
        // create a second worktree, stage two duplicate legacy entries in the same named slot, hold a reader lease on one,
        // and verify resave consolidates to primaryProjectKey, deletes the unlocked legacy dir, and defers the in-use one.
        val headCommit = (GitManager.createGitManagerAndTrySearchParent(mainRepo) as GitManager).getLastCommitHash()!!
        val wt2Dir = File(tempFolder.root, "gulper-legacy-2")
        runGit(mainRepo, "worktree", "add", "--detach", wt2Dir.absolutePath, headCommit)
        seedBaseline(wt2Dir, "apk-legacy-v2")
        val wt2Store = CompileCacheSnapshotStore(TestHostBridge(wt2Dir), logger, snapshotsDir)
        val wt2Git = GitManager.createGitManagerAndTrySearchParent(wt2Dir) as GitManager
        val legacyWt2Key = CompileCacheSnapshotStore.computeDirectoryProjectKey(wt2Dir.canonicalFile, wt2Git.commonGitDir)

        val saveMultiBase1 = wtStore.saveSnapshot("multi-legacy-slot")
        assertTrue(saveMultiBase1.isSuccess)
        val base1Entry = gson.fromJson(indexFile.readText(Charsets.UTF_8), SnapshotIndex::class.java)
            .snapshots.first { it.id == saveMultiBase1.data["snapshotId"] }
        val multiLegacyRel1 = "$legacyWtKey/${base1Entry.slotKey}/${base1Entry.id}"
        val multiLegacyDir1 = File(snapshotsDir, multiLegacyRel1).apply { parentFile.mkdirs() }
        assertTrue(File(snapshotsDir, base1Entry.relativeDir).renameTo(multiLegacyDir1))

        Thread.sleep(15)
        val saveMultiBase2 = wt2Store.saveSnapshot("multi-legacy-slot")
        assertTrue(saveMultiBase2.isSuccess)
        val afterBase2Index = gson.fromJson(indexFile.readText(Charsets.UTF_8), SnapshotIndex::class.java)
        val base2Entry = afterBase2Index.snapshots.first { it.id == saveMultiBase2.data["snapshotId"] }
        val multiLegacyRel2 = "$legacyWt2Key/${base2Entry.slotKey}/${base2Entry.id}"
        val multiLegacyDir2 = File(snapshotsDir, multiLegacyRel2).apply { parentFile.mkdirs() }
        assertTrue(File(snapshotsDir, base2Entry.relativeDir).renameTo(multiLegacyDir2))

        val twoLegacyIndex = afterBase2Index.copy(
            snapshots = afterBase2Index.snapshots.filterNot { it.slotKey == base2Entry.slotKey } + listOf(
                base1Entry.copy(projectKey = legacyWtKey, relativeDir = multiLegacyRel1),
                base2Entry.copy(projectKey = legacyWt2Key, relativeDir = multiLegacyRel2),
            ),
            pendingCleanup = emptyList(),
            pendingCleanupSizes = emptyMap(),
        )
        indexFile.writeText(gson.toJson(twoLegacyIndex), Charsets.UTF_8)

        val readerEntered = java.util.concurrent.CountDownLatch(1)
        val releaseReader = java.util.concurrent.CountDownLatch(1)
        val blockingReaderHost = object : ICompileCacheHostBridge by TestHostBridge(wt2Dir) {
            override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
                readerEntered.countDown()
                assertTrue(releaseReader.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return true
            }
        }
        val blockingReaderStore = CompileCacheSnapshotStore(blockingReaderHost, logger, snapshotsDir)
        var readerOutcome: CacheOperationResult? = null
        val readerThread = Thread {
            readerOutcome = blockingReaderStore.restoreSnapshot(id = base2Entry.id)
        }.apply { start() }
        assertTrue(readerEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // Resave the slot from sibling wtStore while base2Entry's legacy snapshot is actively held by readerThread on wt2Dir.
        val migratedMulti = wtStore.saveSnapshot("multi-legacy-slot")
        assertTrue("Multi-legacy MVCC migration save should succeed: $migratedMulti", migratedMulti.isSuccess)
        assertEquals("saved", migratedMulti.outcome)
        assertFalse("Unlocked legacy entry dir must be deleted immediately", multiLegacyDir1.exists())
        assertTrue("In-use legacy entry dir must stay intact while reader holds lease", multiLegacyDir2.isDirectory)

        val duringHoldIndex = gson.fromJson(indexFile.readText(Charsets.UTF_8), SnapshotIndex::class.java)
        val migratedSlotEntries = duringHoldIndex.snapshots.filter { it.slotKey == base2Entry.slotKey }
        assertEquals(1, migratedSlotEntries.size)
        assertTrue(migratedSlotEntries.single().projectKey.startsWith("habao-legacy-main_"))
        assertTrue(multiLegacyRel2 in duringHoldIndex.pendingCleanup)
        assertEquals(base2Entry.logicalSizeBytes, duringHoldIndex.pendingCleanupSizes[multiLegacyRel2])

        releaseReader.countDown()
        readerThread.join(5000)
        assertTrue("Concurrent reader restore must succeed: $readerOutcome", readerOutcome?.isSuccess == true)

        seedBaseline(wtDir, "apk-legacy-v3")
        assertTrue(wtStore.saveSnapshot("multi-legacy-slot").isSuccess)
        assertFalse("Deferred legacy dir must be reaped once reader lease closes", multiLegacyDir2.exists())
    }

    private inner class TestHostBridge(
        projectDir: File,
        private val compileTarget: Pair<BuildTarget, String>? = null,
    ) : ICompileCacheHostBridge {
        override val pathManager = JuggPathManager(projectDir)
        override fun currentCompileTarget(): Pair<BuildTarget, String>? = compileTarget
        private val fileChangesHandler = FileChangesHandler(projectDir, pathManager.juggRootDir, logger)
        override val deployHistoryManager: IDeployHistoryManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        private val taskRunner = TaskRunnerManager(
            logger, mock(IDeployStateManager::class.java), mock(JuggServer::class.java),
            object : IHostTaskExecutor {
                override val isOnEdt = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager, "standalone", "test", scope,
        )
        override val deployFileManager = DeployFileManager(pathManager, taskRunner, logger).also { deployFileManagers += it }

        override fun isCompiling(): Boolean = false
        override fun <T : Any> tryWithProjectWriteLocked(command: String, claimRuntimeOwner: Boolean, action: () -> T): T? {
            return taskRunner.tryRunProjectWriteLocked(command, claimRuntimeOwner, action)
        }
        override fun reloadAfterCacheImport(forcedRecompileRelativePaths: Set<String>): Boolean {
            return deployHistoryManager.tryGetContextRecoverInfoFromDb(isOnInit = true) != null
        }
        override fun clearRuntimeStateAfterCacheRollback() {
            deployFileManager.init(emptyList(), emptyList(), null)
        }
    }
}
