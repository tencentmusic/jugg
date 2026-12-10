package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.compiler.JuggCompiler
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.RecompileFiles
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.JuggDeployState
import com.sickworm.intellij.jugg.deploy.JuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.compiler.ui.BuildChangesConfirmResult
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.CompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationGenerator
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.project.runtime.toCompileOptions
import com.sickworm.intellij.jugg.project.info.ExternalBuildInfo
import com.sickworm.intellij.jugg.project.info.ExternalBuildInputDir
import com.sickworm.intellij.jugg.project.info.ExternalBuildInputFilterRule
import com.sickworm.intellij.jugg.project.info.ExternalBuildType
import com.sickworm.intellij.jugg.project.info.GradleProjectModelSource
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.server.JuggServer
import org.apache.log4j.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class JuggCompileHelperTest {
    @get:Rule
    val settingsFileRule = com.sickworm.intellij.jugg.mock.SettingsFileRule()

    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    companion object {
        private const val DIRECT_RUN_FALLBACK_HINT = "Running again without changing any files will fall back to a Gradle build."
        private const val EMPTY_COMPILE_NOTIFICATION = "Compiling 0 files..."
        private const val NO_FILE_CHANGES_FALLBACK = "No file changes. will fallback to gradle compile."
        private const val NO_FILE_CHANGES_DRY_DEPLOY = "No file changes, dry deploy once."
        private const val TOO_MANY_FILES_FALLBACK = "Compile files too much"

        @BeforeClass
        @JvmStatic
        fun initTestEnv() {
            TestGlobal.init()
            JuggLogger.register("/tmp/jugg-test", JuggPathManager(TestGlobal.projectInfo.projectRoot).logDir)
        }
    }

    @Test
    fun replacingCompilerDisposesRegisteredChildren() {
        val fixture = createFixture()
        val oldCompiler = mock<JuggCompiler>()
        val replacement = mock<JuggCompiler>()
        val childDisposed = AtomicBoolean()
        Disposer.register(oldCompiler, Disposable { childDisposed.set(true) })

        try {
            fixture.helper.juggCompiler = oldCompiler
            fixture.helper.juggCompiler = replacement

            assertTrue(childDisposed.get())
        } finally {
            Disposer.dispose(oldCompiler)
            fixture.helper.close()
        }
    }

    @Test
    fun closingHelperDisposesRegisteredCompilerChildren() {
        val fixture = createFixture()
        val compiler = mock<JuggCompiler>()
        val childDisposed = AtomicBoolean()
        Disposer.register(compiler, Disposable { childDisposed.set(true) })

        try {
            fixture.helper.juggCompiler = compiler
            fixture.helper.close()

            assertTrue(childDisposed.get())
        } finally {
            Disposer.dispose(compiler)
        }
    }

    @Test
    fun checkingFallbackAgainstSnapshotDoesNotRefreshDeployState() {
        val fixture = createFixture()

        assertEquals(null, fixture.helper.checkFallback(JuggDeployState.READY))

        verify(fixture.deployStateManager, never()).updateDeployState()
    }

    @Test
    fun checkingFallbackAgainstSnapshotPrefersMissingGradleBaseline() {
        val fixture = createFixture()
        whenever(fixture.deployHistoryManager.hasBeenFullCompiled).thenReturn(false)
        whenever(fixture.gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable).thenReturn(false)
        val deployState = JuggDeployState.READY.copy(
            state = JuggDeployState.State.READY_FULL_COMPILE,
            msg = "not gradle compile yet",
        )

        assertEquals("not gradle compile yet", fixture.helper.checkFallback(deployState))

        verify(fixture.deployStateManager, never()).updateDeployState()
    }

    @Test
    fun preprocessIncrementalCompile_noFileChanges_checksGitHeadBeforeAsyncGitCheck() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)

        invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        verify(fixture.gitFileChangesDetector).refreshFileChangesIfHeadChanged()
        verify(fixture.gitChangeChecker).checkUndetectedFilesAsync(any())
        verify(fixture.gitChangeChecker, never()).checkUndetectedFiles(any())
    }

    @Test
    fun preprocessIncrementalCompile_explicitSerial_usesTargetDeviceState() {
        val fixture = createFixture()
        val targetDevice: IDevice = mock()
        whenever(fixture.uiHandler.targetDeviceSerial).thenReturn("serial-b")
        whenever(fixture.deployTargetManager.getTargetDevices("serial-b")).thenReturn(listOf(targetDevice))
        whenever(fixture.deployStateManager.updateDeployState(targetDevice)).thenReturn(JuggDeployState.READY)
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)

        assertEquals(null, invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler))

        verify(fixture.deployStateManager, org.mockito.Mockito.times(2)).updateDeployState(targetDevice)
        verify(fixture.deployStateManager, never()).updateDeployState()
    }

    @Test
    fun preprocessIncrementalCompile_compileOnlyUpdatesDeployState() {
        val fixture = createFixture()
        whenever(fixture.uiHandler.isSkipDeploy).thenReturn(true)

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertEquals(null, result)
        verify(fixture.deployStateManager, org.mockito.Mockito.times(2)).updateDeployState()
    }

    @Test
    fun preprocessIncrementalCompile_compileOnlyBuildFileChanged_forcesGradleFallback() {
        val fixture = createFixture()
        val buildFile = temporaryFolder.newFile("build.gradle")
        val changedFile = ChangedFile(
            CompileFile.Type.BuildFile,
            buildFile,
            buildFile.parentFile,
            ModuleInfo.virtualModule,
        )
        whenever(fixture.uiHandler.isSkipDeploy).thenReturn(true)
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(changedFile))
        whenever(fixture.dependencyChangeManager.changeStatus).thenReturn(
            IDependencyChangeManager.ChangeStatus.REBUILD,
        )
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY,
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "build.gradle changed",
            ),
        )

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("build.gradle changed", result.failedReason)
        verify(fixture.deployStateManager, org.mockito.Mockito.times(2)).updateDeployState()
    }

    @Test
    fun preprocessIncrementalCompile_compileOnlyLastGradleFailure_forcesGradleFallback() {
        val fixture = createFixture()
        whenever(fixture.uiHandler.isSkipDeploy).thenReturn(true)
        whenever(fixture.deployHistoryManager.isLastFullCompileFailed).thenReturn(true)
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "last gradle compile not success",
            ),
        )

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("last gradle compile not success", result.failedReason)
        verify(fixture.deployStateManager, org.mockito.Mockito.times(2)).updateDeployState()
    }

    @Test
    fun preprocessIncrementalCompile_gitHeadRefreshFailure_forcesGradleFallback() {
        val fixture = createFixture()
        whenever(fixture.gitFileChangesDetector.refreshFileChangesIfHeadChanged())
            .thenReturn(GitFileChangesDetector.GitRefreshResult.FAILED)

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("Git HEAD changed but file refresh failed", result.failedReason)
        verify(fixture.gitChangeChecker, never()).checkUndetectedFilesAsync(any())
    }

    @Test
    fun incrementalCompile_noFileChanges_firstRun_notifiesEmptyCompileAndDeploysDirectly() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertTrue(result.isSuccess)
        verify(fixture.uiHandler).notifyByBalloon(EMPTY_COMPILE_NOTIFICATION)
        verify(fixture.uiHandler, never()).confirmFallbackWhenNoFileChanges()
        verify(fixture.helper.juggCompiler!!, never()).compile(any())
    }

    @Test
    fun incrementalCompile_noFileChanges_firstRun_countsCompiledUndeployedFiles() {
        val fixture = createFixture()
        val compiledFile = ChangedFile(
            CompileFile.Type.Kotlin,
            File("/tmp/jugg-test/src/MainActivity.kt"),
            File("/tmp/jugg-test"),
            ModuleInfo.virtualModule,
        ).apply { compiledTimes = 1 }
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.deployFileManager.getCompiledFiles()).thenReturn(listOf(compiledFile))
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertTrue(result.isSuccess)
        verify(fixture.uiHandler).notifyByBalloon("Compiling 1 files...")
        verify(fixture.helper.juggCompiler!!, never()).compile(any())
    }

    @Test
    fun incrementalCompile_noFileChanges_projectSwitched_deployDirectlyWithoutConfirm() {
        val fixture = createFixture()
        fixture.juggRunningTaskStatusManager.isProjectSwitchedThisRun = true
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        fixture.juggRunningTaskStatusManager.setHasRun("device-1")
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertTrue(result.isSuccess)
        verify(fixture.uiHandler).notifyByBalloon(EMPTY_COMPILE_NOTIFICATION)
        verify(fixture.uiHandler, never()).confirmFallbackWhenNoFileChanges()
    }

    @Test
    fun incrementalCompile_noFileChanges_pendingCompiledFilesForApp_fallbackToGradle() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger)
        val pendingFile = ChangedFile(
            CompileFile.Type.Kotlin,
            File("/tmp/jugg-test/src/androidTest/PendingTest.kt"),
            File("/tmp/jugg-test"),
            ModuleInfo.virtualModule,
        ).apply {
            compiledTimes = 1
        }
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.deployFileManager.getCompiledFiles()).thenReturn(listOf(pendingFile))
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.uiHandler.confirmFallbackWhenNoFileChanges()).thenReturn(ConfirmResult.POSITIVE)
        fixture.juggRunningTaskStatusManager.setHasRun("device-1")
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertFalse(result.isSuccess)
        assertFalse(result.isGradleCompile)
        assertTrue(result.isCanFallback)
        assertFalse(result.hasFileChanges)
        assertTrue(logger.messages.contains(NO_FILE_CHANGES_FALLBACK))
        assertFalse(logger.messages.contains(NO_FILE_CHANGES_DRY_DEPLOY))
        verify(fixture.uiHandler, never()).notifyByBalloon(any())
        verify(fixture.uiHandler).confirmFallbackWhenNoFileChanges()
        verify(fixture.helper.juggCompiler!!, never()).compile(any())
    }

    @Test
    fun incrementalCompile_noFileChanges_negativeConfirmation_reportsDryDeploy() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger)
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.dependencyChangeManager.changeStatus)
            .thenReturn(IDependencyChangeManager.ChangeStatus.NO_CHANGE)
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.uiHandler.confirmFallbackWhenNoFileChanges()).thenReturn(ConfirmResult.NEGATIVE)
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        whenever(fixture.pathManager.stagingDir).thenReturn(temporaryFolder.newFolder("staging"))
        whenever(fixture.fileChangesHandler.filter(emptyList())).thenReturn(emptyList())
        doReturn(RecompileFiles(emptyList(), emptyList(), JuggDeployData.forDryDeploy(emptyList())))
            .whenever(fixture.deployFileManager)
            .getRecompileFiles(any(), any(), anyOrNull(), any())
        fixture.juggRunningTaskStatusManager.setHasRun("device-1")

        val juggCompiler = mock<JuggCompiler>()
        whenever(juggCompiler.context).thenReturn(mock())
        whenever(juggCompiler.compile(any())).thenAnswer { invocation ->
            CompileResult.empty(invocation.getArgument<CompileTask>(0))
        }
        fixture.helper.juggCompiler = juggCompiler

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertTrue(result.isSuccess)
        assertFalse(result.isCanFallback)
        assertTrue(logger.messages.contains(NO_FILE_CHANGES_DRY_DEPLOY))
        assertFalse(logger.messages.contains(NO_FILE_CHANGES_FALLBACK))
        verify(fixture.uiHandler).notifyByBalloon(EMPTY_COMPILE_NOTIFICATION)
    }

    @Test
    fun incrementalCompile_noFileChanges_androidTest_deployDirectlyWithoutRecompile() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.deployFileManager.getCompiledFiles()).thenReturn(emptyList())
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(
            fixture.uiHandler,
            BuildTarget.ANDROID_TEST,
            isAndroidTestRun = true,
        )

        assertTrue(result.isSuccess)
        assertFalse(result.isGradleCompile)
        assertFalse(result.hasFileChanges)
        verify(fixture.uiHandler).notifyByBalloon(EMPTY_COMPILE_NOTIFICATION)
        verify(fixture.uiHandler, never()).confirmFallbackWhenNoFileChanges()
        verify(fixture.helper.juggCompiler!!, never()).compile(any())
    }

    @Test
    fun incrementalCompile_noFileChanges_appRunWithAndroidTestBuildTarget_showsFallbackConfirm() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        whenever(fixture.uiHandler.confirmFallbackWhenNoFileChanges()).thenReturn(ConfirmResult.POSITIVE)
        fixture.juggRunningTaskStatusManager.setHasRun("device-1")
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(fixture.uiHandler, BuildTarget.ANDROID_TEST)

        assertFalse(result.isSuccess)
        assertTrue(result.isCanFallback)
        assertFalse(result.hasFileChanges)
        verify(fixture.uiHandler).confirmFallbackWhenNoFileChanges()
        verify(fixture.helper.juggCompiler!!, never()).compile(any())
    }

    @Test
    fun incrementalCompile_noFileChanges_debugRun_deployDirectlyWithoutConfirm() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(true)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(fixture.deployFileManager.getCompiledFiles()).thenReturn(emptyList())
        whenever(fixture.deployTargetManager.getDeviceNameList()).thenReturn("device-1")
        whenever(fixture.uiHandler.isDebugRun).thenReturn(true)
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        whenever(fixture.uiHandler.confirmFallbackWhenNoFileChanges()).thenReturn(ConfirmResult.POSITIVE)
        fixture.juggRunningTaskStatusManager.setHasRun("device-1")
        fixture.helper.juggCompiler = mock<JuggCompiler>()

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertTrue(result.isSuccess)
        assertFalse(result.isGradleCompile)
        assertFalse(result.hasFileChanges)
        verify(fixture.uiHandler).notifyByBalloon(EMPTY_COMPILE_NOTIFICATION)
        verify(fixture.uiHandler, never()).confirmFallbackWhenNoFileChanges()
        verify(fixture.helper.juggCompiler!!, never()).compile(any())
    }

    @Test
    fun incrementalCompile_skipsMissingUndeployedSourceFiles() {
        val fixture = createFixture()
        val existingFile = File.createTempFile("Existing", ".kt")
        existingFile.deleteOnExit()
        val missingFile = File(existingFile.parentFile, "Missing_${System.nanoTime()}.kt")
        val existingChanged = ChangedFile(
            CompileFile.Type.Kotlin,
            existingFile,
            existingFile.parentFile,
            ModuleInfo.virtualModule,
        )
        val missingChanged = ChangedFile(
            CompileFile.Type.Kotlin,
            missingFile,
            missingFile.parentFile,
            ModuleInfo.virtualModule,
        )

        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.dependencyChangeManager.isNeedCompilation).thenReturn(false)
        whenever(fixture.dependencyChangeManager.changeStatus).thenReturn(IDependencyChangeManager.ChangeStatus.NO_CHANGE)
        whenever(fixture.deployFileManager.getUndeployedFiles()).thenReturn(listOf(existingChanged, missingChanged))
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)
        whenever(fixture.pathManager.stagingDir).thenReturn(temporaryFolder.newFolder("staging"))
        doReturn(RecompileFiles(emptyList(), emptyList(), JuggDeployData.forDryDeploy(emptyList())))
            .whenever(fixture.deployFileManager)
            .getRecompileFiles(any(), any(), anyOrNull(), any())

        val juggCompiler = mock<JuggCompiler>()
        whenever(juggCompiler.context).thenReturn(mock())
        whenever(juggCompiler.compile(any())).thenAnswer { invocation ->
            val task = invocation.getArgument<CompileTask>(0)
            CompileResult.empty(task)
        }
        fixture.helper.juggCompiler = juggCompiler

        val result = fixture.helper.incrementalCompile(fixture.uiHandler)

        assertTrue(result.isSuccess)
        verify(fixture.deployFileManager).removeChangedFile(listOf(missingFile))

        val compileTaskCaptor = argumentCaptor<CompileTask>()
        verify(juggCompiler).compile(compileTaskCaptor.capture())
        assertEquals(
            listOf(existingFile.absolutePath),
            compileTaskCaptor.firstValue.files.map { it.file.absolutePath },
        )
    }

    @Test
    fun preprocessIncrementalCompile_hasFileChanges_onlyRunAsyncGitCheck() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)

        invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        verify(fixture.gitFileChangesDetector).refreshFileChangesIfHeadChanged()
        verify(fixture.gitChangeChecker).checkUndetectedFilesAsync(any())
        verify(fixture.gitChangeChecker, never()).checkUndetectedFiles(any())
    }

    @Test
    fun preprocessIncrementalCompile_compileCommandChanged_forcesGradleFallback() {
        val fixture = createFixture()
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleRelease")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("Compile command changed", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_unsupportedExternalBuild_forcesGradleFallback() {
        val fixture = createFixture()
        val flutterRoot = temporaryFolder.newFolder("flutter")
        val dartFile = File(flutterRoot, "lib/main.dart").apply {
            parentFile.mkdirs()
            writeText("void main() {}")
        }
        val module = ModuleInfo.virtualModule.copy(externalBuildInfos = listOf(
            ExternalBuildInfo(
                type = ExternalBuildType.Flutter,
                inputDirs = listOf(ExternalBuildInputDir(flutterRoot, setOf(ExternalBuildInputFilterRule.Dart))),
                taskPath = null,
                assetsOutputDir = null,
                nativeOutput = null,
                unsupportedReason = "Flutter task not found",
            ),
        ))
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, dartFile, flutterRoot, module),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("Flutter task not found", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_sharedSourceWithUnsupportedTarget_forcesGradleFallback() {
        val fixture = createFixture()
        val sharedRoot = temporaryFolder.newFolder("shared-native-source")
        val source = File(sharedRoot, "shared.cpp").apply { writeText("void sharedCall() {}") }
        val supported = ModuleInfo.virtualModule.copy(
            name = "supported",
            moduleRootDir = File(sharedRoot, "supported"),
            externalBuildInfos = listOf(ExternalBuildInfo(
                type = ExternalBuildType.Cpp,
                inputDirs = listOf(ExternalBuildInputDir(
                    sharedRoot,
                    setOf(ExternalBuildInputFilterRule.CppSource, ExternalBuildInputFilterRule.CppHeader),
                )),
                taskPath = ":supported:mergeDebugNativeLibs",
                assetsOutputDir = null,
                nativeOutput = File(sharedRoot, "build/supported"),
            )),
        )
        val unsupported = ModuleInfo.virtualModule.copy(
            name = "unsupported",
            moduleRootDir = File(sharedRoot, "unsupported"),
            externalBuildInfos = listOf(ExternalBuildInfo(
                type = ExternalBuildType.Cpp,
                inputDirs = listOf(ExternalBuildInputDir(
                    sharedRoot,
                    setOf(ExternalBuildInputFilterRule.CppSource, ExternalBuildInputFilterRule.CppHeader),
                )),
                taskPath = null,
                assetsOutputDir = null,
                nativeOutput = null,
                unsupportedReason = "Native task not found",
            )),
        )
        val context = mock<ICompileContext>()
        whenever(context.modules).thenReturn(linkedMapOf(supported.name to supported, unsupported.name to unsupported))
        whenever(fixture.compileContextManager.compileContext).thenReturn(context)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, source, sharedRoot, supported),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("Native task not found", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_partiallyResolvedExternalBuilds_forcesGradleFallback() {
        val fixture = createFixture()
        val flutterRoot = temporaryFolder.newFolder("flutter-mixed")
        val dartFile = File(flutterRoot, "lib/main.dart").apply {
            parentFile.mkdirs()
            writeText("void main() {}")
        }
        val unresolvedRoot = temporaryFolder.newFolder("unresolved-external")
        val unresolvedFile = File(unresolvedRoot, "unresolved.dart").apply { writeText("void main() {}") }
        val module = ModuleInfo.virtualModule.copy(
            name = "app",
            externalBuildInfos = listOf(
                ExternalBuildInfo(
                    type = ExternalBuildType.Flutter,
                    inputDirs = listOf(ExternalBuildInputDir(
                        File(flutterRoot, "lib"),
                        setOf(ExternalBuildInputFilterRule.Dart),
                    )),
                    taskPath = ":flutter:copyJniLibsflutterBuildDebug",
                    assetsOutputDir = File(flutterRoot, "build/flutter"),
                    nativeOutput = File(flutterRoot, "build/jniLibs"),
                ),
            ),
        )
        // The second input does not match any external build in the current project snapshot.
        val unresolvedModule = module.copy(name = "other", externalBuildInfos = emptyList())
        val context = mock<ICompileContext>()
        whenever(context.modules).thenReturn(mapOf(module.name to module, unresolvedModule.name to unresolvedModule))
        whenever(fixture.compileContextManager.compileContext).thenReturn(context)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, dartFile, File(flutterRoot, "lib"), module),
            ChangedFile(CompileFile.Type.ExternalBuildSource, unresolvedFile, unresolvedRoot, unresolvedModule),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("External build metadata not found", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_removedExternalSource_forcesGradleFallback() {
        val fixture = createFixture()
        val flutterRoot = temporaryFolder.newFolder("flutter-removed-source")
        val removedDart = File(File(flutterRoot, "lib"), "removed.dart")
        val module = ModuleInfo.virtualModule.copy(
            name = "app",
            externalBuildInfos = listOf(
                ExternalBuildInfo(
                    type = ExternalBuildType.Flutter,
                    inputDirs = listOf(ExternalBuildInputDir(
                        flutterRoot,
                        setOf(ExternalBuildInputFilterRule.Dart),
                    )),
                    taskPath = ":flutter:copyJniLibsflutterBuildDebug",
                    assetsOutputDir = File(flutterRoot, "build/flutter"),
                    nativeOutput = File(flutterRoot, "build/jniLibs"),
                ),
            ),
        )
        val context = mock<ICompileContext>()
        whenever(context.modules).thenReturn(mapOf(module.name to module))
        whenever(fixture.compileContextManager.compileContext).thenReturn(context)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, removedDart, flutterRoot, module),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("External build source was removed, full Gradle compile required", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_externalConfigInput_doesNotFetchFullProjectInfo() {
        val fixture = createFixture()
        val nativeRoot = temporaryFolder.newFolder("native-config")
        val cmakeLists = File(nativeRoot, "CMakeLists.txt").apply { writeText("cmake_minimum_required(VERSION 3.22)") }
        val module = ModuleInfo.virtualModule.copy(
            name = "app",
            externalBuildInfos = listOf(
                ExternalBuildInfo(
                    type = ExternalBuildType.Cpp,
                    inputDirs = listOf(ExternalBuildInputDir(
                        nativeRoot,
                        setOf(ExternalBuildInputFilterRule.CppSource, ExternalBuildInputFilterRule.CppHeader),
                    )),
                    taskPath = ":app:mergeDebugNativeLibs",
                    assetsOutputDir = null,
                    nativeOutput = File(nativeRoot, "build/merged"),
                    configFiles = listOf(cmakeLists),
                ),
            ),
        )
        val context = mock<ICompileContext>()
        whenever(context.modules).thenReturn(mapOf(module.name to module))
        whenever(fixture.compileContextManager.compileContext).thenReturn(context)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, cmakeLists, nativeRoot, module),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertEquals(null, result)
        verify(fixture.gradleProjectInfoLocalFetchManager, never()).waitForCurrentUpdate()
    }

    @Test
    fun preprocessIncrementalCompile_legacyFlutterMetadata_fallsBackWithoutFetchingProjectInfo() {
        val fixture = createFixture()
        val flutterRoot = temporaryFolder.newFolder("legacy-flutter")
        val dartFile = File(flutterRoot, "lib/main.dart").apply {
            parentFile.mkdirs()
            writeText("void main() {}")
        }
        val legacyModule = ModuleInfo.virtualModule.copy(
            name = "app",
            externalBuildInfos = listOf(ExternalBuildInfo(
                type = ExternalBuildType.Flutter,
                inputDirs = listOf(ExternalBuildInputDir(flutterRoot, setOf(ExternalBuildInputFilterRule.Dart))),
                taskPath = ":app:compileFlutterBuildDebug",
                assetsOutputDir = File(flutterRoot, "build/flutter"),
                nativeOutput = null,
            )),
        )
        val context = mock<ICompileContext>()
        whenever(context.modules).thenReturn(mapOf(legacyModule.name to legacyModule))
        whenever(fixture.compileContextManager.compileContext).thenReturn(context)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, dartFile, flutterRoot, legacyModule),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("External build is not supported", result.failedReason)
        verify(fixture.gradleProjectInfoLocalFetchManager, never()).waitForCurrentUpdate()
    }

    @Test
    fun preprocessIncrementalCompile_flutterNativeDirMetadata_keepsIncrementalCompile() {
        val fixture = createFixture()
        val flutterRoot = temporaryFolder.newFolder("flutter-native-dir")
        val dartFile = File(flutterRoot, "lib/main.dart").apply {
            parentFile.mkdirs()
            writeText("void main() {}")
        }
        val module = ModuleInfo.virtualModule.copy(
            name = "app",
            externalBuildInfos = listOf(ExternalBuildInfo(
                type = ExternalBuildType.Flutter,
                inputDirs = listOf(ExternalBuildInputDir(flutterRoot, setOf(ExternalBuildInputFilterRule.Dart))),
                taskPath = ":flutter:copyJniLibsflutterBuildDebug",
                assetsOutputDir = File(flutterRoot, "build/flutter"),
                nativeOutput = File(flutterRoot, "build/jniLibs"),
            )),
        )
        val context = mock<ICompileContext>()
        whenever(context.modules).thenReturn(mapOf(module.name to module))
        whenever(fixture.compileContextManager.compileContext).thenReturn(context)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(
            ChangedFile(CompileFile.Type.ExternalBuildSource, dartFile, flutterRoot, module),
        ))

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertEquals(null, result)
        verify(fixture.gradleProjectInfoLocalFetchManager, never()).waitForCurrentUpdate()
    }

    @Test
    fun preprocessIncrementalCompile_gradleProjectInfoUnavailable_forcesGradleFallback() {
        val fixture = createFixture()
        whenever(fixture.gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable).thenReturn(false)

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("Gradle project info unavailable", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_firstRun_prefersMissingGradleBaselineOverProjectInfo() {
        val fixture = createFixture()
        whenever(fixture.deployHistoryManager.hasBeenFullCompiled).thenReturn(false)
        whenever(fixture.gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable).thenReturn(false)
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "not gradle compile yet",
            ),
        )

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("not gradle compile yet", result.failedReason)
    }

    @Test
    fun preprocessIncrementalCompile_missingProjectInfoRebuilding_waitsBeforeIncrementalDecision() {
        val fixture = createFixture()
        val isRebuilding = AtomicBoolean(true)
        val rebuildCheckStarted = CountDownLatch(1)
        val preprocessFinished = CountDownLatch(1)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo).thenAnswer {
            rebuildCheckStarted.countDown()
            isRebuilding.get()
        }

        thread(isDaemon = true) {
            invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
            preprocessFinished.countDown()
        }

        assertTrue(rebuildCheckStarted.await(1, TimeUnit.SECONDS))
        assertFalse(preprocessFinished.await(100, TimeUnit.MILLISECONDS))

        isRebuilding.set(false)

        assertTrue(preprocessFinished.await(1, TimeUnit.SECONDS))
    }

    @Test(timeout = 1_000)
    fun preprocessIncrementalCompile_rebuildingWithoutFullBuild_doesNotWait() {
        val fixture = createFixture()
        whenever(fixture.gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo).thenReturn(true)
        whenever(fixture.gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable).thenReturn(false)
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(null)

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertTrue(result!!.isCanFallback)
        assertEquals("Gradle project info unavailable", result.failedReason)
    }

    @Test(timeout = 1_000)
    fun preprocessIncrementalCompile_forceGradle_doesNotWaitForProjectInfoRebuild() {
        val fixture = createFixture()
        whenever(fixture.uiHandler.isForceGradleCompile).thenReturn(true)
        whenever(fixture.gradleProjectInfoLocalFetchManager.isRebuildingMissingProjectInfo).thenReturn(true)

        val result = invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)

        assertEquals("Force fallback", result!!.failedReason)
    }

    @Test
    fun prepareRemoteProjectInfo_compileCommandChanged_startsCurrentCommandRefresh() {
        val fixture = createFixture()
        val compileCommand = "./gradlew :app:assembleDevDebug"
        whenever(fixture.options.compileCommand).thenReturn(compileCommand)
        whenever(fixture.options.buildTarget).thenReturn(BuildTarget.APP)
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleProdDebug", BuildTarget.APP, 1L),
        )
        whenever(fixture.gradleProjectInfoLocalFetchManager.isProjectInfoAvailable).thenReturn(true)

        invokePrepareRemoteProjectInfo(fixture.helper, fixture.options)

        verify(fixture.gradleProjectInfoLocalFetchManager).runUpdateIfNeeded(
            isForce = true,
            specificCompileCommand = compileCommand,
            buildTarget = BuildTarget.APP,
            shouldWaitForRemoteInit = true,
        )
    }

    @Test
    fun prepareRemoteProjectInfo_buildFileChanged_marksRefreshForRemoteInitWait() {
        val fixture = createFixture()
        val compileCommand = "./gradlew :app:assembleDebug"
        val buildFile = temporaryFolder.newFile("build.gradle")
        val changedFile = ChangedFile(
            CompileFile.Type.BuildFile,
            buildFile,
            buildFile.parentFile,
            ModuleInfo.virtualModule,
        )
        whenever(fixture.options.compileCommand).thenReturn(compileCommand)
        whenever(fixture.options.buildTarget).thenReturn(BuildTarget.APP)
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo(compileCommand, BuildTarget.APP, 1L),
        )
        whenever(fixture.gradleProjectInfoLocalFetchManager.isProjectInfoAvailable).thenReturn(true)
        whenever(fixture.deployFileManager.getUndeployedFiles()).thenReturn(listOf(changedFile))

        invokePrepareRemoteProjectInfo(fixture.helper, fixture.options)

        verify(fixture.gradleProjectInfoLocalFetchManager).markIsNeedUpdate(true, buildFile.lastModified())
        verify(fixture.gradleProjectInfoLocalFetchManager).runUpdateIfNeeded(
            isForce = false,
            specificCompileCommand = compileCommand,
            buildTarget = BuildTarget.APP,
            shouldWaitForRemoteInit = true,
        )
    }

    @Test
    fun prepareRemoteProjectInfo_snapshotExistsWithoutFullBuild_doesNotForceRefresh() {
        val fixture = createFixture()
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleDebug")
        whenever(fixture.options.buildTarget).thenReturn(BuildTarget.APP)
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(null)
        whenever(fixture.gradleProjectInfoLocalFetchManager.isProjectInfoAvailable).thenReturn(true)

        invokePrepareRemoteProjectInfo(fixture.helper, fixture.options)

        verify(fixture.gradleProjectInfoLocalFetchManager, never()).runUpdateIfNeeded(
            any(),
            anyOrNull(),
            any(),
            any(),
        )
    }

    @Test
    fun checkFallback_bindingAdapterSourceChanged_allowsIncrementalCompile() {
        val fixture = createFixture()
        val sourceFile = temporaryFolder.newFile("BindingAdapters.kt").apply {
            writeText(
                """
                import androidx.databinding.BindingAdapter

                @BindingAdapter("android:visibility")
                fun setVisibility(view: android.view.View, visible: Boolean) = Unit
                """.trimIndent()
            )
        }
        val changedFile = ChangedFile(
            CompileFile.Type.Kotlin,
            sourceFile,
            sourceFile.parentFile,
            ModuleInfo.virtualModule,
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(changedFile))

        assertEquals(null, fixture.helper.checkFallback())
    }

    @Test
    fun checkFallback_bindingAdapterRemoved_allowsIncrementalCompile() {
        val fixture = createFixture()
        val sourceFile = temporaryFolder.newFile("RemovedBindingAdapters.kt").apply {
            writeText("fun ordinaryMethod() = Unit")
        }
        val previousSourceFile = temporaryFolder.newFile("PreviousBindingAdapters.kt").apply {
            writeText(
                """
                import androidx.databinding.BindingAdapter

                @BindingAdapter("android:visibility")
                fun setVisibility(view: android.view.View, visible: Boolean) = Unit
                """.trimIndent()
            )
        }
        val changedFile = ChangedFile(
            CompileFile.Type.Kotlin,
            sourceFile,
            sourceFile.parentFile,
            ModuleInfo.virtualModule,
        )
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(changedFile))
        whenever(fixture.deployHistoryManager.getLastBuildFiles(listOf(changedFile)))
            .thenReturn(listOf(changedFile to previousSourceFile))

        assertEquals(null, fixture.helper.checkFallback())
    }

    @Test
    fun checkFallback_tooManySourceFiles_doesNotWarnOrAskConfirm() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(kotlinChangedFile()))

        withLoweredSourceFilePointLimit(2) {
            assertEquals("Too many changes", fixture.helper.checkFallback())
        }

        assertFalse(logger.messages.any { it.contains(TOO_MANY_FILES_FALLBACK) })
        verify(fixture.uiHandler, never()).confirmTooManyChanges(any())
    }

    @Test
    fun checkFallback_lastGradleFailureTakesPriorityOverTooManyChanges() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(kotlinChangedFile()))
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "last gradle compile not success",
            ),
        )

        withLoweredSourceFilePointLimit(2) {
            assertEquals("last gradle compile not success", fixture.helper.checkFallback())
        }
    }

    @Test
    fun checkFallback_firstRun_prefersMissingGradleBaselineOverProjectInfo() {
        val fixture = createFixture()
        whenever(fixture.deployHistoryManager.hasBeenFullCompiled).thenReturn(false)
        whenever(fixture.gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable).thenReturn(false)
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "not gradle compile yet",
            ),
        )

        assertEquals("not gradle compile yet", fixture.helper.checkFallback())
    }

    @Test
    fun preprocessIncrementalCompile_tooManySourceFiles_fallbackAfterConfirm() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger)
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(
            listOf(kotlinChangedFile(), buildChangedFile())
        )
        whenever(fixture.uiHandler.confirmTooManyChanges(any())).thenReturn(TooManyChangesConfirmResult.FALLBACK)

        val result = withLoweredSourceFilePointLimit(2) {
            invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
        }

        assertEquals("Too many changes", result?.failedReason)
        assertTrue(result!!.isCanFallback)
        assertTrue(logger.messages.any { it.contains(TOO_MANY_FILES_FALLBACK) })
        verify(fixture.uiHandler).confirmTooManyChanges(any())
        verify(fixture.uiHandler, never()).confirmBuildChanges(any())
    }

    @Test
    fun preprocessIncrementalCompile_tooManySourceFiles_delegatesToHandlerWhenIdeaConfirmationPreferenceDisabled() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger)
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(
            listOf(kotlinChangedFile(), buildChangedFile())
        )
        whenever(fixture.uiHandler.confirmTooManyChanges(any())).thenReturn(TooManyChangesConfirmResult.FALLBACK)
        val old = JuggSettings.isConfirmFallbackWhenTooManyChanges
        try {
            JuggSettings.isConfirmFallbackWhenTooManyChanges = false
            val result = withLoweredSourceFilePointLimit(2) {
                invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
            }

            assertEquals("Too many changes", result?.failedReason)
            assertTrue(result!!.isCanFallback)
            assertTrue(logger.messages.any { it.contains(TOO_MANY_FILES_FALLBACK) })
            verify(fixture.uiHandler).confirmTooManyChanges(any())
            verify(fixture.uiHandler, never()).confirmBuildChanges(any())
        } finally {
            JuggSettings.isConfirmFallbackWhenTooManyChanges = old
        }
    }

    @Test
    fun preprocessIncrementalCompile_tooManySourceFiles_confirmBeforeBuildChanges() {
        val fixture = createFixture()
        val sourceFile = kotlinChangedFile()
        val buildFile = buildChangedFile()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(sourceFile, buildFile))
        whenever(fixture.deployHistoryManager.getLastBuildFiles(any())).thenReturn(listOf(buildFile to null))
        whenever(fixture.uiHandler.confirmTooManyChanges(any())).thenReturn(TooManyChangesConfirmResult.CONTINUE)
        whenever(fixture.uiHandler.confirmBuildChanges(any())).thenReturn(BuildChangesConfirmResult.FALLBACK)
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY,
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "build.gradle changed",
            ),
        )

        val result = withLoweredSourceFilePointLimit(2) {
            invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
        }

        assertEquals("build.gradle changed", result?.failedReason)
        inOrder(fixture.uiHandler) {
            verify(fixture.uiHandler).confirmTooManyChanges(any())
            verify(fixture.uiHandler).confirmBuildChanges(any())
        }
    }

    @Test
    fun preprocessIncrementalCompile_lastGradleFailureSkipsTooManyChangesConfirm() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployHistoryManager.isLastFullCompileFailed).thenReturn(true)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(
            listOf(kotlinChangedFile(), buildChangedFile())
        )
        whenever(fixture.deployStateManager.updateDeployState()).thenReturn(
            JuggDeployState.READY.copy(
                state = JuggDeployState.State.READY_FULL_COMPILE,
                msg = "last gradle compile not success",
            ),
        )

        val result = withLoweredSourceFilePointLimit(2) {
            invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
        }

        assertEquals("last gradle compile not success", result?.failedReason)
        verify(fixture.uiHandler, never()).confirmTooManyChanges(any())
        verify(fixture.uiHandler, never()).confirmBuildChanges(any())
    }

    @Test
    fun preprocessIncrementalCompile_tooManySourceFiles_continueAllowsIncremental() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(kotlinChangedFile()))
        whenever(fixture.uiHandler.confirmTooManyChanges(any())).thenReturn(TooManyChangesConfirmResult.CONTINUE)

        val result = withLoweredSourceFilePointLimit(2) {
            invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
        }

        assertEquals(null, result)
        verify(fixture.uiHandler).confirmTooManyChanges(any())
        verify(fixture.uiHandler, never()).cancel()
    }

    @Test
    fun checkFallback_afterContinue_stillReportsTooManyChanges() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(kotlinChangedFile()))
        whenever(fixture.uiHandler.confirmTooManyChanges(any())).thenReturn(TooManyChangesConfirmResult.CONTINUE)

        withLoweredSourceFilePointLimit(2) {
            val preprocessResult = invokePreprocessIncrementalCompile(
                fixture.helper, fixture.options, fixture.uiHandler,
            )
            assertEquals(null, preprocessResult)
            assertEquals("Too many changes", fixture.helper.checkFallback())
        }

        verify(fixture.uiHandler).confirmTooManyChanges(any())
    }

    @Test
    fun preprocessIncrementalCompile_tooManySourceFiles_cancelStopsCompile() {
        val fixture = createFixture()
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUncompiledFiles()).thenReturn(listOf(kotlinChangedFile()))
        whenever(fixture.uiHandler.confirmTooManyChanges(any())).thenReturn(TooManyChangesConfirmResult.CANCEL)

        val result = withLoweredSourceFilePointLimit(2) {
            invokePreprocessIncrementalCompile(fixture.helper, fixture.options, fixture.uiHandler)
        }

        assertEquals("Compile canceled", result?.failedReason)
        assertFalse(result!!.isCanFallback)
        verify(fixture.uiHandler).confirmTooManyChanges(any())
        verify(fixture.uiHandler).cancel()
    }

    @Test
    fun compile_incrementalFailure_nonRpcModePrintsDirectRunFallbackHint() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger = logger)
        prepareIncrementalCompileFailure(fixture)
        whenever(fixture.uiHandler.isRpcMode).thenReturn(false)

        fixture.helper.compile(fixture.options, fixture.uiHandler)

        assertTrue(logger.messages.any { it.contains(DIRECT_RUN_FALLBACK_HINT) })
    }

    @Test
    fun compile_incrementalFailure_rpcModeHidesDirectRunFallbackHint() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger = logger)
        prepareIncrementalCompileFailure(fixture)
        whenever(fixture.uiHandler.isRpcMode).thenReturn(true)

        fixture.helper.compile(fixture.options, fixture.uiHandler)

        assertTrue(logger.messages.any { it.contains("Found incremental compile error") })
        assertFalse(logger.messages.any { it.contains(DIRECT_RUN_FALLBACK_HINT) })
    }

    @Test
    fun compile_incrementalFailure_doesNotPrintDuplicatedVisibleErrorSummary() {
        val logger = CapturingLogger()
        val fixture = createFixture(logger = logger)
        prepareIncrementalCompileFailure(fixture)

        fixture.helper.compile(fixture.options, fixture.uiHandler)

        assertFalse(logger.messages.any { it.contains("Found incremental compile error:\n") })
    }

    @Test
    fun compile_automaticFallback_reportsGradleModeBeforeExecution() {
        val fixture = createFixture()
        whenever(fixture.pathManager.projectDir).thenReturn(temporaryFolder.root)
        whenever(fixture.options.compileCommand).thenReturn("./gradlew :app:assembleRelease")
        whenever(fixture.deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1L),
        )
        var selectedMode: Boolean? = null
        var selectedFallbackReason: String? = null
        val recordingUiHandler = object : CompileUiHandler by fixture.uiHandler {
            override fun onCompileStarted(isGradleCompile: Boolean, fallbackReason: String?) {
                selectedMode = isGradleCompile
                selectedFallbackReason = fallbackReason
                throw StopAfterModeSelected()
            }
        }

        try {
            fixture.helper.compile(
                fixture.options,
                recordingUiHandler,
            )
            throw AssertionError("Expected compile to stop after selecting its mode")
        } catch (_: StopAfterModeSelected) {
        }

        assertEquals(true, selectedMode)
        assertEquals("Compile command changed", selectedFallbackReason)
    }

    @Test
    fun gradleCompile_withoutGradleSnapshot_proceedsToGradleForAppAndAndroidTest() {
        val projectDir = temporaryFolder.newFolder("missing_model_gradle_compile")
        val pathManager = JuggPathManager(projectDir)
        val marker = File(projectDir, "gradle_invoked.txt")
        val wrapper = if (isWindows) {
            File(projectDir, "gradlew.bat").writeText(
                "@echo off\r\necho invoked > \"${marker.absolutePath}\"\r\nexit /b 1\r\n"
            )
            "gradlew.bat"
        } else {
            File(projectDir, "gradlew").apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" > \"${marker.absolutePath}\"\nexit 1\n")
                setExecutable(true)
            }
            "./gradlew"
        }
        val deployFileManager = mock<DeployFileManager>()
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployFileManager.getUndeployedFiles()).thenReturn(emptyList())
        whenever(deployHistoryManager.isBuildTargetChanged(any())).thenReturn(false)
        val compileContextManager = CompileContextManager(
            pathManager = pathManager,
            projectModelSource = GradleProjectModelSource(pathManager, TestGlobal.getLogger()),
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            customCompilerManager = mock<CustomCompilerManager>(),
            compileEnvironmentSource = CompileEnvironmentSource(null, emptyList()),
            scene = ICompileContext.Scene.IDE,
            logger = TestGlobal.getLogger(),
        )
        val helper = JuggCompilerHelper(
            pathManager = pathManager,
            juggServer = mock<JuggServer>(),
            deployTargetManager = mock<IDeployTargetManager>(),
            deployStateManager = mock<DeployStateManager>(),
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            juggRunningTaskStatusManager = JuggRunningTaskStatusManager(),
            compileContextManager = compileContextManager,
            fileChangesHandler = mock<IFileChangesHandler>(),
            dependencyChangeManager = mock<IDependencyChangeManager>(),
            gradleProjectInfoLocalFetchManager = mock<GradleProjectInfoLocalFetchManager>(),
            compileEnvironmentSource = CompileEnvironmentSource(null, emptyList()),
            gitFileChangesDetector = mock<GitFileChangesDetector>(),
            taskRunnerManager = mock<TaskRunnerManager>(),
            logger = TestGlobal.getLogger(),
        )
        val uiHandler = mock<CompileUiHandler>()
        whenever(uiHandler.createOutputParser()).thenReturn(com.sickworm.intellij.jugg.gradle.compile.IGradleCompileClient.TerminalOutputListener.DEFAULT)
        val baseConfig = CliRunConfigurationGenerator
            .generateForModuleIdentity("app", "app", "debug", "app/build/outputs/apk/debug/*.apk")
            .copy(compileCommand = "$wrapper :app:assembleDebug")

        try {
            val appOptions = baseConfig.copy(buildTarget = BuildTarget.APP).toCompileOptions(pathManager)
            val appResult = helper.gradleCompile(appOptions, uiHandler)
            assertFalse(appResult.isSuccess)
            assertTrue("Expected APP full build to invoke Gradle without model crash", marker.exists())

            marker.delete()
            val androidTestOptions = baseConfig.copy(buildTarget = BuildTarget.ANDROID_TEST).toCompileOptions(pathManager)
            val androidTestResult = helper.gradleCompile(androidTestOptions, uiHandler)
            assertFalse(androidTestResult.isSuccess)
            assertTrue("Expected ANDROID_TEST full build to invoke Gradle without model crash", marker.exists())
        } finally {
            helper.close()
        }
    }

    private fun prepareIncrementalCompileFailure(fixture: Fixture) {
        val sourceFile = temporaryFolder.newFile("Broken.kt")
        val changedFile = ChangedFile(
            CompileFile.Type.Kotlin,
            sourceFile,
            sourceFile.parentFile,
            ModuleInfo.virtualModule,
        )
        whenever(fixture.pathManager.projectDir).thenReturn(temporaryFolder.root)
        whenever(fixture.pathManager.stagingDir).thenReturn(temporaryFolder.newFolder("staging"))
        whenever(fixture.options.buildTarget).thenReturn(BuildTarget.APP)
        whenever(fixture.deployFileManager.isNoFileChanges()).thenReturn(false)
        whenever(fixture.deployFileManager.getUndeployedFiles()).thenReturn(listOf(changedFile))
        whenever(fixture.dependencyChangeManager.changeStatus)
            .thenReturn(IDependencyChangeManager.ChangeStatus.NO_CHANGE)
        whenever(fixture.uiHandler.createCompileStatusHolder()).thenReturn(CompileStatusHolder.DEFAULT)

        val juggCompiler = mock<JuggCompiler>()
        whenever(juggCompiler.compile(any())).thenAnswer { invocation ->
            val task = invocation.getArgument<CompileTask>(0)
            task.allFailed("compile failed")
        }
        fixture.helper.juggCompiler = juggCompiler
    }

    private fun createFixture(logger: Logger = TestGlobal.getLogger()): Fixture {
        val project = mock<Project>()
        whenever(project.basePath).thenReturn("/tmp/jugg-test")
        val pathManager = mock<JuggPathManager>()
        whenever(pathManager.projectDir).thenReturn(temporaryFolder.root)
        val juggServer = mock<JuggServer>()
        val deployTargetManager = mock<IDeployTargetManager>()
        val deployStateManager = mock<DeployStateManager>()
        val deployFileManager = mock<DeployFileManager>()
        val deployHistoryManager = mock<IDeployHistoryManager>()
        val juggRunningTaskStatusManager = JuggRunningTaskStatusManager()
        val compileContextManager = mock<CompileContextManager>()
        val fileChangesHandler = mock<IFileChangesHandler>()
        val dependencyChangeManager = mock<IDependencyChangeManager>()
        val gradleProjectInfoLocalFetchManager = mock<GradleProjectInfoLocalFetchManager>()
        val gitFileChangesDetector = mock<GitFileChangesDetector>()
        val taskRunnerManager = mock<TaskRunnerManager>()
        val gitChangeChecker = mock<GitChangesCompileChecker>()
        val uiHandler = mock<CompileUiHandler>()
        val options = mock<JuggGradleCompileOptions>()

        whenever(uiHandler.isForceGradleCompile).thenReturn(false)
        whenever(deployHistoryManager.hasBeenFullCompiled).thenReturn(true)
        whenever(deployHistoryManager.isLastFullCompileFailed).thenReturn(false)
        whenever(deployHistoryManager.isBuildTargetChanged(options)).thenReturn(false)
        whenever(deployFileManager.getUndeployedFiles()).thenReturn(emptyList())
        whenever(deployFileManager.getUncompiledFiles()).thenReturn(emptyList())
        whenever(deployStateManager.updateDeployState()).thenReturn(JuggDeployState.READY)
        whenever(gradleProjectInfoLocalFetchManager.isIncrementalCompileAvailable).thenReturn(true)
        whenever(gitFileChangesDetector.refreshFileChangesIfHeadChanged())
            .thenReturn(GitFileChangesDetector.GitRefreshResult.NO_HEAD_CHANGE)

        val helper = JuggCompilerHelper(
            pathManager = pathManager,
            juggServer = juggServer,
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            juggRunningTaskStatusManager = juggRunningTaskStatusManager,
            compileContextManager = compileContextManager,
            fileChangesHandler = fileChangesHandler,
            dependencyChangeManager = dependencyChangeManager,
            gradleProjectInfoLocalFetchManager = gradleProjectInfoLocalFetchManager,
            compileEnvironmentSource = CompileEnvironmentSource(null, emptyList()),
            gitFileChangesDetector = gitFileChangesDetector,
            taskRunnerManager = taskRunnerManager,
            logger = logger,
            gitChangeChecker = gitChangeChecker,
        )

        return Fixture(
            helper = helper,
            pathManager = pathManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            compileContextManager = compileContextManager,
            dependencyChangeManager = dependencyChangeManager,
            gradleProjectInfoLocalFetchManager = gradleProjectInfoLocalFetchManager,
            gitChangeChecker = gitChangeChecker,
            gitFileChangesDetector = gitFileChangesDetector,
            fileChangesHandler = fileChangesHandler,
            uiHandler = uiHandler,
            options = options,
            deployTargetManager = deployTargetManager,
            juggRunningTaskStatusManager = juggRunningTaskStatusManager,
        )
    }

    private class CapturingLogger : Logger() {
        val messages = mutableListOf<String>()

        override fun isDebugEnabled(): Boolean = true
        override fun debug(message: String) = Unit
        override fun debug(t: Throwable?) = Unit
        override fun debug(message: String, t: Throwable?) = Unit
        override fun info(message: String) {
            messages += message
        }
        override fun info(message: String, t: Throwable?) {
            messages += message
        }
        override fun warn(message: String, t: Throwable?) {
            messages += message
        }
        override fun error(message: String, t: Throwable?, vararg details: String?) {
            messages += message
        }
        @Suppress("UnstableApiUsage")
        override fun setLevel(level: Level) = Unit
    }

    private class StopAfterModeSelected : RuntimeException()

    private fun kotlinChangedFile(): ChangedFile {
        val sourceFile = temporaryFolder.newFile("TooMany.kt")
        return ChangedFile(
            CompileFile.Type.Kotlin,
            sourceFile,
            sourceFile.parentFile,
            ModuleInfo.virtualModule,
        )
    }

    private fun buildChangedFile(): ChangedFile {
        val buildFile = temporaryFolder.newFile("build.gradle")
        return ChangedFile(
            CompileFile.Type.BuildFile,
            buildFile,
            buildFile.parentFile,
            ModuleInfo.virtualModule,
        )
    }

    private fun <T> withLoweredSourceFilePointLimit(limit: Int, block: () -> T): T {
        val original = JuggSettings.maxCompileSourceFilePoints
        JuggSettings.maxCompileSourceFilePoints = limit
        try {
            return block()
        } finally {
            JuggSettings.maxCompileSourceFilePoints = original
        }
    }

    private fun invokePreprocessIncrementalCompile(
        helper: JuggCompilerHelper,
        options: JuggGradleCompileOptions,
        uiHandler: CompileUiHandler,
    ): CompileTaskResult? {
        val method = JuggCompilerHelper::class.java.getDeclaredMethod(
            "preprocessIncrementalCompile",
            JuggGradleCompileOptions::class.java,
            CompileUiHandler::class.java,
        )
        method.isAccessible = true
        return method.invoke(helper, options, uiHandler) as CompileTaskResult?
    }

    private fun invokePrepareRemoteProjectInfo(
        helper: JuggCompilerHelper,
        options: JuggGradleCompileOptions,
    ) {
        val method = JuggCompilerHelper::class.java.getDeclaredMethod(
            "prepareRemoteProjectInfo",
            JuggGradleCompileOptions::class.java,
        )
        method.isAccessible = true
        method.invoke(helper, options)
    }

    private data class Fixture(
        val helper: JuggCompilerHelper,
        val pathManager: JuggPathManager,
        val deployStateManager: DeployStateManager,
        val deployFileManager: DeployFileManager,
        val deployHistoryManager: IDeployHistoryManager,
        val compileContextManager: CompileContextManager,
        val deployTargetManager: IDeployTargetManager,
        val dependencyChangeManager: IDependencyChangeManager,
        val gradleProjectInfoLocalFetchManager: GradleProjectInfoLocalFetchManager,
        val gitChangeChecker: GitChangesCompileChecker,
        val gitFileChangesDetector: GitFileChangesDetector,
        val fileChangesHandler: IFileChangesHandler,
        val uiHandler: CompileUiHandler,
        val options: JuggGradleCompileOptions,
        val juggRunningTaskStatusManager: JuggRunningTaskStatusManager,
    )
}
