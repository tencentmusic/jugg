package com.sickworm.intellij.jugg.ai.skills.agents

import com.sickworm.intellij.jugg.ai.skills.InstallClient
import java.io.File

/**
 * Install channel for the cross-client universal ~/.agents skills directory (skills only).
 */
object AgentsAgentInstaller : IAgentInstaller {
    override val client: InstallClient = InstallClient.AGENTS

    override fun resolvePrimarySkillRoot(userHome: File): File {
        return File(userHome, ".agents/skills")
    }
}
