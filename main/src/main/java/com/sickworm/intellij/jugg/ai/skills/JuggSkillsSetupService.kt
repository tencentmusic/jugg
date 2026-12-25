package com.sickworm.intellij.jugg.ai.skills

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.skills.agents.InstallAgents
import java.io.File

enum class AgentSelectionMode {
    AUTO,
    ALL,
    EXPLICIT,
}

data class SkillsSetupRequest(
    val selectionMode: AgentSelectionMode = AgentSelectionMode.AUTO,
    val explicitClients: Set<InstallClient> = emptySet(),
    val installHooks: Boolean = true,
    val disableHookBlock: Boolean = false,
    val dryRun: Boolean = false,
    val listOnly: Boolean = false,
)

data class ClientInspection(
    val agent: String,
    val detected: Boolean,
    val skillInstalled: Boolean,
    val skillPaths: List<String>,
    val hookFiles: List<String>,
)

data class ClientSetupResult(
    val agent: String,
    val detected: Boolean,
    val skillStatus: String,
    val skillPaths: List<String>,
    val hookStatus: String,
    val hookFiles: List<String>,
    val reasons: List<String>,
)

data class SkillsSetupReport(
    val status: String,
    val message: String,
    val dryRun: Boolean,
    val listOnly: Boolean,
    val hooksEnabled: Boolean,
    val disableHookBlock: Boolean,
    val detectedClients: List<String>,
    val selectedClients: List<String>,
    val clients: List<ClientInspection>,
    val results: List<ClientSetupResult>,
) {
    val isSuccess: Boolean
        get() = status == "OK"
}

/**
 * Shared orchestration for detecting AI clients and installing Jugg skills and hooks
 * across both the IDE dialog and the standalone CLI.
 */
object JuggSkillsSetupService {

    private val SUCCESS_HOOK_STATUSES = setOf("ok", "already_installed", "skip")
    private val OK_CLIENT_HOOK_STATUSES = setOf("ok", "already_installed", "skipped")

    fun parseClient(raw: String): InstallClient? {
        val normalized = raw.trim().lowercase()
        if (normalized == ".agents") {
            return InstallClient.AGENTS
        }
        return InstallClient.values().firstOrNull { it.cliName == normalized }
    }

    /**
     * A client is considered detected when its home root exists (e.g. ~/.claude, ~/.codex),
     * even if its skills directory has not been created yet, or when any skill target exists.
     */
    fun isClientDetected(
        client: InstallClient,
        userHome: File = File(System.getProperty("user.home")),
    ): Boolean {
        val agentRoot = InstallAgents.resolveAgentInstaller(client)
            .resolvePrimarySkillRoot(userHome)
            .parentFile
        if (agentRoot?.exists() == true) {
            return true
        }
        return JuggSkillInstaller.getInstallDirs(client, userHome).any { it.exists() }
    }

    fun detectClients(userHome: File = File(System.getProperty("user.home"))): Set<InstallClient> {
        return InstallClient.values().filterTo(LinkedHashSet()) { isClientDetected(it, userHome) }
    }

    /**
     * Determines whether a client should be auto-selected in CLI `auto` mode and
     * checked by default in the IDE install dialog.
     *
     * Dedicated clients are selected whenever detected on disk. The universal
     * `~/.agents` channel is selected only when Jugg's skill is already installed
     * there, or when `~/.agents` is detected with no dedicated client present,
     * avoiding duplicate skill installs for clients that scan both directories.
     */
    fun shouldAutoSelectClient(
        client: InstallClient,
        userHome: File = File(System.getProperty("user.home")),
    ): Boolean {
        if (!isClientDetected(client, userHome)) {
            return false
        }
        if (client != InstallClient.AGENTS) {
            return true
        }
        if (JuggSkillInstaller.getInstallDirs(client, userHome).any { it.exists() }) {
            return true
        }
        return InstallClient.values().none { it != InstallClient.AGENTS && isClientDetected(it, userHome) }
    }

    fun selectAutoClients(userHome: File = File(System.getProperty("user.home"))): List<InstallClient> {
        return InstallClient.values().filter { shouldAutoSelectClient(it, userHome) }
    }

    fun inspectClients(userHome: File = File(System.getProperty("user.home"))): List<ClientInspection> {
        return InstallClient.values()
            .sortedBy { it.cliName }
            .map { client ->
                val skillDirs = JuggSkillInstaller.getInstallDirs(client, userHome)
                val hookFiles = resolveHookFiles(client, userHome)
                ClientInspection(
                    agent = client.cliName,
                    detected = isClientDetected(client, userHome),
                    skillInstalled = skillDirs.any { File(it, "SKILL.md").isFile },
                    skillPaths = skillDirs.map { it.path },
                    hookFiles = hookFiles,
                )
            }
    }

    fun execute(
        request: SkillsSetupRequest,
        logger: Logger,
        userHome: File = File(System.getProperty("user.home")),
        projectDir: File = File("."),
        pythonCommandProvider: () -> String = { PythonRuntimeResolver.requireCommand() },
    ): SkillsSetupReport {
        val inspections = inspectClients(userHome)
        val inspectionByAgent = inspections.associateBy { it.agent }
        val detectedAgents = inspections.filter { it.detected }.map { it.agent }

        if (request.listOnly) {
            val summary = if (detectedAgents.isEmpty()) {
                "No supported AI agent directories detected under ${userHome.path}."
            } else {
                "Detected AI agents: ${detectedAgents.joinToString(", ")}."
            }
            return SkillsSetupReport(
                status = "OK",
                message = summary,
                dryRun = request.dryRun,
                listOnly = true,
                hooksEnabled = request.installHooks,
                disableHookBlock = request.disableHookBlock,
                detectedClients = detectedAgents,
                selectedClients = emptyList(),
                clients = inspections,
                results = emptyList(),
            )
        }

        val selectedClients: List<InstallClient> = when (request.selectionMode) {
            AgentSelectionMode.AUTO -> selectAutoClients(userHome)
            AgentSelectionMode.ALL -> InstallClient.values().toList()
            AgentSelectionMode.EXPLICIT -> request.explicitClients.toList()
        }.sortedBy { it.cliName }

        val selectedAgents = selectedClients.map { it.cliName }
        if (selectedClients.isEmpty()) {
            val available = InstallClient.values().map { it.cliName }.sorted().joinToString("|")
            return SkillsSetupReport(
                status = "ERROR",
                message = "No supported AI agent directories detected under ${userHome.path}. " +
                    "Specify target agents explicitly with --agents <$available|all>.",
                dryRun = request.dryRun,
                listOnly = false,
                hooksEnabled = request.installHooks,
                disableHookBlock = request.disableHookBlock,
                detectedClients = detectedAgents,
                selectedClients = emptyList(),
                clients = inspections,
                results = emptyList(),
            )
        }

        if (request.dryRun) {
            val plannedResults = selectedClients.map { client ->
                val inspection = inspectionByAgent.getValue(client.cliName)
                val willInstallHooks = request.installHooks && inspection.hookFiles.isNotEmpty()
                ClientSetupResult(
                    agent = client.cliName,
                    detected = inspection.detected,
                    skillStatus = "planned",
                    skillPaths = inspection.skillPaths,
                    hookStatus = if (willInstallHooks) "planned" else "skipped",
                    hookFiles = if (willInstallHooks) inspection.hookFiles else emptyList(),
                    reasons = emptyList(),
                )
            }
            return SkillsSetupReport(
                status = "OK",
                message = "Dry run: planned installation for ${selectedAgents.joinToString(", ")}.",
                dryRun = true,
                listOnly = false,
                hooksEnabled = request.installHooks,
                disableHookBlock = request.disableHookBlock,
                detectedClients = detectedAgents,
                selectedClients = selectedAgents,
                clients = inspections,
                results = plannedResults,
            )
        }

        val skillSummary = JuggSkillInstaller.install(projectDir, selectedClients.toSet(), logger, userHome)
        val skillResultByAgent = skillSummary.results.associateBy { it.agent }

        val hookEligibleClients = selectedClients
            .filter { resolveHookFiles(it, userHome).isNotEmpty() }
            .toSet()

        var globalHookError: String? = null
        val hookSummary: HookInstallSummary = if (request.installHooks && hookEligibleClients.isNotEmpty()) {
            runCatching {
                val pythonCommand = pythonCommandProvider()
                JuggSkillInstaller.installHooks(logger, userHome).getOrThrow()
                JuggSkillInstaller.setHookBlockDisabled(request.disableHookBlock, logger, userHome).getOrThrow()
                JuggHookInstaller.installForClients(
                    clients = hookEligibleClients,
                    userHome = userHome,
                    logger = logger,
                    pythonCommand = pythonCommand,
                )
            }.getOrElse { error ->
                val reason = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
                globalHookError = "HOOKS:$reason"
                logger.warn("[Install Jugg Skills] hook installation failed: $reason", error)
                HookInstallSummary(emptyList())
            }
        } else {
            if (request.disableHookBlock) {
                JuggSkillInstaller.setHookBlockDisabled(true, logger, userHome)
                    .onFailure { error ->
                        val reason = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
                        globalHookError = "HOOK_BLOCK:$reason"
                        logger.warn("[Install Jugg Skills] failed to update DISABLE_BLOCK: $reason", error)
                    }
            }
            HookInstallSummary(emptyList())
        }

        val hookPathToAgent = selectedClients
            .flatMap { client ->
                resolveHookFiles(client, userHome).map { path -> path to client.cliName }
            }
            .toMap()
        val hookResultsByAgent = hookSummary.results.groupBy { hookPathToAgent[it.path] }

        val clientResults = selectedClients.map { client ->
            val agentName = client.cliName
            val skillResult = skillResultByAgent[agentName]
            val skillStatus = skillResult?.skillStatus ?: "fail"
            val reasons = mutableListOf<String>()
            if (skillResult != null) {
                reasons.addAll(skillResult.reasons)
            }

            val actualHookFiles = resolveHookFiles(client, userHome)
            val agentHookResults = hookResultsByAgent[agentName].orEmpty()
            val hookStatus = when {
                !request.installHooks || actualHookFiles.isEmpty() -> "skipped"
                globalHookError != null -> {
                    reasons.add(globalHookError!!)
                    "fail"
                }
                agentHookResults.isEmpty() -> "ok"
                agentHookResults.all { it.status in SUCCESS_HOOK_STATUSES } -> {
                    when {
                        agentHookResults.any { it.status == "ok" } -> "ok"
                        agentHookResults.any { it.status == "already_installed" } -> "already_installed"
                        else -> "skipped"
                    }
                }
                else -> {
                    agentHookResults
                        .filter { it.status !in SUCCESS_HOOK_STATUSES }
                        .map { it.reason?.takeIf(String::isNotBlank) ?: it.status }
                        .forEach { reasons.add("HOOK:$it") }
                    "fail"
                }
            }

            ClientSetupResult(
                agent = agentName,
                detected = inspectionByAgent[agentName]?.detected == true,
                skillStatus = skillStatus,
                skillPaths = JuggSkillInstaller.getInstallDirs(client, userHome).map { it.path },
                hookStatus = hookStatus,
                hookFiles = if (request.installHooks && actualHookFiles.isNotEmpty()) {
                    agentHookResults.map { it.path }.ifEmpty { actualHookFiles }
                } else {
                    emptyList()
                },
                reasons = reasons.distinct(),
            )
        }

        val allOk = globalHookError == null && clientResults.all {
            it.skillStatus == "ok" && it.hookStatus in OK_CLIENT_HOOK_STATUSES
        }
        val status = if (allOk) "OK" else "ERROR"
        val message = if (allOk) {
            val scope = if (request.installHooks && hookEligibleClients.isNotEmpty()) "skills and hooks" else "skills"
            "Installed Jugg $scope for: ${selectedAgents.joinToString(", ")}."
        } else {
            val failedAgents = clientResults
                .filter { it.skillStatus != "ok" || it.hookStatus !in OK_CLIENT_HOOK_STATUSES }
                .map { it.agent }
            val detail = globalHookError?.let { " ($it)" } ?: ""
            "Install completed with issues for: ${failedAgents.joinToString(", ")}$detail."
        }

        return SkillsSetupReport(
            status = status,
            message = message,
            dryRun = false,
            listOnly = false,
            hooksEnabled = request.installHooks,
            disableHookBlock = request.disableHookBlock,
            detectedClients = detectedAgents,
            selectedClients = selectedAgents,
            clients = inspectClients(userHome),
            results = clientResults,
        )
    }

    private fun resolveHookFiles(client: InstallClient, userHome: File): List<String> {
        return InstallAgents.resolveAgentInstaller(client)
            .resolveHookTargets(userHome)
            .map { it.settingsFile.path }
            .distinct()
    }
}
