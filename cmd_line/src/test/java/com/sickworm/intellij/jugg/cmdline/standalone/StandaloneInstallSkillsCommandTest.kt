package com.sickworm.intellij.jugg.cmdline.standalone

import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.ai.skills.AgentSelectionMode
import com.sickworm.intellij.jugg.ai.skills.InstallClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneInstallSkillsCommandTest {

    private lateinit var tempJuggRoot: File
    private lateinit var tempUserHome: File
    private var previousRootProp: String? = null

    @Before
    fun setUp() {
        previousRootProp = System.getProperty("jugg.root.dir")
        tempJuggRoot = Files.createTempDirectory("jugg-standalone-skills-root").toFile()
        tempUserHome = Files.createTempDirectory("jugg-standalone-skills-home").toFile()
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
    fun parseArgs_handlesExplicitAgentsFlagsAndUserHome() {
        val parsed = StandaloneInstallSkillsCommand.parseArgs(
            arrayOf(
                "--install-skills",
                "--agents", "claude,codex",
                "--no-hooks",
                "--disable-hook-block",
                "--dry-run",
                "--user-home", tempUserHome.absolutePath,
            ),
        )

        assertEquals(AgentSelectionMode.EXPLICIT, parsed.request.selectionMode)
        assertEquals(setOf(InstallClient.CLAUDE, InstallClient.CODEX), parsed.request.explicitClients)
        assertFalse(parsed.request.installHooks)
        assertTrue(parsed.request.disableHookBlock)
        assertTrue(parsed.request.dryRun)
        assertFalse(parsed.request.listOnly)
        assertEquals(tempUserHome.absolutePath, parsed.userHome.absolutePath)
    }

    @Test
    fun parseArgs_rejectsConflictingAndUnknownAgents() {
        assertFailsWith<IllegalArgumentException> {
            StandaloneInstallSkillsCommand.parseArgs(arrayOf("--install-skills", "--agents", "auto,claude"))
        }
        assertFailsWith<IllegalArgumentException> {
            StandaloneInstallSkillsCommand.parseArgs(arrayOf("--install-skills", "--agent", "unknown"))
        }
        assertFailsWith<IllegalArgumentException> {
            StandaloneInstallSkillsCommand.isInstallSkills(arrayOf("--project-dir", "/tmp", "--install-skills"))
        }
    }

    @Test
    fun execute_installsSkillAndEmitsStructuredJson() {
        File(tempUserHome, ".claude").mkdirs()
        val buffer = ByteArrayOutputStream()
        val printStream = PrintStream(buffer, true, StandardCharsets.UTF_8)

        val exitCode = StandaloneInstallSkillsCommand.execute(
            args = arrayOf(
                "--install-skills",
                "--no-hooks",
                "--user-home", tempUserHome.absolutePath,
            ),
            out = printStream,
        )

        assertEquals(0, exitCode)
        val output = buffer.toString(StandardCharsets.UTF_8.name()).trim()
        assertTrue(output.startsWith(INSTALL_SKILLS_JSON_PREFIX), "Unexpected output: $output")
        val json = JsonParser.parseString(output.removePrefix(INSTALL_SKILLS_JSON_PREFIX)).asJsonObject
        assertEquals("OK", json.get("status").asString)
        assertEquals(1, json.getAsJsonArray("results").size())
        assertTrue(File(tempUserHome, ".claude/skills/jugg-android-dev-loop/SKILL.md").isFile)
    }

    @Test
    fun parseArgs_acceptsAgentsAndDotAgentsAlias() {
        val parsed = StandaloneInstallSkillsCommand.parseArgs(
            arrayOf("--install-skills", "--agents", "agents,.agents"),
        )
        assertEquals(AgentSelectionMode.EXPLICIT, parsed.request.selectionMode)
        assertEquals(setOf(InstallClient.AGENTS), parsed.request.explicitClients)
    }

    @Test
    fun execute_installsAgentsSkillWithSkippedHooks() {
        val buffer = ByteArrayOutputStream()
        val printStream = PrintStream(buffer, true, StandardCharsets.UTF_8)

        val exitCode = StandaloneInstallSkillsCommand.execute(
            args = arrayOf(
                "--install-skills",
                "--agents", "agents",
                "--user-home", tempUserHome.absolutePath,
            ),
            out = printStream,
        )

        assertEquals(0, exitCode)
        val output = buffer.toString(StandardCharsets.UTF_8.name()).trim()
        val json = JsonParser.parseString(output.removePrefix(INSTALL_SKILLS_JSON_PREFIX)).asJsonObject
        assertEquals("OK", json.get("status").asString)
        val result = json.getAsJsonArray("results").single().asJsonObject
        assertEquals("agents", result.get("agent").asString)
        assertEquals("ok", result.get("skillStatus").asString)
        assertEquals("skipped", result.get("hookStatus").asString)
        assertTrue(File(tempUserHome, ".agents/skills/jugg-android-dev-loop/SKILL.md").isFile)
    }
}
