package com.sickworm.intellij.jugg.ai.skills

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.File
import java.nio.file.Files

class JuggSkillsSetupServiceTest {

    private lateinit var tempJuggRoot: File
    private lateinit var tempUserHome: File
    private var previousRootProp: String? = null
    private val logger: Logger = mock(Logger::class.java)

    @Before
    fun setUp() {
        previousRootProp = System.getProperty("jugg.root.dir")
        tempJuggRoot = Files.createTempDirectory("jugg-skills-setup-root").toFile()
        tempUserHome = Files.createTempDirectory("jugg-skills-setup-home").toFile()
        System.setProperty("jugg.root.dir", tempJuggRoot.absolutePath)
    }

    @After
    fun tearDown() {
        if (previousRootProp == null) {
            System.clearProperty("jugg.root.dir")
        } else {
            System.setProperty("jugg.root.dir", previousRootProp!!)
        }
        tempJuggRoot.deleteRecursively()
        tempUserHome.deleteRecursively()
    }

    @Test
    fun bundledSkillsZip_isAccessibleFromMainClasspath() {
        val stream = JuggSkillInstaller::class.java.classLoader
            .getResourceAsStream("docs/skills/docs-skills.zip")
        assertNotNull("Expected docs/skills/docs-skills.zip in :main resources", stream)
        stream?.close()
    }

    @Test
    fun execute_listOnly_reportsDetectedAndInstalledStatus() {
        File(tempUserHome, ".claude").mkdirs()
        File(tempUserHome, ".codex/skills/jugg-android-dev-loop").mkdirs()
        File(tempUserHome, ".codex/skills/jugg-android-dev-loop/SKILL.md").writeText("# skill")

        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(listOnly = true),
            logger = logger,
            userHome = tempUserHome,
        )

        assertEquals("OK", report.status)
        assertTrue(report.listOnly)
        assertEquals(listOf("claude", "codex"), report.detectedClients)
        assertTrue(report.results.isEmpty())
        val codex = report.clients.single { it.agent == "codex" }
        assertTrue(codex.detected)
        assertTrue(codex.skillInstalled)
        val claude = report.clients.single { it.agent == "claude" }
        assertTrue(claude.detected)
        assertFalse(claude.skillInstalled)
    }

    @Test
    fun execute_autoMode_returnsErrorWhenNoClientDetected() {
        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(selectionMode = AgentSelectionMode.AUTO),
            logger = logger,
            userHome = tempUserHome,
        )

        assertEquals("ERROR", report.status)
        assertTrue(report.detectedClients.isEmpty())
        assertTrue(report.selectedClients.isEmpty())
        assertTrue(report.message.contains("--agents"))
    }

    @Test
    fun execute_dryRun_plansWithoutWritingFiles() {
        File(tempUserHome, ".claude").mkdirs()

        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.AUTO,
                installHooks = true,
                dryRun = true,
            ),
            logger = logger,
            userHome = tempUserHome,
        )

        assertEquals("OK", report.status)
        assertTrue(report.dryRun)
        assertEquals(listOf("claude"), report.selectedClients)
        val claudeResult = report.results.single()
        assertEquals("planned", claudeResult.skillStatus)
        assertEquals("planned", claudeResult.hookStatus)
        assertFalse(File(tempUserHome, ".claude/skills/jugg-android-dev-loop/SKILL.md").exists())
        assertFalse(File(tempUserHome, ".claude/settings.json").exists())
    }

    @Test
    fun execute_autoMode_installsSkillsHooksAndCodexRulesForDetectedClients() {
        File(tempUserHome, ".claude").mkdirs()
        File(tempUserHome, ".codex").mkdirs()

        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.AUTO,
                installHooks = true,
                disableHookBlock = false,
            ),
            logger = logger,
            userHome = tempUserHome,
            pythonCommandProvider = { "python3" },
        )

        assertEquals("OK", report.status)
        assertEquals(listOf("claude", "codex"), report.selectedClients)
        assertEquals(2, report.results.size)
        report.results.forEach { result ->
            assertEquals("ok", result.skillStatus)
            assertEquals("ok", result.hookStatus)
            assertTrue(result.reasons.isEmpty())
        }
        assertTrue(File(tempUserHome, ".claude/skills/jugg-android-dev-loop/SKILL.md").isFile)
        assertTrue(File(tempUserHome, ".claude/settings.json").isFile)
        assertTrue(File(tempUserHome, ".codex/skills/jugg-android-dev-loop/SKILL.md").isFile)
        assertTrue(File(tempUserHome, ".codex/rules/default.rules").isFile)
        assertTrue(File(JuggGlobalPathManager.hooksDir, "start.py").isFile)
        assertFalse(File(JuggGlobalPathManager.hooksDir, JuggSkillInstaller.HOOK_BLOCK_DISABLED_FLAG_FILE_NAME).exists())

        // Re-running installation when hooks are already up-to-date must still succeed.
        val secondReport = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.AUTO,
                installHooks = true,
                disableHookBlock = false,
            ),
            logger = logger,
            userHome = tempUserHome,
            pythonCommandProvider = { "python3" },
        )
        assertEquals("OK", secondReport.status)
        secondReport.results.forEach { result ->
            assertEquals("ok", result.skillStatus)
            assertEquals("already_installed", result.hookStatus)
            assertTrue(result.reasons.isEmpty())
        }
    }

    @Test
    fun execute_explicitClientsWithNoHooksAndDisableHookBlock() {
        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.EXPLICIT,
                explicitClients = setOf(InstallClient.CURSOR),
                installHooks = false,
                disableHookBlock = true,
            ),
            logger = logger,
            userHome = tempUserHome,
        )

        assertEquals("OK", report.status)
        assertEquals(listOf("cursor"), report.selectedClients)
        val cursor = report.results.single()
        assertEquals("ok", cursor.skillStatus)
        assertEquals("skipped", cursor.hookStatus)
        assertTrue(cursor.hookFiles.isEmpty())
        assertTrue(File(tempUserHome, ".cursor/skills/jugg-android-dev-loop/SKILL.md").isFile)
        assertFalse(File(tempUserHome, ".cursor/hooks.json").exists())
        assertTrue(File(JuggGlobalPathManager.hooksDir, JuggSkillInstaller.HOOK_BLOCK_DISABLED_FLAG_FILE_NAME).isFile)
    }

    @Test
    fun parseClient_acceptsAgentsAndDotAgentsAlias() {
        assertEquals(InstallClient.AGENTS, JuggSkillsSetupService.parseClient("agents"))
        assertEquals(InstallClient.AGENTS, JuggSkillsSetupService.parseClient(".agents"))
        assertEquals(InstallClient.AGENTS, JuggSkillsSetupService.parseClient("  .AGENTS "))
    }

    @Test
    fun execute_autoMode_selectsAgentsWhenOnlyDotAgentsExistsWithoutRequiringPython() {
        File(tempUserHome, ".agents").mkdirs()

        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.AUTO,
                installHooks = true,
            ),
            logger = logger,
            userHome = tempUserHome,
            pythonCommandProvider = { throw AssertionError("Python must not be required for skills-only agents") },
        )

        assertEquals("OK", report.status)
        assertEquals(listOf("agents"), report.detectedClients)
        assertEquals(listOf("agents"), report.selectedClients)
        assertEquals("Installed Jugg skills for: agents.", report.message)
        val agentsResult = report.results.single()
        assertEquals("agents", agentsResult.agent)
        assertEquals("ok", agentsResult.skillStatus)
        assertEquals("skipped", agentsResult.hookStatus)
        assertTrue(agentsResult.hookFiles.isEmpty())
        assertTrue(agentsResult.reasons.isEmpty())
        assertTrue(File(tempUserHome, ".agents/skills/jugg-android-dev-loop/SKILL.md").isFile)
    }

    @Test
    fun execute_autoMode_skipsFreshDotAgentsWhenDedicatedClientExists() {
        File(tempUserHome, ".claude").mkdirs()
        File(tempUserHome, ".agents").mkdirs()

        val listReport = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(listOnly = true),
            logger = logger,
            userHome = tempUserHome,
        )
        assertEquals(listOf("agents", "claude"), listReport.detectedClients)

        val autoReport = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.AUTO,
                installHooks = false,
            ),
            logger = logger,
            userHome = tempUserHome,
        )
        assertEquals("OK", autoReport.status)
        assertEquals(listOf("claude"), autoReport.selectedClients)
        assertTrue(File(tempUserHome, ".claude/skills/jugg-android-dev-loop/SKILL.md").isFile)
        assertFalse(File(tempUserHome, ".agents/skills/jugg-android-dev-loop/SKILL.md").exists())
    }

    @Test
    fun execute_autoMode_includesAlreadyInstalledDotAgentsAlongsideDedicatedClient() {
        File(tempUserHome, ".claude").mkdirs()
        File(tempUserHome, ".agents/skills/jugg-android-dev-loop").mkdirs()

        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.AUTO,
                installHooks = true,
            ),
            logger = logger,
            userHome = tempUserHome,
            pythonCommandProvider = { "python3" },
        )

        assertEquals("OK", report.status)
        assertEquals(listOf("agents", "claude"), report.selectedClients)
        val agentsResult = report.results.single { it.agent == "agents" }
        assertEquals("ok", agentsResult.skillStatus)
        assertEquals("skipped", agentsResult.hookStatus)
        assertTrue(agentsResult.hookFiles.isEmpty())
        val claudeResult = report.results.single { it.agent == "claude" }
        assertEquals("ok", claudeResult.skillStatus)
        assertEquals("ok", claudeResult.hookStatus)
        assertTrue(File(tempUserHome, ".agents/skills/jugg-android-dev-loop/SKILL.md").isFile)
        assertTrue(File(tempUserHome, ".claude/settings.json").isFile)
    }

    @Test
    fun execute_dryRun_marksSkillsOnlyAgentsHooksAsSkipped() {
        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.EXPLICIT,
                explicitClients = setOf(InstallClient.CLAUDE, InstallClient.AGENTS),
                installHooks = true,
                dryRun = true,
            ),
            logger = logger,
            userHome = tempUserHome,
        )

        assertEquals("OK", report.status)
        val claude = report.results.single { it.agent == "claude" }
        assertEquals("planned", claude.hookStatus)
        assertTrue(claude.hookFiles.isNotEmpty())
        val agents = report.results.single { it.agent == "agents" }
        assertEquals("planned", agents.skillStatus)
        assertEquals("skipped", agents.hookStatus)
        assertTrue(agents.hookFiles.isEmpty())
    }

    @Test
    fun execute_hookFailure_doesNotAttachHookErrorToSkillsOnlyAgents() {
        val report = JuggSkillsSetupService.execute(
            request = SkillsSetupRequest(
                selectionMode = AgentSelectionMode.EXPLICIT,
                explicitClients = setOf(InstallClient.CLAUDE, InstallClient.AGENTS),
                installHooks = true,
            ),
            logger = logger,
            userHome = tempUserHome,
            pythonCommandProvider = { throw IllegalStateException("python_not_found") },
        )

        assertEquals("ERROR", report.status)
        val claude = report.results.single { it.agent == "claude" }
        assertEquals("ok", claude.skillStatus)
        assertEquals("fail", claude.hookStatus)
        assertTrue(claude.reasons.any { it.contains("python_not_found") })
        val agents = report.results.single { it.agent == "agents" }
        assertEquals("ok", agents.skillStatus)
        assertEquals("skipped", agents.hookStatus)
        assertTrue(agents.reasons.isEmpty())
    }
}
