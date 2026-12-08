package com.sickworm.intellij.jugg.cmdline.standalone

import com.google.gson.Gson
import com.sickworm.intellij.jugg.ai.skills.AgentSelectionMode
import com.sickworm.intellij.jugg.ai.skills.InstallClient
import com.sickworm.intellij.jugg.ai.skills.JuggSkillsSetupService
import com.sickworm.intellij.jugg.ai.skills.SkillsSetupReport
import com.sickworm.intellij.jugg.ai.skills.SkillsSetupRequest
import com.sickworm.intellij.jugg.logger.JuggLogger
import java.io.File
import java.io.PrintStream

internal const val INSTALL_SKILLS_ARGUMENT = "--install-skills"
internal const val INSTALL_SKILLS_JSON_PREFIX = "JUGG_INSTALL_SKILLS_JSON:"

internal data class ParsedInstallSkillsArgs(
    val request: SkillsSetupRequest,
    val userHome: File,
)

/**
 * Handles `jugg-standalone --install-skills ...` without starting the MCP daemon.
 */
internal object StandaloneInstallSkillsCommand {
    private val gson = Gson()

    fun isInstallSkills(args: Array<String>): Boolean {
        if (args.isEmpty()) return false
        if (args[0] == INSTALL_SKILLS_ARGUMENT) return true
        if (args.any { it == INSTALL_SKILLS_ARGUMENT }) {
            throw IllegalArgumentException("$INSTALL_SKILLS_ARGUMENT must be the first argument")
        }
        return false
    }

    fun parseArgs(
        args: Array<String>,
        defaultUserHome: File = File(System.getProperty("user.home")),
    ): ParsedInstallSkillsArgs {
        require(args.isNotEmpty() && args[0] == INSTALL_SKILLS_ARGUMENT) {
            "Expected $INSTALL_SKILLS_ARGUMENT"
        }
        var selectionMode: AgentSelectionMode? = null
        val explicitClients = LinkedHashSet<InstallClient>()
        var installHooks = true
        var disableHookBlock = false
        var dryRun = false
        var listOnly = false
        var userHome = defaultUserHome

        fun applyAgentToken(rawToken: String) {
            val token = rawToken.trim().lowercase()
            if (token.isEmpty()) {
                throw IllegalArgumentException("Empty agent name in --agents")
            }
            when (token) {
                "auto" -> {
                    require(selectionMode == null || selectionMode == AgentSelectionMode.AUTO) {
                        "Cannot combine 'auto' with other --agents values"
                    }
                    selectionMode = AgentSelectionMode.AUTO
                }
                "all" -> {
                    require(selectionMode == null || selectionMode == AgentSelectionMode.ALL) {
                        "Cannot combine 'all' with other --agents values"
                    }
                    selectionMode = AgentSelectionMode.ALL
                }
                else -> {
                    val client = JuggSkillsSetupService.parseClient(token)
                        ?: throw IllegalArgumentException(
                            "Unknown agent '$rawToken'. Supported: " +
                                InstallClient.values().joinToString(", ") { it.cliName } + ", auto, all"
                        )
                    require(selectionMode == null || selectionMode == AgentSelectionMode.EXPLICIT) {
                        "Cannot combine '${selectionMode?.name?.lowercase()}' with explicit agent '$rawToken'"
                    }
                    selectionMode = AgentSelectionMode.EXPLICIT
                    explicitClients.add(client)
                }
            }
        }

        fun applyAgentsValue(rawValue: String) {
            val tokens = rawValue.split(',')
            require(tokens.isNotEmpty() && rawValue.isNotBlank()) { "--agents requires at least one agent name" }
            tokens.forEach(::applyAgentToken)
        }

        var index = 1
        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "--agent" || arg == "--agents" -> {
                    require(index + 1 < args.size) { "$arg requires a value" }
                    applyAgentsValue(args[++index])
                }
                arg.startsWith("--agent=") -> applyAgentsValue(arg.substringAfter('='))
                arg.startsWith("--agents=") -> applyAgentsValue(arg.substringAfter('='))
                arg == "--hooks" -> installHooks = true
                arg == "--no-hooks" -> installHooks = false
                arg == "--disable-hook-block" -> disableHookBlock = true
                arg == "--dry-run" -> dryRun = true
                arg == "--list" -> listOnly = true
                arg == "--user-home" -> {
                    require(index + 1 < args.size) { "--user-home requires a path" }
                    val path = args[++index].trim()
                    require(path.isNotEmpty()) { "--user-home requires a non-empty path" }
                    userHome = File(path)
                }
                arg.startsWith("--user-home=") -> {
                    val path = arg.substringAfter('=').trim()
                    require(path.isNotEmpty()) { "--user-home requires a non-empty path" }
                    userHome = File(path)
                }
                else -> throw IllegalArgumentException("Unknown --install-skills argument: $arg")
            }
            index++
        }

        return ParsedInstallSkillsArgs(
            request = SkillsSetupRequest(
                selectionMode = selectionMode ?: AgentSelectionMode.AUTO,
                explicitClients = explicitClients,
                installHooks = installHooks,
                disableHookBlock = disableHookBlock,
                dryRun = dryRun,
                listOnly = listOnly,
            ),
            userHome = userHome,
        )
    }

    fun execute(
        args: Array<String>,
        out: PrintStream = System.out,
        defaultUserHome: File = File(System.getProperty("user.home")),
    ): Int {
        val parsed = parseArgs(args, defaultUserHome)
        val logger = JuggLogger.getGlobalLogger("StandaloneInstallSkills")
        val report: SkillsSetupReport = JuggSkillsSetupService.execute(
            request = parsed.request,
            logger = logger,
            userHome = parsed.userHome,
        )
        out.println(INSTALL_SKILLS_JSON_PREFIX + gson.toJson(report))
        return if (report.isSuccess) 0 else 1
    }
}
