package com.sickworm.intellij.jugg.ai.skills

import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.intellij.openapi.diagnostic.Logger
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.File
import java.nio.file.Files

class JuggHookPathCompatibilityTest {

    private val logger = mock(Logger::class.java)
    private val pythonCommand = "python3"

    @Test
    fun installForClaude_shouldInjectJuggSkillsHooksPath() {
        val userHome = Files.createTempDirectory("jugg-home-hook-config-path").toFile()

        JuggHookInstaller.installForClaude(userHome, logger, pythonCommand)

        val content = File(userHome, ".claude/settings.json").readText()
        assertTrue(content.contains(JuggGlobalPathManager.hooksDir.resolve("start.py").invariantSeparatorsPath))
        assertTrue(content.contains(JuggGlobalPathManager.hooksDir.resolve("stop.py").invariantSeparatorsPath))
        assertTrue(content.contains(JuggGlobalPathManager.hooksDir.resolve("edit.py").invariantSeparatorsPath))
        assertTrue(content.contains(JuggGlobalPathManager.hooksDir.resolve("command.py").invariantSeparatorsPath))
    }
}
