package com.sickworm.intellij.jugg.diagnostics

import com.google.gson.JsonParser
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import org.junit.After
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import javax.swing.SwingUtilities

class AskAiInvestigationTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun initTestEnv() = TestGlobal.init()
    }

    @get:Rule val temporaryFolder = TemporaryFolder()
    private val investigationProjects = mutableListOf<Project>()

    @After
    fun removeInvestigationLoggers() {
        investigationProjects.forEach { JuggLogger.unregister(it) }
    }

    private fun investigationProject(): Project {
        val directory = temporaryFolder.newFolder()
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(directory.absolutePath)
        JuggLogger.register(project, File(directory, "logs"))
        investigationProjects += project
        return project
    }

    @Test
    fun `local rsync setup failure publishes one setup link without collecting investigation data`() {
        val delegate = mock<CompileUiHandler>()
        whenever(delegate.createOutputParser()).thenReturn(com.sickworm.intellij.jugg.gradle.compile.IGradleCompileClient.TerminalOutputListener.IDLE)
        val console = mock<ConsoleView>()
        Mockito.doAnswer { it.getArgument<Runnable>(0).run(); null }
            .`when`(console).performWhenNoDeferredOutput(Mockito.any(Runnable::class.java))
        val investigation = mock<AskAiInvestigation>()
        val handler = AskAiCompileUiHandler(delegate, investigationProject(), console, mock(), investigation, mock(), 123L)
        val output = handler.createOutputParser()
        val failure = com.sickworm.intellij.jugg.gradle.compile.WindowsRsyncSetupException("rsync_not_found")
        output.onWindowsRsyncSetupFailure(failure)
        output.onWindowsRsyncSetupFailure(failure)
        handler.onEnd(RunResult.FAILED)
        SwingUtilities.invokeAndWait { }
        Mockito.verify(console, Mockito.times(1)).printHyperlink(Mockito.contains("Windows rsync"), Mockito.any())
        Mockito.verifyNoInteractions(investigation)
        Mockito.verify(delegate).onEnd(RunResult.FAILED)
    }

    @Test
    fun `project disposal during investigation does not prevent the original completion callback`() {
        val project = investigationProject()
        val delegate = mock<CompileUiHandler>()
        val handler = AskAiCompileUiHandler(delegate, project, mock(), mock(), mock(), mock(), 123L)
        JuggLogger.unregister(project)

        handler.onEnd(RunResult.FAILED)

        Mockito.verify(delegate, Mockito.times(1)).onEnd(RunResult.FAILED)
    }

    @Test
    fun `incremental failure keeps task message summary without duplicating file log exception stacks`() {
        val project = investigationProject()
        val console = mock<ConsoleView>()
        val investigation = mock<AskAiInvestigation>()
        val options = mock<JuggGradleCompileOptions>()
        val handler = AskAiCompileUiHandler(mock(), project, console, options, investigation, mock(), 123L)
        var captured = ""
        var link: HyperlinkInfo? = null
        Mockito.doAnswer { it.getArgument<Runnable>(0).run(); null }
            .`when`(console).performWhenNoDeferredOutput(Mockito.any(Runnable::class.java))
        Mockito.doAnswer {
            link = it.getArgument(1)
            null
        }.`when`(console).printHyperlink(Mockito.contains("Ask AI"), Mockito.any())
        whenever(investigation.collectAndShowCompileFailure(org.mockito.kotlin.eq(options), org.mockito.kotlin.eq(RunResult.FAILED),
            org.mockito.kotlin.eq(123L), Mockito.anyString(), Mockito.anyLong())).thenAnswer {
            captured = it.getArgument(3)
            Unit
        }

        JuggLogger.getInstance(project, "Compiler").warn("Final compile exception", IllegalStateException("missing symbol"))
        handler.onEnd(RunResult.FAILED)
        SwingUtilities.invokeAndWait { }
        Mockito.verifyNoInteractions(investigation)
        link!!.navigate(project)

        assertTrue(captured.contains("Final compile exception"))
        assertFalse(captured.contains("IllegalStateException: missing symbol"))
    }

    @Test
    fun `compile failure publishes on-demand link without collecting evidence automatically`() {
        val delegate = mock<CompileUiHandler>()
        val console = mock<ConsoleView>()
        val investigation = mock<AskAiInvestigation>()
        val options = mock<JuggGradleCompileOptions>()
        val failed = RunResult(false, false, false, false, errorLog = listOf("compiler error"))
        var link: HyperlinkInfo? = null
        Mockito.doAnswer { it.getArgument<Runnable>(0).run(); null }
            .`when`(console).performWhenNoDeferredOutput(Mockito.any(Runnable::class.java))
        Mockito.doAnswer {
            link = it.getArgument(1)
            null
        }.`when`(console).printHyperlink(Mockito.contains("Ask AI"), Mockito.any())

        val project = investigationProject()
        AskAiCompileUiHandler(delegate, project, console, options, investigation, mock(), 123L).onEnd(failed)
        SwingUtilities.invokeAndWait { }

        Mockito.verify(console).printHyperlink(Mockito.contains("Ask AI"), Mockito.any())
        Mockito.verify(delegate).onEnd(failed)
        Mockito.verifyNoInteractions(investigation)

        link!!.navigate(project)
        Mockito.verify(investigation).collectAndShowCompileFailure(org.mockito.kotlin.eq(options),
            org.mockito.kotlin.eq(failed), org.mockito.kotlin.eq(123L), org.mockito.kotlin.eq("compiler error"),
            Mockito.anyLong())
    }

    @Test
    fun `success cancellation deploy failure and rpc never preserve or publish compile investigation`() {
        val results = listOf(
            RunResult(false, true, true, false),
            RunResult(false, false, false, true),
            RunResult(false, true, false, false),
            RunResult(true, true, true, false),
        )
        results.forEach { result ->
            val delegate = mock<CompileUiHandler>()
            val investigation = mock<AskAiInvestigation>()
            val console = mock<ConsoleView>()
            AskAiCompileUiHandler(delegate, investigationProject(), console, mock(), investigation, mock(), 123L).onEnd(result)
            Mockito.verify(delegate).onEnd(result)
            Mockito.verifyNoInteractions(investigation, console)
        }
        val rpc = mock<CompileUiHandler>()
        whenever(rpc.isRpcMode).thenReturn(true)
        val investigation = mock<AskAiInvestigation>()
        val console = mock<ConsoleView>()
        AskAiCompileUiHandler(rpc, mock(), console, mock(), investigation, mock(), 123L).onEnd(RunResult.FAILED)
        Mockito.verify(rpc).onEnd(RunResult.FAILED)
        Mockito.verifyNoInteractions(investigation, console)
    }

    private fun createInvestigation(
        project: Project,
        paths: JuggPathManager,
        taskRunnerManager: TaskRunnerManager = mock(),
    ): AskAiInvestigation {
        val context = mock<ICompileContext>()
        val contexts = mock<CompileContextManager>()
        whenever(contexts.compileContext).thenReturn(context)
        val files = mock<DeployFileManager>()
        return AskAiInvestigation(project, paths, mock(), contexts, files, mock(), taskRunnerManager, mock(), mock(),
            JuggLogger.getInstance(project, "AskAiInvestigation"))
    }

    @Test
    fun `clicking Ask AI link saves final exception in full file logs without auto-collecting on failure`() {
        val project = investigationProject()
        val paths = JuggPathManager(File(project.basePath!!), globalJuggRootDir = temporaryFolder.newFolder())
        JuggLogger.unregister(project)
        JuggLogger.register(project, paths.logDir)
        val taskRunnerManager = mock<TaskRunnerManager>()
        Mockito.doAnswer {
            it.getArgument<Runnable>(1).run()
            null
        }.`when`(taskRunnerManager).runTaskSafe(org.mockito.kotlin.any(), org.mockito.kotlin.any<Runnable>(),
            org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any(),
            org.mockito.kotlin.isNull(), org.mockito.kotlin.any())
        val investigation = createInvestigation(project, paths, taskRunnerManager)
        val console = mock<ConsoleView>()
        var link: HyperlinkInfo? = null
        Mockito.doAnswer { it.getArgument<Runnable>(0).run(); null }
            .`when`(console).performWhenNoDeferredOutput(Mockito.any(Runnable::class.java))
        Mockito.doAnswer {
            link = it.getArgument(1)
            null
        }.`when`(console).printHyperlink(Mockito.contains("Ask AI"), Mockito.any())
        val delegate = mock<CompileUiHandler>()
        val compiler = JuggLogger.getInstance(project, "Compiler")
        val options = mock<JuggGradleCompileOptions>()
        whenever(options.buildTarget).thenReturn(BuildTarget.APP)
        val handler = investigation.wrapCompileUiHandler(delegate, console, options, 123L)
        repeat(1000) { compiler.debug("Queued compiler detail $it") }
        compiler.warn("Final compile exception", IllegalStateException("missing symbol"))

        handler.onEnd(RunResult.FAILED)
        SwingUtilities.invokeAndWait { }

        assertNull(paths.investigationDir.listFiles())
        Mockito.verify(delegate).onEnd(RunResult.FAILED)

        link!!.navigate(project)
        val snapshot = paths.investigationDir.listFiles()!!.single()
        val savedLogs = File(snapshot, "logs").listFiles()!!.joinToString("\n") { it.readText() }
        assertTrue(savedLogs.contains("Queued compiler detail 999"))
        assertTrue(savedLogs.contains("Final compile exception"))
        assertTrue(savedLogs.contains("IllegalStateException: missing symbol"))
        assertFalse(File(snapshot, "task-output.log").readText().contains("IllegalStateException: missing symbol"))
        val manifest = JsonParser.parseString(File(snapshot, "manifest.json").readText()).asJsonObject
        assertFalse(manifest.getAsJsonObject("failures").has("logs-flush"))
    }

    @Test
    fun `interrupted log flush keeps other evidence and reports the incomplete log boundary`() {
        val project = investigationProject()
        val paths = JuggPathManager(File(project.basePath!!), globalJuggRootDir = temporaryFolder.newFolder())
        val state = File(paths.projectInfosDir, "project.json")
        state.parentFile.mkdirs()
        state.writeText("{\"state\":\"preserved\"}")
        val investigation = createInvestigation(project, paths)
        val options = mock<JuggGradleCompileOptions>()
        whenever(options.buildTarget).thenReturn(BuildTarget.APP)
        val snapshot = try {
            Thread.currentThread().interrupt()
            investigation.preserveCompileFailure(options, RunResult.FAILED, 123L, "compiler error")
        } finally {
            Thread.interrupted()
        }

        assertNotNull(snapshot)
        val directory = snapshot!!.directory
        val manifest = JsonParser.parseString(File(directory, "manifest.json").readText()).asJsonObject
        assertTrue(manifest.getAsJsonObject("failures")["logs-flush"].asString.contains("InterruptedException"))
        assertTrue(File(directory, "state").listFiles()!!.single().readText().contains("preserved"))
        assertEquals("compiler error", File(directory, "task-output.log").readText())
    }
}
