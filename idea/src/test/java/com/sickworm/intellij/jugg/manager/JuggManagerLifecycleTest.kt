package com.sickworm.intellij.jugg.manager

import com.intellij.execution.RunManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.JuggCompilerHelper
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.IdeaCompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.context.IdeaProjectModelSource
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.createTestTaskRunnerManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelper
import com.sickworm.intellij.jugg.deploy.run.JuggDeploymentService
import com.sickworm.intellij.jugg.ide.SyncEvent
import com.sickworm.intellij.jugg.ide.logic.IdeSyncProblemResolver
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.FileChangeManager
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.change.IFileChangeMonitor
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.server.IdeaHotUpdateCoordinator
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File

class JuggManagerLifecycleTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `onSyncEvent dispatches STARTED and FAILED directly to dependencyChangeManager`() {
        val fixture = createFixture()
        try {
            fixture.manager.onSyncEvent(SyncEvent.STARTED)
            verify(fixture.dependencyChangeManager).onStartSyncing(isFromIde = true)

            fixture.manager.onSyncEvent(SyncEvent.FAILED)
            verify(fixture.dependencyChangeManager).onEndSyncing(
                isFromIde = true,
                isSuccess = false,
                newContext = fixture.compileContext,
            )
        } finally {
            fixture.dispose()
        }
    }

    @Test
    fun `applyFileSelection rejects during initialization and syncs remaining BuildFile entries when idle`() {
        val fixture = createFixture()
        try {
            val buildFile = folder.newFile("build.gradle")
            val ktFile = folder.newFile("Main.kt")
            val buildChanged = ChangedFile(CompileFile.Type.BuildFile, buildFile, folder.root, ModuleInfo.virtualModule)
            val ktChanged = ChangedFile(CompileFile.Type.Kotlin, ktFile, folder.root, ModuleInfo.virtualModule)

            whenever(fixture.deployStateManager.isInitializingIncrementalCompile).thenReturn(true)
            assertFalse(fixture.manager.applyFileSelection(listOf(ktChanged), setOf(ktFile.absolutePath)))
            verify(fixture.deployFileManager, never()).applyFileSelection(any(), any())

            whenever(fixture.deployStateManager.isInitializingIncrementalCompile).thenReturn(false)
            whenever(fixture.deployFileManager.getCompiledFiles()).thenReturn(emptyList())
            whenever(fixture.deployFileManager.getUndeployedFiles()).thenReturn(listOf(buildChanged, ktChanged))

            assertTrue(fixture.manager.applyFileSelection(listOf(buildChanged, ktChanged), setOf(buildFile.absolutePath)))
            verify(fixture.deployFileManager).applyFileSelection(
                eq(listOf(buildChanged, ktChanged)),
                eq(setOf(buildFile.absolutePath)),
            )
            verify(fixture.dependencyChangeManager).onUpdateChangedBuildFiles(listOf(buildFile))
        } finally {
            fixture.dispose()
        }
    }

    @Test
    fun `dispose closes child managers and releases resources`() {
        val fixture = createFixture()
        fixture.manager.dispose()

        verify(fixture.gradleProjectInfoLocalFetchManager).close()
        verify(fixture.customCompilerManager).close()
        verify(fixture.juggCompilerHelper).close()
        verify(fixture.deployFileManager).dispose()
    }

    private fun createFixture(): Fixture {
        val projectDir = folder.newFolder("jugg-mgr-proj")
        val pathManager = JuggPathManager(projectDir)
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)
        whenever(project.name).thenReturn("demo")
        whenever(project.isDisposed).thenReturn(false)

        val compileContext = mock<ICompileContext>()
        whenever(compileContext.modules).thenReturn(emptyMap())
        val compileContextManager = mock<CompileContextManager>()
        whenever(compileContextManager.compileContext).thenReturn(compileContext)

        val dependencyChangeManager = mock<IDependencyChangeManager>()
        val deployStateManager = mock<DeployStateManager>()
        val deployFileManager = mock<DeployFileManager>()
        val customCompilerManager = mock<CustomCompilerManager>()
        val juggCompilerHelper = mock<JuggCompilerHelper>()
        val gradleFetchManager = mock<GradleProjectInfoLocalFetchManager>()
        val taskRunnerManager = createTestTaskRunnerManager(pathManager)
        val scope = CoroutineScope(Dispatchers.IO)

        val manager = JuggManager(
            project = project,
            pathManager = pathManager,
            coroutineScope = scope,
            logger = mock<Logger>(),
            runtimeInfo = RuntimeInfo("idea", "test", "test", "0"),
            juggServer = mock<JuggServer>(),
            ideaHotUpdateCoordinator = mock<IdeaHotUpdateCoordinator>(),
            fileChangesHandler = mock<IFileChangesHandler>(),
            fileChangesDetector = mock<IFileChangeMonitor>(),
            deployHistoryManager = mock<IDeployHistoryManager>(),
            deployTargetManager = mock<IDeployTargetManager>(),
            deployStateManager = deployStateManager,
            taskRunnerManager = taskRunnerManager,
            deploymentService = mock<JuggDeploymentService>(),
            customCompilerManager = customCompilerManager,
            deployFileManager = deployFileManager,
            compileEnvironmentSource = mock<IdeaCompileEnvironmentSource>(),
            projectModelSource = mock<IdeaProjectModelSource>(),
            compileContextManager = compileContextManager,
            juggRunningTaskStatusManager = mock<IJuggRunningTaskStatusManager>(),
            dependencyChangeManager = dependencyChangeManager,
            gradleProjectInfoLocalFetchManager = gradleFetchManager,
            gitFileChangesDetector = mock<GitFileChangesDetector>(),
            fileChangeManager = mock<FileChangeManager>(),
            juggDeployerHelper = mock<JuggDeployerHelper>(),
            juggCompilerHelper = juggCompilerHelper,
            projectCustomConfigManager = mock<ProjectCustomConfigManager>(),
            ideSyncProblemResolver = mock<IdeSyncProblemResolver>(),
            runManager = mock<RunManager>(),
        )
        return Fixture(
            manager = manager,
            scope = scope,
            compileContext = compileContext,
            dependencyChangeManager = dependencyChangeManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            customCompilerManager = customCompilerManager,
            juggCompilerHelper = juggCompilerHelper,
            gradleProjectInfoLocalFetchManager = gradleFetchManager,
        )
    }

    private data class Fixture(
        val manager: JuggManager,
        val scope: CoroutineScope,
        val compileContext: ICompileContext,
        val dependencyChangeManager: IDependencyChangeManager,
        val deployStateManager: DeployStateManager,
        val deployFileManager: DeployFileManager,
        val customCompilerManager: CustomCompilerManager,
        val juggCompilerHelper: JuggCompilerHelper,
        val gradleProjectInfoLocalFetchManager: GradleProjectInfoLocalFetchManager,
    ) {
        fun dispose() {
            manager.dispose()
            scope.cancel()
        }
    }
}
