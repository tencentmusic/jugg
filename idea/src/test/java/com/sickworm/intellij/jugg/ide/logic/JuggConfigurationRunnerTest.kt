package com.sickworm.intellij.jugg.ide.logic

import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.ExecutorRegistry
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.RunContentManager
import com.intellij.mock.MockApplication
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.ai.mcp.RunLogCollector
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.instrument.InstrumentationEvent
import com.sickworm.intellij.jugg.diagnostics.AskAiInvestigation
import com.sickworm.intellij.jugg.ide.JuggConfigurationType
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.bean.IProcessHandler
import com.sickworm.intellij.jugg.ide.ui.ProcessHandlerLoggerWrapper
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.awt.AWTEvent
import java.awt.EventQueue
import java.awt.Toolkit
import java.awt.event.InvocationEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JPanel

class JuggConfigurationRunnerTest {
    @Test
    fun `selected Jugg configuration is used`() {
        val settings = createJuggSettings("jugg:app:qaDebug", "./gradlew :app:assembleQaDebug")
        val historySettings = createJuggSettings("jugg:app:prodDebug", "./gradlew :app:assembleProdDebug")

        val result = findJuggRunConfiguration(
            settings,
            listOf(historySettings, settings),
            FullBuildInfo("./gradlew :app:assembleProdDebug", BuildTarget.APP, 1L),
            buildTargetOverride = null,
        )

        assertSame(settings, result?.first)
    }

    @Test
    fun `last full build command and target match is preferred`() {
        val appSettings = createJuggSettings("jugg:app", "./gradlew :app:assembleDebug")
        val androidTestSettings = createJuggSettings(
            "jugg:app:androidTest",
            "./gradlew :app:assembleDebug",
            BuildTarget.ANDROID_TEST,
        )

        val result = findJuggRunConfiguration(
            selectedSettings = null,
            candidateSettings = listOf(appSettings, androidTestSettings),
            fullBuildInfo = FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.ANDROID_TEST, 1L),
            buildTargetOverride = null,
        )

        assertSame(androidTestSettings, result?.first)
    }

    @Test
    fun `last full build command match is used when target does not match`() {
        val firstSettings = createJuggSettings("jugg:first", "./gradlew :first:assembleDebug")
        val commandSettings = createJuggSettings("jugg:app", "./gradlew :app:assembleDebug")

        val result = findJuggRunConfiguration(
            selectedSettings = null,
            candidateSettings = listOf(firstSettings, commandSettings),
            fullBuildInfo = FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.ANDROID_TEST, 1L),
            buildTargetOverride = null,
        )

        assertSame(commandSettings, result?.first)
    }

    @Test
    fun `first Jugg configuration is used when selection and history do not match`() {
        val selectedSettings = mock<RunnerAndConfigurationSettings>()
        val firstSettings = createJuggSettings("jugg:first", "./gradlew :first:assembleDebug")
        val secondSettings = createJuggSettings("jugg:second", "./gradlew :second:assembleDebug")
        whenever(selectedSettings.configuration).thenReturn(mock<RunConfiguration>())

        val result = findJuggRunConfiguration(
            selectedSettings,
            listOf(firstSettings, secondSettings),
            FullBuildInfo("./gradlew :missing:assembleDebug", BuildTarget.APP, 1L),
            buildTargetOverride = null,
        )

        assertSame(firstSettings, result?.first)
    }

    private fun createJuggSettings(
        name: String,
        compileCommand: String,
        buildTarget: BuildTarget = BuildTarget.APP,
    ): RunnerAndConfigurationSettings {
        val runConfiguration = mock<JuggRunConfiguration>()
        val settings = mock<RunnerAndConfigurationSettings>()
        val options = JuggRunConfigurationOptions().apply {
            this.compileCommand = compileCommand
            enableAndroidTest = buildTarget == BuildTarget.ANDROID_TEST
        }
        whenever(settings.name).thenReturn(name)
        whenever(settings.configuration).thenReturn(runConfiguration)
        whenever(runConfiguration.state).thenReturn(options)

        return settings
    }

    @Test
    fun `androidTest sink hides device suite`() {
        val processHandler = CapturingProcessHandler()
        val bridge = createAndroidTestBridge(processHandler)
        val sink = createAndroidTestEventSink(bridge, "Pixel_9", showDeviceSuite = false)

        sink(InstrumentationEvent.TestStarted("com.example.FooTest", "testBar"))
        sink(InstrumentationEvent.TestFinished("com.example.FooTest", "testBar", InstrumentationEvent.TestResult.OK, null))
        sink(InstrumentationEvent.SuiteFinished(1, 0, 0))

        assertFalse(processHandler.lines.any { it.contains("name='Pixel_9'") })
        assertTrue(processHandler.lines.any { it.contains("name='FooTest'") })
        assertTrue(processHandler.lines.any { it.contains("locationHint='java:suite://com.example.FooTest'") })
    }

    @Test
    fun `androidTest sink shows device suite when enabled`() {
        val processHandler = CapturingProcessHandler()
        val bridge = createAndroidTestBridge(processHandler)
        val sink = createAndroidTestEventSink(bridge, "Pixel_9", showDeviceSuite = true)

        sink(InstrumentationEvent.TestStarted("com.example.FooTest", "testBar"))
        sink(InstrumentationEvent.TestFinished("com.example.FooTest", "testBar", InstrumentationEvent.TestResult.OK, null))
        sink(InstrumentationEvent.SuiteFinished(1, 0, 0))

        assertTrue(processHandler.lines.any { it.contains("testSuiteStarted") && it.contains("name='Pixel_9'") })
        assertTrue(processHandler.lines.any { it.contains("testSuiteFinished") && it.contains("name='Pixel_9'") })
    }

    @Test
    fun `run content descriptor does not activate tool window when added`() {
        val consoleView = Mockito.mock(ConsoleView::class.java)
        val processHandler = Mockito.mock(ProcessHandler::class.java)
        val executionResult = Mockito.mock(ExecutionResult::class.java)
        Mockito.`when`(consoleView.component).thenReturn(JPanel())
        Mockito.`when`(executionResult.executionConsole).thenReturn(consoleView)
        Mockito.`when`(executionResult.processHandler).thenReturn(processHandler)

        val descriptor = createRunContentDescriptor(executionResult, "jugg:default")

        assertFalse(descriptor.isActivateToolWindowWhenAdded)
    }

    @Test
    fun `disabled project log listener does not write plugin logs into process output`() {
        val processHandler = CapturingProcessHandler()
        val listener = ProcessHandlerLoggerWrapper(processHandler, isOutputEnabled = false)

        listener.info("Show Jugg androidTest gutter: path=/tmp/AppUiInstrumentedTest.kt")
        listener.warn("Plugin warning", null)

        assertFalse(processHandler.lines.any { it.contains("Show Jugg androidTest gutter") })
        assertFalse(processHandler.lines.any { it.contains("Plugin warning") })
    }

    @Test
    fun `run project log listener writes compile logs into process output`() {
        val processHandler = CapturingProcessHandler()
        val listener = createRunProjectLogListener(processHandler)

        listener.info("Jugg compile started.")
        listener.info("Compile files:\nKotlin:TestCaseScope.kt")
        listener.warn("/tmp/TestCaseScope.kt:18:25: error: unresolved reference 'PreconditionFailedException'.", null)
        listener.info("Compile finished in 1s, all: 8, success: 0, failure: 8.")
        listener.warn("\nFound incremental compile error. Please see logs for details.", null)

        assertTrue(processHandler.lines.any { it.contains("Jugg compile started.") })
        assertTrue(processHandler.lines.any { it.contains("Kotlin:TestCaseScope.kt") })
        assertTrue(processHandler.lines.any { it.contains("unresolved reference") })
        assertTrue(processHandler.lines.any { it.contains("Compile finished in 1s") })
        assertTrue(processHandler.lines.any { it.contains("Found incremental compile error") })
    }

    @Test
    fun `mcp log collector keeps logs without source-specific filtering`() {
        val collector = RunLogCollector()

        collector.warn("\nFound incremental compile error. Please see logs for details.", null)
        collector.warn("Run again directly will fall back to gradle compile.\n", null)
        collector.warn("Final compile exception", IllegalStateException("missing symbol"))

        val logs = collector.getAllLogs()
        assertTrue(logs.contains("Found incremental compile error"))
        assertTrue(logs.contains("Run again directly will fall back to gradle compile."))
        assertTrue(logs.contains("Final compile exception"))
        assertFalse(logs.contains("IllegalStateException: missing symbol"))
    }

    @Test
    fun `runFirstConfiguration returns failure instead of hanging when EDT runTask throws synchronously`() {
        ensureDefaultRunExecutorRegistered()
        val projectDir = Files.createTempDirectory("jugg-config-runner-throw").toFile()
        val executorService = Executors.newSingleThreadExecutor()
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)
        JuggLogger.register(project, projectDir.resolve("logs"))
        try {
            val runManager = mock<RunManager>()
            val runContentManager = mock<RunContentManager>()
            val settings = createJuggSettings("jugg:app", "./gradlew :app:assembleDebug")
            whenever(project.getService(RunManager::class.java)).thenReturn(runManager)
            whenever(project.getService(RunContentManager::class.java)).thenReturn(runContentManager)
            whenever(runManager.selectedConfiguration).thenReturn(settings)
            whenever(runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)).thenReturn(listOf(settings))

            val askAiInvestigation = mock<AskAiInvestigation>()
            whenever(askAiInvestigation.wrapCompileUiHandler(any(), any(), any(), any())).thenAnswer {
                it.getArgument<CompileUiHandler>(0)
            }
            val expectedException = JuggException.androidHomeNotFound()
            val taskCreator = mock<IJuggRunningTaskCreator>()
            whenever(taskCreator.createAndRun(any(), any(), anyOrNull())).thenAnswer { throw expectedException }

            val runner = JuggConfigurationRunner(
                project = project,
                pathManager = JuggPathManager(projectDir),
                deployHistoryManager = mock<IDeployHistoryManager>(),
                juggRunningTaskStatusManager = mock<IJuggRunningTaskStatusManager>(),
                juggRunningTaskCreator = taskCreator,
                gitFileChangesDetector = mock<GitFileChangesDetector>(),
                logger = TestGlobal.logger,
                userActions = null,
                askAiInvestigation = askAiInvestigation,
            )

            val future = executorService.submit<JuggRunInvocationResult> {
                runner.runFirstConfiguration(isRpcMode = false)
            }

            val result = try {
                future.get(3, TimeUnit.SECONDS)
            } finally {
                future.cancel(true)
            }

            verify(taskCreator).createAndRun(any(), any(), anyOrNull())
            assertFalse(result.isSuccess)
            assertEquals(expectedException.message, result.errorMessage)
            assertEquals(expectedException.message, result.runResult?.failedReason)
        } finally {
            JuggLogger.unregister(project)
            executorService.shutdownNow()
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `runFirstConfiguration does not deadlock when onEnd completes synchronously before wait`() {
        ensureDefaultRunExecutorRegistered()
        val projectDir = Files.createTempDirectory("jugg-config-runner-sync-end").toFile()
        val executorService = Executors.newSingleThreadExecutor()
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)
        JuggLogger.register(project, projectDir.resolve("logs"))
        val configResolved = AtomicBoolean(false)
        val onEndFinishedLatch = CountDownLatch(1)
        val runnerThread = AtomicReference<Thread>()
        val blockingQueue = object : EventQueue() {
            override fun postEvent(theEvent: AWTEvent) {
                super.postEvent(theEvent)
                // Delay only the runner thread's invokeLater return until EDT finishes onEnd()
                // so the caller reaches waitLock after notify() without intercepting EDT events.
                if (theEvent is InvocationEvent &&
                    Thread.currentThread() === runnerThread.get() &&
                    configResolved.compareAndSet(true, false)
                ) {
                    onEndFinishedLatch.await(3, TimeUnit.SECONDS)
                }
            }

            fun restore() {
                pop()
            }
        }
        Toolkit.getDefaultToolkit().systemEventQueue.push(blockingQueue)
        try {
            val runManager = mock<RunManager>()
            val runContentManager = mock<RunContentManager>()
            val settings = createJuggSettings("jugg:app", "./gradlew :app:assembleDebug")
            whenever(project.getService(RunManager::class.java)).thenReturn(runManager)
            whenever(project.getService(RunContentManager::class.java)).thenReturn(runContentManager)
            whenever(runManager.selectedConfiguration).thenAnswer {
                configResolved.set(true)
                settings
            }
            whenever(runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)).thenReturn(listOf(settings))

            val askAiInvestigation = mock<AskAiInvestigation>()
            whenever(askAiInvestigation.wrapCompileUiHandler(any(), any(), any(), any())).thenAnswer {
                it.getArgument<CompileUiHandler>(0)
            }
            val expectedRunResult = RunResult(
                isGradleCompile = false,
                isCompileSuccess = true,
                isDeploySuccess = true,
                isCancel = false,
            )
            val taskCreator = mock<IJuggRunningTaskCreator>()
            whenever(taskCreator.createAndRun(any(), any(), anyOrNull())).thenAnswer { invocation ->
                invocation.getArgument<CompileUiHandler>(1).onEnd(expectedRunResult)
                onEndFinishedLatch.countDown()
                mock<IJuggRunningTask>()
            }

            val runner = JuggConfigurationRunner(
                project = project,
                pathManager = JuggPathManager(projectDir),
                deployHistoryManager = mock<IDeployHistoryManager>(),
                juggRunningTaskStatusManager = mock<IJuggRunningTaskStatusManager>(),
                juggRunningTaskCreator = taskCreator,
                gitFileChangesDetector = mock<GitFileChangesDetector>(),
                logger = TestGlobal.logger,
                userActions = null,
                askAiInvestigation = askAiInvestigation,
            )

            val future = executorService.submit<JuggRunInvocationResult> {
                runnerThread.set(Thread.currentThread())
                runner.runFirstConfiguration(isRpcMode = false)
            }

            val result = try {
                future.get(3, TimeUnit.SECONDS)
            } finally {
                future.cancel(true)
            }

            assertTrue(result.isSuccess)
            assertEquals(expectedRunResult, result.runResult)
            assertNull(result.errorMessage)
        } finally {
            blockingQueue.restore()
            JuggLogger.unregister(project)
            executorService.shutdownNow()
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `runFirstConfiguration returns failure instead of hanging when async cancel callback throws`() {
        ensureDefaultRunExecutorRegistered()
        val projectDir = Files.createTempDirectory("jugg-config-runner-cancel-throw").toFile()
        val executorService = Executors.newSingleThreadExecutor()
        val cancelExecutor = Executors.newSingleThreadExecutor()
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)
        JuggLogger.register(project, projectDir.resolve("logs"))
        try {
            val runManager = mock<RunManager>()
            val runContentManager = mock<RunContentManager>()
            val settings = createJuggSettings("jugg:app", "./gradlew :app:assembleDebug")
            whenever(project.getService(RunManager::class.java)).thenReturn(runManager)
            whenever(project.getService(RunContentManager::class.java)).thenReturn(runContentManager)
            whenever(runManager.selectedConfiguration).thenReturn(settings)
            whenever(runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)).thenReturn(listOf(settings))

            val secondProcessHandler = AtomicReference<IProcessHandler>()
            val askAiInvestigation = mock<AskAiInvestigation>()
            whenever(askAiInvestigation.wrapCompileUiHandler(any(), any(), any(), any())).thenAnswer { invocation ->
                val handler = invocation.getArgument<CompileUiHandler>(0)
                secondProcessHandler.set(handler.processHandler)
                handler
            }

            val runningTask = mock<IJuggRunningTask>()
            whenever(runningTask.isRunning).thenReturn(true)
            whenever(runningTask.cancel(any())).thenAnswer { invocation ->
                val onFinish = invocation.getArgument<() -> Unit>(0)
                cancelExecutor.submit { onFinish() }
                Unit
            }

            val expectedException = JuggException.androidHomeNotFound()
            val callCount = AtomicInteger(0)
            val taskCreator = mock<IJuggRunningTaskCreator>()
            whenever(taskCreator.createAndRun(any(), any(), anyOrNull())).thenAnswer {
                if (callCount.incrementAndGet() == 1) {
                    runningTask
                } else {
                    throw expectedException
                }
            }

            val pathManager = JuggPathManager(projectDir)
            val runner = JuggConfigurationRunner(
                project = project,
                pathManager = pathManager,
                deployHistoryManager = mock<IDeployHistoryManager>(),
                juggRunningTaskStatusManager = mock<IJuggRunningTaskStatusManager>(),
                juggRunningTaskCreator = taskCreator,
                gitFileChangesDetector = mock<GitFileChangesDetector>(),
                logger = TestGlobal.logger,
                userActions = null,
                askAiInvestigation = askAiInvestigation,
            )

            // Seed an active running task so the next run goes through the async cancel callback path.
            val firstOptions = (settings.configuration as JuggRunConfiguration).state!!.toCompileOptions(pathManager)
            runner.runTask(firstOptions, mock<CompileUiHandler>(), null, null, null)

            val future = executorService.submit<JuggRunInvocationResult> {
                runner.runFirstConfiguration(isRpcMode = false)
            }

            val result = try {
                future.get(3, TimeUnit.SECONDS)
            } finally {
                future.cancel(true)
            }

            assertFalse(result.isSuccess)
            assertEquals(expectedException.message, result.errorMessage)
            assertEquals(expectedException.message, result.runResult?.failedReason)
            assertTrue(secondProcessHandler.get()?.isCanceled == true)
        } finally {
            JuggLogger.unregister(project)
            cancelExecutor.shutdownNow()
            executorService.shutdownNow()
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `runFirstConfiguration succeeds when showRunContent throws after task starts`() {
        ensureDefaultRunExecutorRegistered()
        val projectDir = Files.createTempDirectory("jugg-config-runner-ui-throw").toFile()
        val executorService = Executors.newSingleThreadExecutor()
        val taskExecutor = Executors.newSingleThreadExecutor()
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)
        JuggLogger.register(project, projectDir.resolve("logs"))
        try {
            val runManager = mock<RunManager>()
            val runContentManager = mock<RunContentManager>()
            val settings = createJuggSettings("jugg:app", "./gradlew :app:assembleDebug")
            whenever(project.getService(RunManager::class.java)).thenReturn(runManager)
            whenever(project.getService(RunContentManager::class.java)).thenReturn(runContentManager)
            whenever(runManager.selectedConfiguration).thenReturn(settings)
            whenever(runManager.getConfigurationSettingsList(JuggConfigurationType::class.java)).thenReturn(listOf(settings))
            whenever(runContentManager.showRunContent(any(), any())).thenThrow(IllegalStateException("tool window unavailable"))

            val askAiInvestigation = mock<AskAiInvestigation>()
            whenever(askAiInvestigation.wrapCompileUiHandler(any(), any(), any(), any())).thenAnswer {
                it.getArgument<CompileUiHandler>(0)
            }
            val expectedRunResult = RunResult(
                isGradleCompile = false,
                isCompileSuccess = true,
                isDeploySuccess = true,
                isCancel = false,
            )
            val taskCreator = mock<IJuggRunningTaskCreator>()
            whenever(taskCreator.createAndRun(any(), any(), anyOrNull())).thenAnswer { invocation ->
                val handler = invocation.getArgument<CompileUiHandler>(1)
                taskExecutor.submit {
                    Thread.sleep(50)
                    handler.onEnd(expectedRunResult)
                }
                mock<IJuggRunningTask>()
            }

            val runner = JuggConfigurationRunner(
                project = project,
                pathManager = JuggPathManager(projectDir),
                deployHistoryManager = mock<IDeployHistoryManager>(),
                juggRunningTaskStatusManager = mock<IJuggRunningTaskStatusManager>(),
                juggRunningTaskCreator = taskCreator,
                gitFileChangesDetector = mock<GitFileChangesDetector>(),
                logger = TestGlobal.logger,
                userActions = null,
                askAiInvestigation = askAiInvestigation,
            )

            val future = executorService.submit<JuggRunInvocationResult> {
                runner.runFirstConfiguration(isRpcMode = false)
            }

            val result = try {
                future.get(3, TimeUnit.SECONDS)
            } finally {
                future.cancel(true)
            }

            assertTrue(result.isSuccess)
            assertEquals(expectedRunResult, result.runResult)
            assertNull(result.errorMessage)
        } finally {
            JuggLogger.unregister(project)
            taskExecutor.shutdownNow()
            executorService.shutdownNow()
            projectDir.deleteRecursively()
        }
    }

    private fun ensureDefaultRunExecutorRegistered() {
        TestGlobal.init()
        val application = ApplicationManager.getApplication() as MockApplication
        if (application.getService(ExecutorRegistry::class.java) == null) {
            val registry = mock<ExecutorRegistry>()
            val executor = mock<Executor>()
            whenever(registry.getExecutorById(DefaultRunExecutor.EXECUTOR_ID)).thenReturn(executor)
            application.registerService(ExecutorRegistry::class.java, registry)
        }
    }

    private class CapturingProcessHandler : IProcessHandler {
        val lines = mutableListOf<String>()
        override var isCanceledByNextTask: Boolean = false
        override val isCanceled: Boolean = false
        override var cancelAction: (() -> Unit)? = null
        override fun notifyTextAvailable(text: String, outputType: Key<*>) {
            lines += text
        }
        override fun detachProcess() = Unit
        override fun destroyProcess() = Unit
    }
}
