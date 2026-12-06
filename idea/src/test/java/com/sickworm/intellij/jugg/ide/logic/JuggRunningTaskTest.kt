package com.sickworm.intellij.jugg.ide.logic

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileResult
import com.sickworm.intellij.jugg.compiler.CompileTask
import com.sickworm.intellij.jugg.compiler.CompileStatusHolder
import com.sickworm.intellij.jugg.compiler.Result
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.CompileTaskResult
import com.sickworm.intellij.jugg.compiler.JuggCompilerHelper
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.JuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.run.DeployTaskResult
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelper
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.controlpanel.JuggControlPanelModel
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.runtime.ILastCompileProjectRegistry
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.server.shouldAutoUploadFailureLogs
import com.sickworm.intellij.jugg.server.isFailureLogUploadEligible
import com.sickworm.intellij.jugg.server.JuggServer
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.junit.BeforeClass
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.any
import com.intellij.openapi.wm.ToolWindowManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.ide.bean.IProcessHandler
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.intellij.openapi.util.Key
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

class JuggRunningTaskTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    companion object {
        @BeforeClass @JvmStatic
        fun initTestEnvironment() = TestGlobal.init()
    }

    @Test
    fun `run reports actual compile inputs and deployment changes including no-op`() {
        listOf(false to true, true to true, true to false).forEach { (hasChanges, deploySuccess) ->
            val projectPath = temporaryFolder.newFolder().absolutePath
            val source = CompileFile(
                CompileFile.Type.Kotlin,
                File("/external/Source.kt"), File("/external"), mock(),
            )
            val inputs = if (hasChanges) listOf(source) else emptyList()
            val compile = CompileResult(
                CompileTask(inputs, temporaryFolder.newFolder(), mock<CompileStatusHolder>()),
                inputs.map { Result.success(it) }, emptyList(),
            )
            val compiler = mock<JuggCompilerHelper>()
            whenever(compiler.compile(any(), any(), any())).thenReturn(CompileTaskResult.incrementalSuccess(compile))
            val device = mock<IDevice>()
            whenever(device.name).thenReturn("test device")
            whenever(device.serialNumber).thenReturn("test-serial")
            whenever(device.version).thenReturn(com.sickworm.intellij.jugg.deploy.api.AndroidVersion(30))
            whenever(device.clientCount).thenReturn(0)
            val targets = mock<IDeployTargetManager>()
            whenever(targets.getTargetDevices(null)).thenReturn(listOf(device))
            val deployer = mock<JuggDeployerHelper>()
            whenever(deployer.deploy(any())).thenAnswer {
                if (hasChanges && deploySuccess) {
                    com.sickworm.intellij.jugg.deploy.LastChangedDeployRegistry.INSTANCE.record(projectPath,
                        listOf(source.file, File("/external/PreviouslyCompiled.kt")))
                }
                DeployTaskResult(deploySuccess, 0,
                    deployType = JuggDeployData.DeployType.HOT_RELOAD, hasDeployChanges = hasChanges)
            }

            com.sickworm.intellij.jugg.deploy.LastChangedDeployRegistry.INSTANCE.record(projectPath,
                listOf(File("/external/OldDeployment.kt")))
            val result = runFailureFlow(compiler, targets, deployer, projectPath)

            assertTrue(result.toString(), result.isCompileSuccess)
            assertEquals(deploySuccess, result.isDeploySuccess)
            assertEquals(if (hasChanges) listOf("Source.kt") else emptyList(), result.compiledFiles.map { File(it).name })
            assertEquals(if (hasChanges && deploySuccess) listOf("Source.kt", "PreviouslyCompiled.kt") else emptyList(),
                result.deployedFiles.map { File(it).name })
        }
    }

    @Test
    fun `device exception after successful compilation remains a deployment failure`() {
        listOf(false, true).forEach { gradle ->
            val compiler = mock<JuggCompilerHelper>()
            whenever(compiler.compile(any(), any(), any())).thenReturn(CompileTaskResult(true, gradle, false, 0))
            val targets = mock<IDeployTargetManager>()
            whenever(targets.getTargetDevices(null)).thenThrow(IllegalStateException("device lookup failed"))

            val result = runFailureFlow(compiler, targets)

            assertTrue(result.toString(), result.isCompileSuccess)
            assertFalse(result.isDeploySuccess)
            assertEquals(gradle, result.isGradleCompile)
            assertEquals("device lookup failed", result.failedReason)
        }
    }

    @Test
    fun `compiler exception remains a compilation failure`() {
        val compiler = mock<JuggCompilerHelper>()
        whenever(compiler.compile(any(), any(), any())).thenThrow(IllegalStateException("compiler failed"))

        val result = runFailureFlow(compiler, mock())

        assertFalse(result.isCompileSuccess)
        assertFalse(result.isDeploySuccess)
        assertEquals("compiler failed", result.failedReason)
    }

    @Test
    fun `exception during fallback does not reuse the previous successful compilation`() {
        val compiler = mock<JuggCompilerHelper>()
        whenever(compiler.compile(any(), any(), any())).thenReturn(CompileTaskResult(true, false, false, 0))
            .thenThrow(IllegalStateException("fallback compiler failed"))
        val device = mock<IDevice>()
        whenever(device.name).thenReturn("test device")
        whenever(device.serialNumber).thenReturn("test-serial")
        whenever(device.version).thenReturn(com.sickworm.intellij.jugg.deploy.api.AndroidVersion(30))
        whenever(device.clientCount).thenReturn(0)
        val targets = mock<IDeployTargetManager>()
        whenever(targets.getTargetDevices(null)).thenReturn(listOf(device))
        val deployer = mock<JuggDeployerHelper>()
        whenever(deployer.deploy(any())).thenReturn(DeployTaskResult(false, 0, true,
            JuggDeployData.DeployType.HOT_RELOAD, "deploy failed"))
        val previousFallback = JuggSettings.isAutoFallbackToGradleWhenDeployError
        try {
            JuggSettings.isAutoFallbackToGradleWhenDeployError = true

            val result = runFailureFlow(compiler, targets, deployer)

            assertFalse(result.toString(), result.isCompileSuccess)
            assertEquals("fallback compiler failed", result.failedReason)
            Mockito.verify(compiler, Mockito.times(2)).compile(any(), any(), any())
        } finally {
            JuggSettings.isAutoFallbackToGradleWhenDeployError = previousFallback
        }
    }

    @Test
    fun `normal missing device result preserves successful compilation`() {
        val compiler = mock<JuggCompilerHelper>()
        whenever(compiler.compile(any(), any(), any())).thenReturn(CompileTaskResult(true, true, false, 0))
        val targets = mock<IDeployTargetManager>()
        whenever(targets.getTargetDevices(null)).thenReturn(emptyList())

        val result = runFailureFlow(compiler, targets)

        assertTrue(result.isCompileSuccess)
        assertFalse(result.isDeploySuccess)
        assertEquals("No device found. Stop installing.", result.failedReason)
    }

    private fun runFailureFlow(compiler: JuggCompilerHelper, targets: IDeployTargetManager,
        deployer: JuggDeployerHelper = mock(), projectPath: String = temporaryFolder.newFolder().absolutePath): RunResult {
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectPath)
        val toolWindowManager = mock<ToolWindowManager>()
        whenever(project.getService(ToolWindowManager::class.java)).thenReturn(toolWindowManager)
        JuggLogger.register(project, File(project.basePath!!, "logs"))
        val handler = mock<CompileUiHandler>()
        val processHandler = mock<IProcessHandler>()
        val progressIndicator = mock<ProgressIndicator>()
        whenever(handler.processHandler).thenReturn(processHandler)
        whenever(handler.progressIndicator).thenReturn(progressIndicator)
        val options = mock<JuggGradleCompileOptions>()
        whenever(options.projectRootPath).thenReturn(projectPath)
        val task = JuggRunningTask(options, project, mock(), targets, mock(), mock(), mock(), compiler,
            deployer, {}, handler, JuggControlPanelModel(),
            lastCompileProjectRegistry = mock(), logger = mock(),
            taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(
                com.sickworm.intellij.jugg.project.runtime.JuggPathManager(File(projectPath))),
            projectCustomConfigManager = mock(), recoverAfterRuntimeOwnerChange = { false }, projectModuleCount = 0)
        try {
            task.run(mock<ProgressIndicator>())
            SwingUtilities.invokeAndWait { }
            val result = org.mockito.kotlin.argumentCaptor<RunResult>()
            Mockito.verify(handler).onEnd(result.capture())
            return result.firstValue
        } finally {
            JuggLogger.unregister(project)
        }
    }

    @Test
    fun `compile event title should distinguish selected path and no-op compile`() {
        assertEquals("Incremental compile completed", buildCompileEventTitle(false, true, false, true))
        assertEquals("Gradle compile completed", buildCompileEventTitle(true, true, false, true))
        assertEquals("Incremental compile failed", buildCompileEventTitle(false, false, false, true))
        assertEquals("Gradle compile failed", buildCompileEventTitle(true, false, false, true))
        assertEquals("Incremental compile canceled", buildCompileEventTitle(false, false, true, true))
        assertEquals("No compile needed", buildCompileEventTitle(false, true, false, false))
    }

    @Test
    fun `gradle compile install success uses BUILD_AND_INSTALL headline`() {
        val lines = buildDeploySuccessLogLines(
            deployType = JuggDeployData.DeployType.INSTALL,
            isGradleCompile = true,
            totalTimeMillis = 13_000,
        )

        assertEquals("\nGradle BUILD_AND_INSTALL SUCCESSFUL in 13s.", lines.headline)
        assertEquals("App launched.", lines.followUp)
    }

    @Test
    fun `incremental recover install success uses Jugg INSTALL headline`() {
        val lines = buildDeploySuccessLogLines(
            deployType = JuggDeployData.DeployType.INSTALL,
            isGradleCompile = false,
            totalTimeMillis = 2_827,
        )

        assertEquals("\nJugg INSTALL SUCCESSFUL in 2s.", lines.headline)
        assertEquals("App launched.", lines.followUp)
    }

    @Test
    fun `incremental hot reload success keeps Jugg deploy headline`() {
        val lines = buildDeploySuccessLogLines(
            deployType = JuggDeployData.DeployType.HOT_RELOAD,
            isGradleCompile = false,
            totalTimeMillis = 5_000,
        )

        assertEquals("\nJugg HOT_RELOAD SUCCESSFUL in 5s.", lines.headline)
        assertEquals("App deployed.", lines.followUp)
    }

    @Test
    fun `hot fix success reports app restarted`() {
        val lines = buildDeploySuccessLogLines(
            deployType = JuggDeployData.DeployType.HOT_FIX,
            isGradleCompile = false,
            totalTimeMillis = 1_000,
        )

        assertEquals("\nJugg HOT_FIX SUCCESSFUL in 1s.", lines.headline)
        assertEquals("App restarted.", lines.followUp)
    }

    @Test
    fun `first task start creates run tool window without activating it`() {
        val handler = Mockito.mock(CompileUiHandler::class.java)

        prepareRunToolWindowOnTaskStart(isFirstTimeRun = true, handler)

        Mockito.verify(handler).ensureRunWindowCreated()
        Mockito.verify(handler, Mockito.never()).showRunWindow()
    }

    @Test
    fun `non-first task start does not touch run tool window`() {
        val handler = Mockito.mock(CompileUiHandler::class.java)

        prepareRunToolWindowOnTaskStart(isFirstTimeRun = false, handler)

        Mockito.verify(handler, Mockito.never()).ensureRunWindowCreated()
        Mockito.verify(handler, Mockito.never()).showRunWindow()
    }

    @Test
    fun `checkAndMarkFirstRun returns true on first call and false on subsequent calls for same project`() {
        JuggRunningTask.resetHasRunProjects()
        val project1 = Mockito.mock(com.intellij.openapi.project.Project::class.java)
        Mockito.`when`(project1.basePath).thenReturn("/path/to/project1")

        assertTrue(JuggRunningTask.checkAndMarkFirstRun(project1))
        assertFalse(JuggRunningTask.checkAndMarkFirstRun(project1))

        val project2 = Mockito.mock(com.intellij.openapi.project.Project::class.java)
        Mockito.`when`(project2.basePath).thenReturn("/path/to/project2")
        assertTrue(JuggRunningTask.checkAndMarkFirstRun(project2))
    }

    @Test
    fun `checkAndMarkFirstRun resets when same project path is reopened as a new project instance`() {
        JuggRunningTask.resetHasRunProjects()
        val firstOpen = Mockito.mock(com.intellij.openapi.project.Project::class.java)
        Mockito.`when`(firstOpen.basePath).thenReturn("/path/to/project1")
        val reopened = Mockito.mock(com.intellij.openapi.project.Project::class.java)
        Mockito.`when`(reopened.basePath).thenReturn("/path/to/project1")

        assertTrue(JuggRunningTask.checkAndMarkFirstRun(firstOpen))
        assertFalse(JuggRunningTask.checkAndMarkFirstRun(firstOpen))
        assertTrue(JuggRunningTask.checkAndMarkFirstRun(reopened))
    }

    @Test
    fun `clearFirstRun resets first run state for closed project`() {
        JuggRunningTask.resetHasRunProjects()
        val project = Mockito.mock(com.intellij.openapi.project.Project::class.java)
        Mockito.`when`(project.basePath).thenReturn("/path/to/project1")

        assertTrue(JuggRunningTask.checkAndMarkFirstRun(project))
        assertFalse(JuggRunningTask.checkAndMarkFirstRun(project))

        JuggRunningTask.clearFirstRun(project)
        assertTrue(JuggRunningTask.checkAndMarkFirstRun(project))
    }

    @Test
    fun `normal run detaches process when task stops`() {
        assertTrue(shouldDetachProcessOnTaskStop(isProcessCanceled = false))
    }

    @Test
    fun `debug run detaches jugg process when task stops`() {
        assertTrue(shouldDetachProcessOnTaskStop(isProcessCanceled = false))
    }

    @Test
    fun `canceled run does not detach process again when task stops`() {
        assertFalse(shouldDetachProcessOnTaskStop(isProcessCanceled = true))
    }

    @Test
    fun `failure upload requires enabled eligible and unmatched exclusion`() {
        assertFalse(shouldAutoUploadFailureLogs(false, true, null, "compile failed"))
        assertFalse(shouldAutoUploadFailureLogs(true, false, null, "compile failed"))
        assertTrue(shouldAutoUploadFailureLogs(true, true, null, "compile failed"))
        assertTrue(shouldAutoUploadFailureLogs(true, true, "", "compile failed"))
        assertTrue(shouldAutoUploadFailureLogs(true, true, "OutOfMemoryError", "compile failed"))
        assertFalse(shouldAutoUploadFailureLogs(true, true, "(?i)compile failed", "Compile Failed"))
    }

    @Test
    fun `invalid exclusion regex disables failure upload`() {
        assertFalse(shouldAutoUploadFailureLogs(true, true, "[", "compile failed"))
    }

    @Test
    fun `failure upload eligibility follows final run boundary`() {
        val compileFailed = RunResult(false, false, false, false)
        val deployFailed = RunResult(false, true, false, false)
        val canceled = RunResult(false, false, false, true)
        val succeeded = RunResult(false, true, true, false)

        assertTrue(isFailureLogUploadEligible(compileFailed, hasAttemptedDeploy = false))
        assertTrue(isFailureLogUploadEligible(deployFailed, hasAttemptedDeploy = true))
        assertFalse(isFailureLogUploadEligible(deployFailed, hasAttemptedDeploy = false))
        assertFalse(isFailureLogUploadEligible(canceled, hasAttemptedDeploy = true))
        assertFalse(isFailureLogUploadEligible(succeeded, hasAttemptedDeploy = true))
    }

    @Test
    fun `deploy failure reason excludes successful devices`() {
        val results = listOf(
            DeployTaskResult(isSuccess = true, costTime = 1),
            DeployTaskResult(isSuccess = false, costTime = 1, failedReason = "real failure"),
        )

        assertEquals("real failure", buildDeployFailureReason(results))
    }

    @Test
    fun `final compile failure triggers automatic log upload once`() {
        val project = Mockito.mock(Project::class.java)
        Mockito.`when`(project.basePath).thenReturn(temporaryFolder.root.absolutePath)
        JuggLogger.register(project, temporaryFolder.newFolder("logs"))
        try {
            val server = Mockito.mock(JuggServer::class.java) { call ->
                if (call.method.name == "reportRunFailure") call.callRealMethod()
                else org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
            }
            val compileHelper = Mockito.mock(JuggCompilerHelper::class.java)
            whenever(compileHelper.compile(any(), any(), any())).thenReturn(
                CompileTaskResult.incrementalFailed(false, "compile failed"),
            )
            val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
            Mockito.`when`(deployTargetManager.getSelectedDevices()).thenReturn(emptyList())
            val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
            val lastCompileProjectRegistry = Mockito.mock(ILastCompileProjectRegistry::class.java)
            val options = Mockito.mock(JuggGradleCompileOptions::class.java)
            Mockito.`when`(options.projectRootPath).thenReturn(temporaryFolder.root.absolutePath)
            val task = JuggRunningTask(
                options = options,
                project = project,
                juggServer = server,
                deployTargetManager = deployTargetManager,
                dependencyChangeManager = dependencyChangeManager,
                statusManager = JuggRunningTaskStatusManager(),
                deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
                juggCompileHelper = compileHelper,
                juggDeployHelper = Mockito.mock(JuggDeployerHelper::class.java),
                initIncrementalCompileTask = {},
                baseCompileUiHandler = CompileUiHandler.DEFAULT,
                eventModel = JuggControlPanelModel(),
                lastCompileProjectRegistry = lastCompileProjectRegistry,
                logger = JuggLogger.getInstance(project, "JuggRunningTaskTest"),
                taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(
                    com.sickworm.intellij.jugg.project.runtime.JuggPathManager(temporaryFolder.root)),
                projectCustomConfigManager = mock(), recoverAfterRuntimeOwnerChange = { false },
                autoUploadFailureLogs = true,
                projectModuleCount = 0,
            )

            task.run(Mockito.mock(ProgressIndicator::class.java))

            Mockito.verify(server, Mockito.times(1)).uploadFailureLogs("compile failed", null, 0)

            Mockito.reset(server, compileHelper)
            whenever(compileHelper.compile(any(), any(), any())).thenThrow(IllegalStateException("project state invalid"))
            task.run(Mockito.mock(ProgressIndicator::class.java))

            Mockito.verify(server).uploadFailureLogs("java.lang.IllegalStateException: project state invalid", null, 0)
        } finally {
            JuggLogger.unregister(project)
        }
    }

    @Test
    fun `owner switch info log during recovery is forwarded to run console`() {
        val projectPath = temporaryFolder.newFolder().absolutePath
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectPath)
        val toolWindowManager = mock<ToolWindowManager>()
        whenever(project.getService(ToolWindowManager::class.java)).thenReturn(toolWindowManager)
        JuggLogger.register(project, File(projectPath, "logs"))
        try {
            val compiler = mock<JuggCompilerHelper>()
            whenever(compiler.compile(any(), any(), any())).thenReturn(CompileTaskResult(true, true, false, 0))
            val targets = mock<IDeployTargetManager>()
            whenever(targets.getTargetDevices(null)).thenReturn(emptyList())
            val handler = mock<CompileUiHandler>()
            val consoleLines = mutableListOf<String>()
            val processHandler = mock<IProcessHandler>()
            Mockito.doAnswer { invocation ->
                consoleLines.add(invocation.getArgument<String>(0))
                null
            }.whenever(processHandler).notifyTextAvailable(any(), any())
            whenever(handler.processHandler).thenReturn(processHandler)
            whenever(handler.progressIndicator).thenReturn(mock())
            val options = mock<JuggGradleCompileOptions>()
            whenever(options.projectRootPath).thenReturn(projectPath)
            val taskLogger = JuggLogger.getInstance(project, "JuggManager")
            val task = JuggRunningTask(
                options = options,
                project = project,
                juggServer = mock(),
                deployTargetManager = targets,
                dependencyChangeManager = mock(),
                statusManager = mock(),
                deployHistoryManager = mock(),
                juggCompileHelper = compiler,
                juggDeployHelper = mock(),
                initIncrementalCompileTask = {},
                baseCompileUiHandler = handler,
                eventModel = JuggControlPanelModel(),
                lastCompileProjectRegistry = mock(),
                logger = JuggLogger.getInstance(project, "JuggRunningTask"),
                taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(
                    com.sickworm.intellij.jugg.project.runtime.JuggPathManager(File(projectPath))),
                projectCustomConfigManager = mock(),
                recoverAfterRuntimeOwnerChange = {
                    taskLogger.info("Recovering project state after runtime ownership changed: idea -> idea")
                    true
                },
                projectModuleCount = 0,
            )

            task.run(mock())
            SwingUtilities.invokeAndWait { }

            assertTrue(
                "Expected ownership recovery info in console, got: $consoleLines",
                consoleLines.any { it.contains("Recovering project state after runtime ownership changed: idea -> idea") },
            )
        } finally {
            JuggLogger.unregister(project)
        }
    }

    @Test
    fun `recovery exception still calls onEnd detaches process and resets running state`() {
        val projectPath = temporaryFolder.newFolder().absolutePath
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectPath)
        JuggLogger.register(project, File(projectPath, "logs"))
        try {
            val handler = mock<CompileUiHandler>()
            val processHandler = FakeProcessHandler()
            whenever(handler.processHandler).thenReturn(processHandler)
            val indicator = mock<ProgressIndicator>()
            val dependencyChangeManager = mock<IDependencyChangeManager>()
            val statusManager = mock<com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager>()
            val controlPanelController = mock<JuggControlPanelController>()
            val options = mock<JuggGradleCompileOptions>()
            whenever(options.projectRootPath).thenReturn(projectPath)
            val task = JuggRunningTask(
                options = options,
                project = project,
                juggServer = mock(),
                deployTargetManager = mock(),
                dependencyChangeManager = dependencyChangeManager,
                statusManager = statusManager,
                deployHistoryManager = mock(),
                juggCompileHelper = mock(),
                juggDeployHelper = mock(),
                initIncrementalCompileTask = {},
                baseCompileUiHandler = handler,
                eventModel = JuggControlPanelModel(),
                taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(
                    com.sickworm.intellij.jugg.project.runtime.JuggPathManager(File(projectPath))),
                projectCustomConfigManager = mock(),
                recoverAfterRuntimeOwnerChange = { throw IllegalStateException("recovery failed") },
                lastCompileProjectRegistry = mock(),
                logger = mock(),
                controlPanelController = controlPanelController,
                projectModuleCount = 0,
            )

            task.run(indicator)

            val resultCaptor = org.mockito.kotlin.argumentCaptor<RunResult>()
            Mockito.verify(handler).onEnd(resultCaptor.capture())
            assertFalse(resultCaptor.firstValue.isCompileSuccess)
            assertFalse(resultCaptor.firstValue.isDeploySuccess)
            assertFalse(resultCaptor.firstValue.isCancel)
            assertEquals("recovery failed", resultCaptor.firstValue.failedReason)
            assertEquals(1, processHandler.detachCount.get())
            Mockito.verify(indicator).stop()
            assertFalse(task.isRunning)
            Mockito.verify(dependencyChangeManager, Mockito.never()).onEndBuilding(any(), any())
            Mockito.verify(statusManager, Mockito.never()).setHasRun(any())
            Mockito.verify(controlPanelController, Mockito.atLeastOnce()).refresh()
        } finally {
            JuggLogger.unregister(project)
        }
    }

    @Test
    fun `project lock acquisition failure still calls onEnd detaches process and resets running state`() {
        val projectDir = temporaryFolder.newFolder()
        val projectPath = projectDir.absolutePath
        val pathManager = com.sickworm.intellij.jugg.project.runtime.JuggPathManager(projectDir)
        // Turning the lock file path into a directory deterministically triggers IOException during lock acquisition.
        assertTrue(pathManager.runtimeLockFile.mkdirs())

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectPath)
        val handler = mock<CompileUiHandler>()
        val processHandler = FakeProcessHandler()
        whenever(handler.processHandler).thenReturn(processHandler)
        val indicator = mock<ProgressIndicator>()
        val dependencyChangeManager = mock<IDependencyChangeManager>()
        val statusManager = mock<com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager>()
        val controlPanelController = mock<JuggControlPanelController>()
        val options = mock<JuggGradleCompileOptions>()
        whenever(options.projectRootPath).thenReturn(projectPath)
        val task = JuggRunningTask(
            options = options,
            project = project,
            juggServer = mock(),
            deployTargetManager = mock(),
            dependencyChangeManager = dependencyChangeManager,
            statusManager = statusManager,
            deployHistoryManager = mock(),
            juggCompileHelper = mock(),
            juggDeployHelper = mock(),
            initIncrementalCompileTask = {},
            baseCompileUiHandler = handler,
            eventModel = JuggControlPanelModel(),
            taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(pathManager),
            projectCustomConfigManager = mock(),
            recoverAfterRuntimeOwnerChange = { false },
            lastCompileProjectRegistry = mock(),
            logger = mock(),
            controlPanelController = controlPanelController,
            projectModuleCount = 0,
        )

        task.run(indicator)

        val resultCaptor = org.mockito.kotlin.argumentCaptor<RunResult>()
        Mockito.verify(handler).onEnd(resultCaptor.capture())
        assertFalse(resultCaptor.firstValue.isCompileSuccess)
        assertFalse(resultCaptor.firstValue.isDeploySuccess)
        assertFalse(resultCaptor.firstValue.isCancel)
        assertTrue(!resultCaptor.firstValue.failedReason.isNullOrBlank())
        assertEquals(1, processHandler.detachCount.get())
        Mockito.verify(indicator).stop()
        assertFalse(task.isRunning)
        Mockito.verify(dependencyChangeManager, Mockito.never()).onEndBuilding(any(), any())
        Mockito.verify(statusManager, Mockito.never()).setHasRun(any())
        Mockito.verify(statusManager, Mockito.never()).resetHasRun()
        Mockito.verify(controlPanelController, Mockito.atLeastOnce()).refresh()
    }

    @Test
    fun `log listener setup failure still calls onEnd detaches process and resets running state`() {
        val projectPath = temporaryFolder.newFolder().absolutePath
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectPath)
        // Intentionally omit JuggLogger.register(project, ...) so listenProjectLog fails before compile starts.
        val handler = mock<CompileUiHandler>()
        val processHandler = FakeProcessHandler()
        whenever(handler.processHandler).thenReturn(processHandler)
        val indicator = mock<ProgressIndicator>()
        val dependencyChangeManager = mock<IDependencyChangeManager>()
        val options = mock<JuggGradleCompileOptions>()
        whenever(options.projectRootPath).thenReturn(projectPath)
        val task = JuggRunningTask(
            options = options,
            project = project,
            juggServer = mock(),
            deployTargetManager = mock(),
            dependencyChangeManager = dependencyChangeManager,
            statusManager = mock(),
            deployHistoryManager = mock(),
            juggCompileHelper = mock(),
            juggDeployHelper = mock(),
            initIncrementalCompileTask = {},
            baseCompileUiHandler = handler,
            eventModel = JuggControlPanelModel(),
            taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(
                com.sickworm.intellij.jugg.project.runtime.JuggPathManager(File(projectPath))),
            projectCustomConfigManager = mock(),
            recoverAfterRuntimeOwnerChange = { false },
            lastCompileProjectRegistry = mock(),
            logger = mock(),
            projectModuleCount = 0,
        )

        task.run(indicator)

        val resultCaptor = org.mockito.kotlin.argumentCaptor<RunResult>()
        Mockito.verify(handler).onEnd(resultCaptor.capture())
        assertFalse(resultCaptor.firstValue.isCompileSuccess)
        assertFalse(resultCaptor.firstValue.isDeploySuccess)
        assertTrue(resultCaptor.firstValue.failedReason.orEmpty().contains("not registered"))
        assertEquals(1, processHandler.detachCount.get())
        Mockito.verify(indicator).stop()
        assertFalse(task.isRunning)
        Mockito.verify(dependencyChangeManager, Mockito.never()).onEndBuilding(any(), any())
    }

    @Test
    fun `queued task waiting for project lock reports running and aborts cleanly when canceled`() {
        val projectDir = temporaryFolder.newFolder()
        val projectPath = projectDir.absolutePath
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectPath)
        JuggLogger.register(project, File(projectPath, "logs"))

        val taskRunnerManager = com.sickworm.intellij.jugg.createTestTaskRunnerManager(
            com.sickworm.intellij.jugg.project.runtime.JuggPathManager(projectDir))
        val compiler = mock<JuggCompilerHelper>()
        val handler = mock<CompileUiHandler>()
        val processHandler = FakeProcessHandler()
        whenever(handler.processHandler).thenReturn(processHandler)
        val indicator = mock<ProgressIndicator>()
        val dependencyChangeManager = mock<IDependencyChangeManager>()
        val statusManager = mock<com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager>()
        val options = mock<JuggGradleCompileOptions>()
        whenever(options.projectRootPath).thenReturn(projectPath)
        val recoveryCalled = AtomicBoolean(false)
        val task = JuggRunningTask(
            options = options,
            project = project,
            juggServer = mock(),
            deployTargetManager = mock(),
            dependencyChangeManager = dependencyChangeManager,
            statusManager = statusManager,
            deployHistoryManager = mock(),
            juggCompileHelper = compiler,
            juggDeployHelper = mock(),
            initIncrementalCompileTask = {},
            baseCompileUiHandler = handler,
            eventModel = JuggControlPanelModel(),
            taskRunnerManager = taskRunnerManager,
            projectCustomConfigManager = mock(),
            recoverAfterRuntimeOwnerChange = {
                recoveryCalled.set(true)
                false
            },
            lastCompileProjectRegistry = mock(),
            logger = mock(),
            projectModuleCount = 0,
        )

        val lockHeldLatch = CountDownLatch(1)
        val releaseLockLatch = CountDownLatch(1)
        val onFinishLatch = CountDownLatch(1)
        val uncaughtError = AtomicReference<Throwable?>(null)
        val holderThread = Thread({
            taskRunnerManager.runProjectWriteLocked("Outer Task") {
                lockHeldLatch.countDown()
                releaseLockLatch.await(5, TimeUnit.SECONDS)
            }
        }, "test-lock-holder")
        val taskThread = Thread({
            try {
                task.run(indicator)
            } catch (t: Throwable) {
                uncaughtError.set(t)
            }
        }, "test-queued-jugg-task")

        try {
            holderThread.start()
            assertTrue("Outer task should acquire project lock", lockHeldLatch.await(5, TimeUnit.SECONDS))

            taskThread.start()
            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadlineNanos) {
                if (taskThread.state == Thread.State.WAITING &&
                    taskThread.stackTrace.any { it.methodName == "runProjectWriteLocked" }
                ) {
                    break
                }
                Thread.yield()
            }
            assertEquals("Queued task thread should be waiting for project lock", Thread.State.WAITING, taskThread.state)

            assertTrue("Queued task waiting for project lock must report isRunning=true", task.isRunning)

            task.cancel { onFinishLatch.countDown() }
            assertEquals("onFinish should wait until queued task finishes", 1L, onFinishLatch.count)
            assertTrue(processHandler.isCanceledByNextTask)
            assertTrue(processHandler.isCanceled)

            releaseLockLatch.countDown()
            taskThread.join(5_000)
            holderThread.join(5_000)

            assertEquals(null, uncaughtError.get())
            assertTrue("onFinish callback must run after queued task cancels", onFinishLatch.await(5, TimeUnit.SECONDS))
            assertFalse(task.isRunning)
            assertFalse("Recovery must not run for a task canceled while queued", recoveryCalled.get())
            Mockito.verify(compiler, Mockito.never()).compile(any(), any(), any())
            val resultCaptor = org.mockito.kotlin.argumentCaptor<RunResult>()
            Mockito.verify(handler).onEnd(resultCaptor.capture())
            assertTrue(resultCaptor.firstValue.isCancel)
            assertFalse(resultCaptor.firstValue.isCompileSuccess)
            assertFalse(resultCaptor.firstValue.isDeploySuccess)
            assertEquals(1, processHandler.detachCount.get())
            Mockito.verify(indicator).stop()
            Mockito.verify(dependencyChangeManager, Mockito.never()).onStartBuilding()
            Mockito.verify(dependencyChangeManager, Mockito.never()).onEndBuilding(any(), any())
            Mockito.verify(statusManager, Mockito.never()).setHasRun(any())
        } finally {
            releaseLockLatch.countDown()
            taskThread.join(5_000)
            holderThread.join(5_000)
            JuggLogger.unregister(project)
        }
    }

    private class FakeProcessHandler : IProcessHandler {
        private val canceled = AtomicBoolean(false)
        val detachCount = AtomicInteger(0)
        override var isCanceledByNextTask: Boolean = false
        override val isCanceled: Boolean get() = canceled.get()
        override var cancelAction: (() -> Unit)? = null
        override fun notifyTextAvailable(text: String, outputType: Key<*>) = Unit
        override fun detachProcess() {
            detachCount.incrementAndGet()
            canceled.set(true)
            cancelAction?.invoke()
        }
        override fun destroyProcess() = detachProcess()
    }
}
