package com.sickworm.intellij.jugg.ai.skills

import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.logger.LogDispatcher
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.File
import java.nio.file.Files

class JuggHookInstallerMultiAgentTest {

    private val logger = mock(Logger::class.java)
    private val pythonCommand = "python3"

    @Test
    fun installForClients_shouldInjectHooksForEachClientWithItsOwnConfigStyle() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-multi").toFile()
        // Pre-create internal dirs so that the installer recognises them and injects hooks
        File(userHome, ".gemini-internal").mkdirs()
        File(userHome, ".gemini/config").mkdirs()
        File(userHome, ".codex-internal").mkdirs()
        File(userHome, ".claude-internal").mkdirs()

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(
                InstallClient.CLAUDE,
                InstallClient.CODEX,
                InstallClient.CODEBUDDY,
                InstallClient.CURSOR,
                InstallClient.GEMINI,
            ),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        assertEquals(10, summary.results.size)
        assertTrue(summary.results.all { it.status == "ok" })

        assertNestedHookCommands(
            settingsFile = File(userHome, ".claude/settings.json"),
            startEventName = "UserPromptSubmit",
            stopEventName = "Stop",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "claude",
        )
        assertNestedToolHookCommands(
            settingsFile = File(userHome, ".claude/settings.json"),
            editEventName = "PostToolUse",
            commandEventName = "PreToolUse",
            editCommandSuffix = hookScript("edit.py"),
            commandCommandSuffix = hookScript("command.py"),
            clientArgument = "claude",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".claude/settings.json"),
            eventName = "PostToolUse",
            commandSuffix = hookScript("edit.py"),
            matcher = "Edit|Write",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".claude/settings.json"),
            eventName = "PreToolUse",
            commandSuffix = hookScript("command.py"),
            matcher = "Bash",
        )
        assertNestedHookCommands(
            settingsFile = File(userHome, ".codex/hooks.json"),
            startEventName = "UserPromptSubmit",
            stopEventName = "Stop",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "codex",
        )
        assertNestedToolHookCommands(
            settingsFile = File(userHome, ".codex/hooks.json"),
            editEventName = "PostToolUse",
            commandEventName = "PreToolUse",
            editCommandSuffix = hookScript("edit.py"),
            commandCommandSuffix = hookScript("command.py"),
            clientArgument = "codex",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".codex/hooks.json"),
            eventName = "PostToolUse",
            commandSuffix = hookScript("edit.py"),
            matcher = "Edit|Write|apply_patch",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".codex/hooks.json"),
            eventName = "PreToolUse",
            commandSuffix = hookScript("command.py"),
            matcher = "Bash",
        )
        assertNestedHookCommands(
            settingsFile = File(userHome, ".codex-internal/hooks.json"),
            startEventName = "UserPromptSubmit",
            stopEventName = "Stop",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "codex",
        )
        assertNestedHookCommands(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            startEventName = "UserPromptSubmit",
            stopEventName = "Stop",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "codebuddy",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            eventName = "Stop",
            commandSuffix = hookScript("stop.py"),
            matcher = "",
        )
        assertNestedToolHookCommands(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            editEventName = "PostToolUse",
            commandEventName = "PreToolUse",
            editCommandSuffix = hookScript("edit.py"),
            commandCommandSuffix = hookScript("command.py"),
            clientArgument = "codebuddy",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            eventName = "PostToolUse",
            commandSuffix = hookScript("edit.py"),
            matcher = "Edit|Write",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            eventName = "PreToolUse",
            commandSuffix = hookScript("command.py"),
            matcher = "Bash",
        )
        assertNestedHookCommands(
            settingsFile = File(userHome, ".gemini/settings.json"),
            startEventName = "BeforeAgent",
            stopEventName = "AfterAgent",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "gemini",
        )
        assertNestedToolHookCommands(
            settingsFile = File(userHome, ".gemini/settings.json"),
            editEventName = "AfterTool",
            commandEventName = "BeforeTool",
            editCommandSuffix = hookScript("edit.py"),
            commandCommandSuffix = hookScript("command.py"),
            clientArgument = "gemini",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".gemini/settings.json"),
            eventName = "AfterTool",
            commandSuffix = hookScript("edit.py"),
            matcher = "write_file|replace",
        )
        assertNestedCommandMatcher(
            settingsFile = File(userHome, ".gemini/settings.json"),
            eventName = "BeforeTool",
            commandSuffix = hookScript("command.py"),
            matcher = "run_shell_command",
        )
        assertNestedHookCommands(
            settingsFile = File(userHome, ".gemini-internal/hooks.json"),
            startEventName = "BeforeAgent",
            stopEventName = "AfterAgent",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "gemini",
        )
        assertNamedHookCommand(
            settingsFile = File(userHome, ".gemini/config/hooks.json"),
            eventName = "PreToolUse",
            matcher = "run_command",
            commandSuffix = hookScript("command.py"),
            clientArgument = "antigravity",
        )
        assertNamedHookCommand(
            settingsFile = File(userHome, ".gemini/config/hooks.json"),
            eventName = "PreToolUse",
            matcher = "replace_file_content|write_to_file|write_file|edit_file",
            commandSuffix = hookScript("edit.py"),
            clientArgument = "antigravity",
        )
        assertNamedHookCommand(
            settingsFile = File(userHome, ".gemini/config/hooks.json"),
            eventName = "Stop",
            matcher = null,
            commandSuffix = hookScript("stop.py"),
            clientArgument = "antigravity",
        )
        assertFlatHookCommands(
            settingsFile = File(userHome, ".cursor/hooks.json"),
            startEventName = "beforeSubmitPrompt",
            stopEventName = "stop",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "cursor",
        )
        assertFlatToolHookCommands(
            settingsFile = File(userHome, ".cursor/hooks.json"),
            editEventName = "afterFileEdit",
            commandEventName = "beforeShellExecution",
            editCommandSuffix = hookScript("edit.py"),
            commandCommandSuffix = hookScript("command.py"),
            clientArgument = "cursor",
        )
        assertFlatCommandMatcher(
            settingsFile = File(userHome, ".cursor/hooks.json"),
            eventName = "afterFileEdit",
            commandSuffix = hookScript("edit.py"),
            matcher = "Write",
        )
        assertNoFlatCommandWithMatcher(
            settingsFile = File(userHome, ".cursor/hooks.json"),
            eventName = "afterFileEdit",
            commandSuffix = hookScript("edit.py"),
            matcher = "*",
        )
        assertNestedCommandUsesPython3(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            eventName = "UserPromptSubmit",
            commandSuffix = hookScript("start.py"),
        )
        assertNestedCommandUsesPython3(
            settingsFile = File(userHome, ".codebuddy/settings.json"),
            eventName = "Stop",
            commandSuffix = hookScript("stop.py"),
        )
        assertFlatCommandUsesPython3(
            settingsFile = File(userHome, ".cursor/hooks.json"),
            eventName = "beforeSubmitPrompt",
            commandSuffix = hookScript("start.py"),
        )
        assertFlatCommandUsesPython3(
            settingsFile = File(userHome, ".cursor/hooks.json"),
            eventName = "stop",
            commandSuffix = hookScript("stop.py"),
        )
    }

    @Test
    fun installForClients_claude_whenInternalDirAbsent_shouldSkipInternalHooks() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-claude-no-internal").toFile()

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CLAUDE),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        // Only the primary .claude/settings.json should be written; .claude-internal must not be created
        assertEquals(1, summary.results.size)
        assertTrue(summary.results.all { it.status == "ok" })
        assertFalse(File(userHome, ".claude-internal/settings.json").exists())
    }

    @Test
    fun installForClients_gemini_whenInternalDirAbsent_shouldSkipInternalHooks() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-gemini-no-internal").toFile()

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.GEMINI),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        // Only the primary .gemini/settings.json should be written; .gemini-internal must not be created
        assertEquals(1, summary.results.size)
        assertTrue(summary.results.all { it.status == "ok" })
        assertFalse(File(userHome, ".gemini-internal/hooks.json").exists())
    }

    @Test
    fun installForClients_antigravity_whenExistingMatcherIsNotString_shouldPreserveFileAndFail() {
        for (matcher in listOf("""{"tool_name":"Bash"}""", "1", "true")) {
            val userHome = Files.createTempDirectory("jugg-home-hooks-antigravity-invalid").toFile()
            val hooksFile = File(userHome, ".gemini/config/hooks.json")
            hooksFile.parentFile.mkdirs()
            val original = """{"hooks":{"PreToolUse":[{"matcher":$matcher,"hooks":[]}]}}"""
            hooksFile.writeText(original)

            val summary = JuggHookInstaller.installForClients(
                clients = setOf(InstallClient.GEMINI),
                userHome = userHome,
                logger = logger,
                pythonCommand = pythonCommand,
            )

            assertEquals("fail", summary.results.single { it.path == hooksFile.path }.status)
            assertEquals(original, hooksFile.readText())
        }
    }

    @Test
    fun installForClients_cursor_whenHooksJsonAbsent_shouldIncludeVersionField() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-cursor-version").toFile()

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CURSOR),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        assertEquals(1, summary.results.size)
        assertTrue(summary.results.all { it.status == "ok" })
        val root = JsonParser.parseString(File(userHome, ".cursor/hooks.json").readText()).asJsonObject
        assertEquals(1, root.get("version").asInt)
    }

    @Test
    fun installForClients_cursor_whenHooksJsonExists_shouldNotInjectVersionField() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-cursor-existing").toFile()
        val hooksFile = File(userHome, ".cursor/hooks.json")
        hooksFile.parentFile.mkdirs()
        hooksFile.writeText("""{"hooks":{"stop":[]}}""")

        JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CURSOR),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        val root = JsonParser.parseString(hooksFile.readText()).asJsonObject
        assertFalse(root.has("version"))
    }

    @Test
    fun installForClients_codex_whenInternalDirAbsent_shouldSkipInternalHooks() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-codex-no-internal").toFile()

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CODEX),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        // Only the primary .codex/hooks.json should be written; .codex-internal must not be created
        assertEquals(1, summary.results.size)
        assertTrue(summary.results.all { it.status == "ok" })
        assertFalse(File(userHome, ".codex-internal/hooks.json").exists())
    }

    @Test
    fun installForClients_whenEmptySelection_shouldSkipHookConfigInjection() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-empty").toFile()

        val summary = JuggHookInstaller.installForClients(
            clients = emptySet(),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        assertTrue(summary.results.isEmpty())
        assertFalse(File(userHome, ".claude/settings.json").exists())
        assertFalse(File(userHome, ".claude-internal/settings.json").exists())
    }

    @Test
    fun installForClients_codex_shouldMigrateLegacyWildcardToolMatchers() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-codex-migrate").toFile()
        val settingsFile = File(userHome, ".codex/hooks.json")
        settingsFile.parentFile.mkdirs()
        val legacyEditPath = File(userHome, ".jugg/skills/hooks/edit.py").absolutePath
        val legacyCommandPath = File(userHome, ".jugg/skills/hooks/command.py").absolutePath
        val legacyEditCommand = "python3 $legacyEditPath --client codex"
        val legacyCommandCommand = "python3 $legacyCommandPath --client codex"
        settingsFile.writeText(
            """
            {
              "hooks": {
                "PostToolUse": [
                  {
                    "matcher": "*",
                    "hooks": [
                      {"type": "command", "command": "${legacyEditCommand.asJsonStringValue()}"},
                      {"type": "command", "command": "python3 /tmp/keep_edit.py"}
                    ]
                  }
                ],
                "PreToolUse": [
                  {
                    "matcher": "*",
                    "hooks": [
                      {"type": "command", "command": "${legacyCommandCommand.asJsonStringValue()}"},
                      {"type": "command", "command": "python3 /tmp/keep_command.py"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CODEX),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        assertTrue(summary.results.all { it.status == "ok" || it.status == "already_installed" })
        assertNestedCommandMatcher(
            settingsFile = settingsFile,
            eventName = "PostToolUse",
            commandSuffix = hookScript("edit.py"),
            matcher = "Edit|Write|apply_patch",
        )
        assertNestedCommandMatcher(
            settingsFile = settingsFile,
            eventName = "PreToolUse",
            commandSuffix = hookScript("command.py"),
            matcher = "Bash",
        )
        assertNoNestedCommandWithMatcher(
            settingsFile = settingsFile,
            eventName = "PostToolUse",
            commandSuffix = legacyEditPath,
            matcher = "*",
        )
        assertNoNestedCommandWithMatcher(
            settingsFile = settingsFile,
            eventName = "PreToolUse",
            commandSuffix = legacyCommandPath,
            matcher = "*",
        )
        val content = settingsFile.readText()
        assertTrue(content.contains("python3 /tmp/keep_edit.py"))
        assertTrue(content.contains("python3 /tmp/keep_command.py"))
    }

    @Test
    fun installForClients_claude_shouldDeduplicateExistingJuggCommandByManagedIdentity() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-claude-dedupe").toFile()
        val settingsFile = File(userHome, ".claude/settings.json")
        settingsFile.parentFile.mkdirs()
        val legacyCommand = """python3 C:\Users\Admin\.jugg\skills\hooks\command.py --client claude"""
        settingsFile.writeText(
            """
            {
              "hooks": {
                "PreToolUse": [
                  {
                    "matcher": "Bash",
                    "hooks": [
                      {"type": "command", "command": "${legacyCommand.asJsonStringValue()}"},
                      {"type": "command", "command": "python3 /tmp/keep_command.py"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CLAUDE),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        assertTrue(summary.results.all { it.status == "ok" || it.status == "already_installed" })
        assertEquals(
            1,
            countNestedCommandsContaining(
                settingsFile = settingsFile,
                eventName = "PreToolUse",
                matcher = "Bash",
                commandText = hookScript("command.py"),
            ),
        )
        assertNestedCommandMatcher(
            settingsFile = settingsFile,
            eventName = "PreToolUse",
            commandSuffix = hookScript("command.py"),
            matcher = "Bash",
        )
        val content = settingsFile.readText()
        assertFalse(content.contains(legacyCommand.asJsonStringValue()))
        assertTrue(content.contains("python3 /tmp/keep_command.py"))
    }

    @Test
    fun relocateManagedPaths_shouldWarnAndSkipMalformedFileWhileRelocatingRemainingAgents() {
        val tempRoot = Files.createTempDirectory("jugg-relocate-malformed").toFile()
        try {
            val userHome = File(tempRoot, "home").apply { mkdirs() }
            val oldRoot = File(tempRoot, "old-jugg").apply { mkdirs() }
            val newRoot = File(tempRoot, "new-jugg").apply { mkdirs() }
            val oldHooks = File(oldRoot, "skills/hooks").path.replace('\\', '/')
            val newHooks = File(newRoot.canonicalFile, "skills/hooks").path.replace('\\', '/')
            val oldBin = File(oldRoot, "bin/jugg").path.replace('\\', '/')
            val newBin = File(newRoot.canonicalFile, "bin/jugg").path.replace('\\', '/')

            val codexFile = File(userHome, ".codex/hooks.json").apply {
                parentFile.mkdirs()
                writeText("""{"command": "python3 \"$oldHooks/start.py\" --client codex"}""")
            }
            val malformedClaudeContent = """
                // JSONC config with trailing comma and managed path reference
                {
                  "hooks": {
                    "Stop": [{"command": "python3 \"$oldHooks/stop.py\" --client claude",}]
                  }
                }
            """.trimIndent()
            val claudeFile = File(userHome, ".claude/settings.json").apply {
                parentFile.mkdirs()
                writeText(malformedClaudeContent)
            }
            val geminiFile = File(userHome, ".gemini/settings.json").apply {
                parentFile.mkdirs()
                writeText("\uFEFF{\"command\": \"python3 \\\"$oldHooks/start.py\\\" --client gemini\"}")
            }
            val cursorFile = File(userHome, ".cursor/hooks.json").apply {
                parentFile.mkdirs()
                writeText("""{"command": "\"$oldBin\" status"}""")
            }

            val warnings = captureGlobalWarnings(tempRoot) {
                JuggHookInstaller.relocateManagedPaths(oldRoot, newRoot, userHome)
            }

            assertEquals(1, warnings.size)
            assertTrue(
                "warning should mention failed settings file: ${warnings.single().first}",
                warnings.single().first?.contains(claudeFile.path) == true,
            )
            assertEquals(malformedClaudeContent, claudeFile.readText())
            assertTrue(codexFile.readText().contains("$newHooks/start.py"))
            assertFalse(codexFile.readText().contains(oldHooks))
            assertTrue(geminiFile.readText().contains("$newHooks/start.py"))
            assertFalse(geminiFile.readText().contains(oldHooks))
            assertTrue(cursorFile.readText().contains(newBin))
            assertFalse(cursorFile.readText().contains(oldBin))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun relocateManagedPaths_shouldSkipUnrelatedJsoncWithoutWarning() {
        val tempRoot = Files.createTempDirectory("jugg-relocate-skip-unrelated").toFile()
        try {
            val userHome = File(tempRoot, "home").apply { mkdirs() }
            val oldRoot = File(tempRoot, "old-jugg").apply { mkdirs() }
            val newRoot = File(tempRoot, "new-jugg").apply { mkdirs() }
            val oldHooks = File(oldRoot, "skills/hooks").path.replace('\\', '/')
            val newHooks = File(newRoot.canonicalFile, "skills/hooks").path.replace('\\', '/')

            val unrelatedClaudeContent = """
                // User JSONC settings unrelated to Jugg
                {
                  "theme": "dark",
                }
            """.trimIndent()
            val claudeFile = File(userHome, ".claude/settings.json").apply {
                parentFile.mkdirs()
                writeText(unrelatedClaudeContent)
            }
            val unrelatedCursorContent = "{ invalid json without jugg paths"
            val cursorFile = File(userHome, ".cursor/hooks.json").apply {
                parentFile.mkdirs()
                writeText(unrelatedCursorContent)
            }
            val geminiFile = File(userHome, ".gemini/settings.json").apply {
                parentFile.mkdirs()
                writeText("""{"command": "python3 \"$oldHooks/start.py\" --client gemini"}""")
            }

            val warnings = captureGlobalWarnings(tempRoot) {
                JuggHookInstaller.relocateManagedPaths(oldRoot, newRoot, userHome)
            }

            assertTrue("unrelated unparseable files should be skipped without warning: $warnings", warnings.isEmpty())
            assertEquals(unrelatedClaudeContent, claudeFile.readText())
            assertEquals(unrelatedCursorContent, cursorFile.readText())
            assertTrue(geminiFile.readText().contains("$newHooks/start.py"))
            assertFalse(geminiFile.readText().contains(oldHooks))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun relocateManagedPaths_shouldRelocateValidJsonWithEscapedPaths() {
        val tempRoot = Files.createTempDirectory("jugg-relocate-escaped-json").toFile()
        try {
            val userHome = File(tempRoot, "home").apply { mkdirs() }
            val oldRoot = File(tempRoot, "\u6d4b\u8bd5-o'connor/old-jugg").apply { mkdirs() }
            val newRoot = File(tempRoot, "\u65b0\u76ee\u5f55/new-jugg").apply { mkdirs() }
            val oldHooks = File(oldRoot, "skills/hooks").path.replace('\\', '/')
            val newHooks = File(newRoot.canonicalFile, "skills/hooks").path.replace('\\', '/')
            val oldBin = File(oldRoot, "bin/jugg").path.replace('\\', '/')
            val newBin = File(newRoot.canonicalFile, "bin/jugg").path.replace('\\', '/')

            // Simulate Python json.dump(..., ensure_ascii=True) escaping non-ASCII path segments as \uXXXX.
            val unicodeEscapedCommand = escapeNonAsciiForJson("python3 \"$oldHooks/start.py\" --client claude".asJsonStringValue())
            val claudeFile = File(userHome, ".claude/settings.json").apply {
                parentFile.mkdirs()
                writeText("""{"command": "$unicodeEscapedCommand"}""")
            }
            assertTrue(claudeFile.readText().contains("\\u6d4b\\u8bd5"))
            assertFalse(claudeFile.readText().contains(oldHooks))

            // Simulate default Gson() HTML-escaping apostrophes as \u0027.
            val codexFile = File(userHome, ".codex/hooks.json").apply {
                parentFile.mkdirs()
                writeText(com.google.gson.Gson().toJson(mapOf("command" to "python3 \"$oldHooks/start.py\" --client codex")))
            }
            assertTrue(codexFile.readText().contains("\\u0027"))
            assertFalse(codexFile.readText().contains(oldHooks))

            // Simulate JSON serializers that escape forward slashes as \/.
            val slashEscapedHooks = oldHooks.replace("/", "\\/")
            val geminiFile = File(userHome, ".gemini/settings.json").apply {
                parentFile.mkdirs()
                writeText("""{"command": "python3 \"$slashEscapedHooks\/start.py\" --client gemini"}""")
            }
            assertTrue(geminiFile.readText().contains("\\/skills\\/hooks\\/start.py"))
            assertFalse(geminiFile.readText().contains(oldHooks))

            // Combine UTF-8 BOM, \uXXXX, and \/ escapes for bin/jugg relocation.
            val escapedBin = escapeNonAsciiForJson(oldBin.replace("/", "\\/"))
            val cursorFile = File(userHome, ".cursor/hooks.json").apply {
                parentFile.mkdirs()
                writeText("\uFEFF{\"command\": \"\\\"$escapedBin\\\" status\"}")
            }
            assertFalse(cursorFile.readText().contains(oldBin))

            val warnings = captureGlobalWarnings(tempRoot) {
                JuggHookInstaller.relocateManagedPaths(oldRoot, newRoot, userHome)
            }

            assertTrue("valid escaped JSON configs should relocate without warning: $warnings", warnings.isEmpty())
            val claudeCommand = JsonParser.parseString(claudeFile.readText()).asJsonObject.get("command").asString
            assertTrue("expected relocated claude command: $claudeCommand", claudeCommand.contains("$newHooks/start.py"))
            assertFalse(claudeCommand.contains(oldHooks))

            val codexCommand = JsonParser.parseString(codexFile.readText()).asJsonObject.get("command").asString
            assertTrue("expected relocated codex command: $codexCommand", codexCommand.contains("$newHooks/start.py"))
            assertFalse(codexCommand.contains(oldHooks))

            val geminiCommand = JsonParser.parseString(geminiFile.readText()).asJsonObject.get("command").asString
            assertTrue("expected relocated gemini command: $geminiCommand", geminiCommand.contains("$newHooks/start.py"))
            assertFalse(geminiCommand.contains(oldHooks))

            val cursorCommand = JsonParser.parseString(cursorFile.readText()).asJsonObject.get("command").asString
            assertTrue("expected relocated cursor command: $cursorCommand", cursorCommand.contains(newBin))
            assertFalse(cursorCommand.contains(oldBin))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun escapeNonAsciiForJson(value: String): String {
        return buildString(value.length) {
            for (ch in value) {
                if (ch.code > 0x7F) {
                    append(String.format("\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }

    private fun captureGlobalWarnings(tempRoot: File, block: () -> Unit): List<Pair<String?, Throwable?>> {
        val logKey = "test-relocate-${System.nanoTime()}"
        val logDir = File(tempRoot, "logs-$logKey").apply { mkdirs() }
        val warnings = mutableListOf<Pair<String?, Throwable?>>()
        val listener = object : LogDispatcher(logKey) {
            override fun warn(message: String?, t: Throwable?) {
                warnings += message to t
            }
        }
        JuggLogger.register(logKey, logDir)
        JuggLogger.listenProjectLog(logKey, listener)
        return try {
            block()
            warnings
        } finally {
            JuggLogger.stopListenProjectLog(logKey, listener)
            JuggLogger.unregister(logKey)
        }
    }

    @Test
    fun installForClients_shouldPreserveUnrelatedSkillsHooksAcrossAllConfigStyles() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-preserve-unrelated").toFile()

        val claudeSettings = File(userHome, ".claude/settings.json").also { it.parentFile.mkdirs() }
        val unrelatedLint = "python3 /Users/me/my-other-tool/skills/hooks/lint.py"
        val unrelatedCheck = "bash /opt/company/skills/hooks/check.sh"
        val unrelatedSameBasename = """python3 "/Users/alice/other-tool/skills/hooks/start.py""""
        val unrelatedWildcardClaude = """python3 "/Users/alice/.claude/skills/hooks/lint.py""""
        val unrelatedAudit = """bash "/Users/alice/team/skills/hooks/audit.sh""""
        val relocatedWildcardClaude = """python3 "/Volumes/SSD/old_jugg/skills/hooks/command.py" --client claude"""
        val relocatedBashClaude = """python3 "/Volumes/SSD/jugg_data/skills/hooks/command.py" --client claude"""
        val legacyWindowsClaude = """python3 C:\Users\Admin\.jugg\skills\hooks\command.py --client claude"""
        claudeSettings.writeText(
            """
            {
              "hooks": {
                "UserPromptSubmit": [
                  {
                    "hooks": [
                      {"type": "command", "command": "${unrelatedLint.asJsonStringValue()}"},
                      {"type": "command", "command": "${unrelatedCheck.asJsonStringValue()}"},
                      {"type": "command", "command": "${unrelatedSameBasename.asJsonStringValue()}"}
                    ]
                  }
                ],
                "PreToolUse": [
                  {
                    "matcher": "*",
                    "hooks": [
                      {"type": "command", "command": "${unrelatedWildcardClaude.asJsonStringValue()}"},
                      {"type": "command", "command": "${relocatedWildcardClaude.asJsonStringValue()}"}
                    ]
                  },
                  {
                    "matcher": "Bash",
                    "hooks": [
                      {"type": "command", "command": "${unrelatedAudit.asJsonStringValue()}"},
                      {"type": "command", "command": "${relocatedBashClaude.asJsonStringValue()}"},
                      {"type": "command", "command": "${legacyWindowsClaude.asJsonStringValue()}"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val cursorHooks = File(userHome, ".cursor/hooks.json").also { it.parentFile.mkdirs() }
        val unrelatedCursorStart = """python3 "/Users/alice/.cursor/skills/hooks/lint.py""""
        val activeRootStartNoClient = """python3 "${JuggGlobalPathManager.hooksDir.path.replace('\\', '/')}/start.py""""
        val unrelatedCursorWildcard = """bash "/Users/alice/team/skills/hooks/audit.sh""""
        val relocatedCursorWildcard = """python3 "/Volumes/SSD/jugg_data/skills/hooks/edit.py" --client cursor"""
        val unrelatedCursorOtherClient = "python3 /Users/me/my-other-tool/skills/hooks/edit.py --client othertool"
        val relocatedWindowsCursorEdit = """python3 "D:\custom_storage\skills\hooks\edit.py" --client cursor"""
        cursorHooks.writeText(
            """
            {
              "hooks": {
                "beforeSubmitPrompt": [
                  {"command": "${unrelatedCursorStart.asJsonStringValue()}", "matcher": "*"},
                  {"command": "${activeRootStartNoClient.asJsonStringValue()}", "matcher": "*"}
                ],
                "afterFileEdit": [
                  {"command": "${unrelatedCursorWildcard.asJsonStringValue()}", "matcher": "*"},
                  {"command": "${relocatedCursorWildcard.asJsonStringValue()}", "matcher": "*"},
                  {"command": "${unrelatedCursorOtherClient.asJsonStringValue()}", "matcher": "Write"},
                  {"command": "${relocatedWindowsCursorEdit.asJsonStringValue()}", "matcher": "Write"}
                ]
              }
            }
            """.trimIndent(),
        )

        val antigravityHooks = File(userHome, ".gemini/config/hooks.json").also { it.parentFile.mkdirs() }
        val unrelatedAntigravityStop = """python3 "/Users/alice/.gemini/skills/hooks/notify.py""""
        val relocatedAntigravityStop = """python3 "/Volumes/SSD/jugg_data/skills/hooks/stop.py" --client antigravity"""
        val unrelatedAntigravityCmd = """bash "/opt/company/skills/hooks/check.sh""""
        val relocatedAntigravityCmd = """python3 "/Volumes/SSD/jugg_data/skills/hooks/command.py" --client antigravity"""
        antigravityHooks.writeText(
            """
            {
              "jugg-android-dev-loop": {
                "Stop": [
                  {"type": "command", "command": "${unrelatedAntigravityStop.asJsonStringValue()}"},
                  {"type": "command", "command": "${relocatedAntigravityStop.asJsonStringValue()}"}
                ],
                "PreToolUse": [
                  {
                    "matcher": "run_command",
                    "hooks": [
                      {"type": "command", "command": "${unrelatedAntigravityCmd.asJsonStringValue()}"},
                      {"type": "command", "command": "${relocatedAntigravityCmd.asJsonStringValue()}"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val summary = JuggHookInstaller.installForClients(
            clients = setOf(InstallClient.CLAUDE, InstallClient.CURSOR, InstallClient.GEMINI),
            userHome = userHome,
            logger = logger,
            pythonCommand = pythonCommand,
        )

        assertTrue(summary.isAllSuccess)

        val claudeCommands = collectNestedCommands(claudeSettings, "UserPromptSubmit", null)
        assertTrue(unrelatedLint in claudeCommands)
        assertTrue(unrelatedCheck in claudeCommands)
        assertTrue(unrelatedSameBasename in claudeCommands)
        assertNestedHookCommands(
            settingsFile = claudeSettings,
            startEventName = "UserPromptSubmit",
            stopEventName = "Stop",
            startCommandSuffix = hookScript("start.py"),
            stopCommandSuffix = hookScript("stop.py"),
            clientArgument = "claude",
        )

        val claudeWildcardCommands = collectNestedCommands(claudeSettings, "PreToolUse", "*")
        assertTrue(unrelatedWildcardClaude in claudeWildcardCommands)
        assertFalse(relocatedWildcardClaude in claudeWildcardCommands)

        val claudeBashCommands = collectNestedCommands(claudeSettings, "PreToolUse", "Bash")
        assertTrue(unrelatedAudit in claudeBashCommands)
        assertFalse(relocatedBashClaude in claudeBashCommands)
        assertFalse(legacyWindowsClaude in claudeBashCommands)
        assertEquals(
            1,
            countNestedCommandsContaining(
                settingsFile = claudeSettings,
                eventName = "PreToolUse",
                matcher = "Bash",
                commandText = hookScript("command.py"),
            ),
        )

        val cursorStartCommands = collectFlatCommands(cursorHooks, "beforeSubmitPrompt", "*")
        assertTrue(unrelatedCursorStart in cursorStartCommands)
        assertFalse(activeRootStartNoClient in cursorStartCommands)
        assertEquals(1, cursorStartCommands.count { it.normalizeHookCommandText().contains(hookScript("start.py").normalizeHookCommandText()) })

        val cursorWildcardEditCommands = collectFlatCommands(cursorHooks, "afterFileEdit", "*")
        assertTrue(unrelatedCursorWildcard in cursorWildcardEditCommands)
        assertFalse(relocatedCursorWildcard in cursorWildcardEditCommands)

        val cursorWriteEditCommands = collectFlatCommands(cursorHooks, "afterFileEdit", "Write")
        assertTrue(unrelatedCursorOtherClient in cursorWriteEditCommands)
        assertFalse(relocatedWindowsCursorEdit in cursorWriteEditCommands)
        assertEquals(1, cursorWriteEditCommands.count { it.normalizeHookCommandText().contains(hookScript("edit.py").normalizeHookCommandText()) })

        val antigravityStopCommands = collectNamedCommands(antigravityHooks, "Stop", null)
        assertTrue(unrelatedAntigravityStop in antigravityStopCommands)
        assertFalse(relocatedAntigravityStop in antigravityStopCommands)
        assertNamedHookCommand(
            settingsFile = antigravityHooks,
            eventName = "Stop",
            matcher = null,
            commandSuffix = hookScript("stop.py"),
            clientArgument = "antigravity",
        )

        val antigravityRunCommands = collectNamedCommands(antigravityHooks, "PreToolUse", "run_command")
        assertTrue(unrelatedAntigravityCmd in antigravityRunCommands)
        assertFalse(relocatedAntigravityCmd in antigravityRunCommands)
        assertNamedHookCommand(
            settingsFile = antigravityHooks,
            eventName = "PreToolUse",
            matcher = "run_command",
            commandSuffix = hookScript("command.py"),
            clientArgument = "antigravity",
        )
    }

    @Test
    fun relocateManagedPaths_shouldPreserveUnrelatedSkillsHooksWhileUpdatingOldRoot() {
        val userHome = Files.createTempDirectory("jugg-home-hooks-relocate-unrelated").toFile()
        val oldRoot = File(userHome, "old-storage").also { it.mkdirs() }
        val newRoot = File(userHome, "new-storage").also { it.mkdirs() }
        val claudeSettings = File(userHome, ".claude/settings.json").also { it.parentFile.mkdirs() }
        val oldJuggCommand = """python3 "${oldRoot.path.replace('\\', '/')}/skills/hooks/start.py" --client claude"""
        val unrelatedCommand = "python3 /Users/me/my-other-tool/skills/hooks/lint.py"
        claudeSettings.writeText(
            """
            {
              "hooks": {
                "UserPromptSubmit": [
                  {
                    "hooks": [
                      {"type": "command", "command": "${oldJuggCommand.asJsonStringValue()}"},
                      {"type": "command", "command": "${unrelatedCommand.asJsonStringValue()}"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        JuggHookInstaller.relocateManagedPaths(oldRoot, newRoot, userHome)

        val commands = collectNestedCommands(claudeSettings, "UserPromptSubmit", null)
        assertTrue(unrelatedCommand in commands)
        val expectedNewPath = File(newRoot.canonicalFile, "skills/hooks/start.py").path.replace('\\', '/')
        assertTrue(commands.any { it.contains(expectedNewPath) && it.endsWith("--client claude") })
        assertFalse(commands.any { it.contains(oldRoot.path.replace('\\', '/')) })
    }

    private fun collectNestedCommands(settingsFile: File, eventName: String, matcher: String?): List<String> {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        val result = mutableListOf<String>()
        for (item in eventArray) {
            if (!item.isJsonObject) continue
            val itemObj = item.asJsonObject
            val itemMatcher = itemObj.get("matcher")?.takeIf { !it.isJsonNull }?.asString
            if (matcher != itemMatcher) continue
            val hooks = itemObj.getAsJsonArray("hooks") ?: continue
            for (hook in hooks) {
                if (!hook.isJsonObject) continue
                hook.asJsonObject.get("command")?.asString?.let { result.add(it) }
            }
        }
        return result
    }

    private fun collectFlatCommands(settingsFile: File, eventName: String, matcher: String?): List<String> {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        val result = mutableListOf<String>()
        for (item in eventArray) {
            if (!item.isJsonObject) continue
            val itemObj = item.asJsonObject
            val itemMatcher = itemObj.get("matcher")?.takeIf { !it.isJsonNull }?.asString
            if (matcher != itemMatcher) continue
            itemObj.get("command")?.asString?.let { result.add(it) }
        }
        return result
    }

    private fun collectNamedCommands(settingsFile: File, eventName: String, matcher: String?): List<String> {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("jugg-android-dev-loop").getAsJsonArray(eventName)
        val result = mutableListOf<String>()
        for (item in eventArray) {
            if (!item.isJsonObject) continue
            val itemObj = item.asJsonObject
            if (matcher == null) {
                itemObj.get("command")?.asString?.let { result.add(it) }
            } else if (itemObj.get("matcher")?.asString == matcher) {
                val hooks = itemObj.getAsJsonArray("hooks") ?: continue
                for (hook in hooks) {
                    if (!hook.isJsonObject) continue
                    hook.asJsonObject.get("command")?.asString?.let { result.add(it) }
                }
            }
        }
        return result
    }

    private fun hookScript(name: String): String = JuggGlobalPathManager.rootDir.resolve("skills/hooks/$name").path

    private fun assertNestedHookCommands(
        settingsFile: File,
        startEventName: String,
        stopEventName: String,
        startCommandSuffix: String,
        stopCommandSuffix: String,
        clientArgument: String,
    ) {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val hooks = root.getAsJsonObject("hooks")
        val startEvent = hooks.getAsJsonArray(startEventName)
        val stopEvent = hooks.getAsJsonArray(stopEventName)
        assertTrue(findNestedCommand(startEvent, startCommandSuffix, clientArgument))
        assertTrue(findNestedCommand(stopEvent, stopCommandSuffix, clientArgument))
    }

    private fun assertNamedHookCommand(
        settingsFile: File,
        eventName: String,
        matcher: String?,
        commandSuffix: String,
        clientArgument: String,
    ) {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val namedHook = root.getAsJsonObject("jugg-android-dev-loop")
        val event = namedHook.getAsJsonArray(eventName)
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        for (entry in event) {
            val entryObject = entry.asJsonObject
            if (matcher != null && entryObject.get("matcher")?.asString != matcher) {
                continue
            }
            val commands = if (matcher == null) JsonArray().apply { add(entryObject) }
            else entryObject.getAsJsonArray("hooks")
            for (commandEntry in commands) {
                val command = commandEntry.asJsonObject.get("command")?.asString
                    ?.normalizeHookCommandText() ?: continue
                if (command.contains(normalizedSuffix) && command.endsWith("--client $clientArgument")) {
                    return
                }
            }
        }
        throw AssertionError("missing named hook event=$eventName matcher=$matcher in ${settingsFile.path}")
    }

    private fun assertFlatHookCommands(
        settingsFile: File,
        startEventName: String,
        stopEventName: String,
        startCommandSuffix: String,
        stopCommandSuffix: String,
        clientArgument: String,
    ) {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val hooks = root.getAsJsonObject("hooks")
        val startEvent = hooks.getAsJsonArray(startEventName)
        val stopEvent = hooks.getAsJsonArray(stopEventName)
        assertTrue(findFlatCommand(startEvent, startCommandSuffix, clientArgument))
        assertTrue(findFlatCommand(stopEvent, stopCommandSuffix, clientArgument))
    }

    private fun assertNestedToolHookCommands(
        settingsFile: File,
        editEventName: String,
        commandEventName: String,
        editCommandSuffix: String,
        commandCommandSuffix: String,
        clientArgument: String,
    ) {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val hooks = root.getAsJsonObject("hooks")
        assertTrue(findNestedCommand(hooks.getAsJsonArray(editEventName), editCommandSuffix, clientArgument))
        assertTrue(findNestedCommand(hooks.getAsJsonArray(commandEventName), commandCommandSuffix, clientArgument))
    }

    private fun assertFlatToolHookCommands(
        settingsFile: File,
        editEventName: String,
        commandEventName: String,
        editCommandSuffix: String,
        commandCommandSuffix: String,
        clientArgument: String,
    ) {
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val hooks = root.getAsJsonObject("hooks")
        assertTrue(findFlatCommand(hooks.getAsJsonArray(editEventName), editCommandSuffix, clientArgument))
        assertTrue(findFlatCommand(hooks.getAsJsonArray(commandEventName), commandCommandSuffix, clientArgument))
    }

    private fun findNestedCommand(eventArray: JsonArray, commandSuffix: String, clientArgument: String): Boolean {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val hookArray = item.asJsonObject.getAsJsonArray("hooks")
            for (hook in hookArray) {
                if (!hook.isJsonObject) {
                    continue
                }
                val command = hook.asJsonObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
                if (command.contains(normalizedSuffix) && command.endsWith("--client $clientArgument")) {
                    return true
                }
            }
        }
        return false
    }

    private fun assertNestedCommandMatcher(
        settingsFile: File,
        eventName: String,
        commandSuffix: String,
        matcher: String,
    ) {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val itemObj = item.asJsonObject
            if (itemObj.get("matcher")?.asString != matcher) {
                continue
            }
            val hooks = itemObj.getAsJsonArray("hooks")
            for (hook in hooks) {
                if (!hook.isJsonObject) {
                    continue
                }
                val command = hook.asJsonObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
                if (command.contains(normalizedSuffix)) {
                    return
                }
            }
        }
        throw AssertionError("missing matcher=$matcher command=$commandSuffix in ${settingsFile.path}#${eventName}")
    }

    private fun assertNoNestedCommandWithMatcher(
        settingsFile: File,
        eventName: String,
        commandSuffix: String,
        matcher: String,
    ) {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val itemObj = item.asJsonObject
            if (itemObj.get("matcher")?.asString != matcher) {
                continue
            }
            val hooks = itemObj.getAsJsonArray("hooks")
            for (hook in hooks) {
                if (!hook.isJsonObject) {
                    continue
                }
                val command = hook.asJsonObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
                if (command.contains(normalizedSuffix)) {
                    throw AssertionError("unexpected matcher=$matcher command=$commandSuffix in ${settingsFile.path}#${eventName}")
                }
            }
        }
    }

    private fun findFlatCommand(eventArray: JsonArray, commandSuffix: String, clientArgument: String): Boolean {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val itemObject: JsonObject = item.asJsonObject
            val command = itemObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
            if (command.contains(normalizedSuffix) && command.endsWith("--client $clientArgument")) {
                return true
            }
        }
        return false
    }

    private fun assertFlatCommandMatcher(
        settingsFile: File,
        eventName: String,
        commandSuffix: String,
        matcher: String,
    ) {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val itemObject = item.asJsonObject
            if (itemObject.get("matcher")?.asString != matcher) {
                continue
            }
            val command = itemObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
            if (command.contains(normalizedSuffix)) {
                return
            }
        }
        throw AssertionError("missing matcher=$matcher command=$commandSuffix in ${settingsFile.path}#$eventName")
    }

    private fun assertNoFlatCommandWithMatcher(
        settingsFile: File,
        eventName: String,
        commandSuffix: String,
        matcher: String,
    ) {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val itemObject = item.asJsonObject
            if (itemObject.get("matcher")?.asString != matcher) {
                continue
            }
            val command = itemObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
            if (command.contains(normalizedSuffix)) {
                throw AssertionError("unexpected matcher=$matcher command=$commandSuffix in ${settingsFile.path}#$eventName")
            }
        }
    }

    private fun countNestedCommandsContaining(
        settingsFile: File,
        eventName: String,
        matcher: String,
        commandText: String,
    ): Int {
        val normalizedText = commandText.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        var count = 0
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val itemObj = item.asJsonObject
            if (itemObj.get("matcher")?.asString != matcher) {
                continue
            }
            val hooks = itemObj.getAsJsonArray("hooks")
            for (hook in hooks) {
                if (!hook.isJsonObject) {
                    continue
                }
                val command = hook.asJsonObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
                if (command.contains(normalizedText)) {
                    count++
                }
            }
        }
        return count
    }

    private fun String.asJsonStringValue(): String {
        return replace("\\", "\\\\").replace("\"", "\\\"")
    }

    private fun String.normalizeHookCommandText(): String {
        return replace('\\', '/')
    }

    private fun assertNestedCommandUsesPython3(
        settingsFile: File,
        eventName: String,
        commandSuffix: String,
    ) {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val hooks = item.asJsonObject.getAsJsonArray("hooks")
            for (hook in hooks) {
                if (!hook.isJsonObject) {
                    continue
                }
                val command = hook.asJsonObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
                if (command.contains(normalizedSuffix)) {
                    assertTrue("command should start with python3: $command", command.startsWith("python3 "))
                    return
                }
            }
        }
        throw AssertionError("missing command with suffix $commandSuffix in ${settingsFile.path}")
    }

    private fun assertFlatCommandUsesPython3(
        settingsFile: File,
        eventName: String,
        commandSuffix: String,
    ) {
        val normalizedSuffix = commandSuffix.normalizeHookCommandText()
        val root = JsonParser.parseString(settingsFile.readText()).asJsonObject
        val eventArray = root.getAsJsonObject("hooks").getAsJsonArray(eventName)
        for (item in eventArray) {
            if (!item.isJsonObject) {
                continue
            }
            val command = item.asJsonObject.get("command")?.asString?.normalizeHookCommandText() ?: continue
            if (command.contains(normalizedSuffix)) {
                assertTrue("command should start with python3: $command", command.startsWith("python3 "))
                return
            }
        }
        throw AssertionError("missing command with suffix $commandSuffix in ${settingsFile.path}")
    }
}
