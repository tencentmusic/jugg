package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.CacheCopyInitResult
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcResponse
import com.sickworm.intellij.jugg.ai.mcp.McpToolInvoker
import com.sickworm.intellij.jugg.ai.mcp.McpToolRegistry
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.IIncrementalCompileFallbackChecker
import com.sickworm.intellij.jugg.compiler.IncrementalApkExporter
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.project.runtime.ICompileCacheManager
import com.sickworm.intellij.jugg.project.runtime.ILiveCacheSourceHost
import com.sickworm.intellij.jugg.project.runtime.IRunConfigManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.project.runtime.RuntimeOwnerChangeEvent
import java.io.File

/** Owns the standalone MCP and project service lifecycle for one project. */
class StandaloneProjectRuntime internal constructor(
    projectDirectory: File,
    runtimeInfo: RuntimeInfo,
    activity: StandaloneDaemonActivity,
    toolRegistry: McpToolRegistry,
    resources: StandaloneProjectResources,
    findLiveSourceHost: (File) -> ILiveCacheSourceHost? = { null },
) : IMcpRuntime, AutoCloseable {
    private val services = StandaloneProjectServices(projectDirectory.canonicalFile, runtimeInfo, activity, resources, findLiveSourceHost)
    private val configurationRunner = StandaloneConfigurationRunner(services, activity).also { runner ->
        services.isCompilingProvider = { runner.isCompiling }
    }
    private val gradleCompileHelper = StandaloneForceGradleCompileHelper(
        configurationRunner,
        services.configurationStore,
        services.logger,
    )
    private val invoker = McpToolInvoker(services.projectDir.path, this, toolRegistry)

    override val projectDir: String = services.projectDir.path
    override val compileLatestLogPath: String = File(services.pathManager.standaloneCliLogDir, "compile_latest.log").absolutePath
    override val logger: Logger = services.logger
    override val deployTargetManager: IDeployTargetManager = services.deployTargetManager
    override val deployStateManager: IDeployStateManager = services.deployStateManager
    override val deployFileManager: DeployFileManager = services.deployFileManager
    override val forceGradleCompileHelper: ForceGradleCompileHelper = gradleCompileHelper
    override val juggConfigurationRunner: IJuggConfigurationRunner = configurationRunner
    override val incrementalCompileFallbackChecker: IIncrementalCompileFallbackChecker = services.compilerHelper
    override val runConfigManager: IRunConfigManager = StandaloneRunConfigManager(services) { configurationRunner.isCompiling }
    override val cacheManager: ICompileCacheManager = services.cacheSnapshotStore
    override val apkExporter: IncrementalApkExporter = IncrementalApkExporter(
        pathManager = services.pathManager,
        deployFileManager = services.deployFileManager,
        deployHistoryManager = services.deployHistoryManager,
        compileContextManager = services.compileContextManager,
        juggConfigurationRunner = configurationRunner,
        fileChangeManager = services.fileChangeManager,
        logger = services.logger,
    )
    val ownerChange: RuntimeOwnerChangeEvent? = services.ownerChange

    override fun ensureProjectInitializedForCacheCopy(): CacheCopyInitResult {
        if (configurationRunner.isCompiling) {
            return CacheCopyInitResult(errorMessage = "Target project is currently compiling.")
        }
        val initialization = runCatching {
            services.runProjectWriteLocked("Initialize standalone project before cache copy") {
                StandaloneProjectInitializer(
                    services.pathManager,
                    services.compileEnvironmentSource,
                    services.logger,
                ).initialize()
            }
        }.getOrElse { error ->
            services.logger.warn("Standalone project initialization before cache copy failed", error)
            return CacheCopyInitResult(errorMessage = error.message ?: error.javaClass.simpleName)
        }
        val migrationSummary = initialization.migrationSummary?.takeIf { it.isNotBlank() }
        migrationSummary?.let(services.logger::info)
        return CacheCopyInitResult(
            errorMessage = initialization.takeUnless { it.isSuccess }?.message,
            migrationSummary = migrationSummary,
        )
    }

    internal fun liveCacheSourceHost(): ILiveCacheSourceHost = services.liveCacheSourceHost()

    fun invokeMcp(request: McpJsonRpcRequest): McpJsonRpcResponse = invoker.invokeMcp(request)

    override fun refreshChangedFilesForStatus() = services.refreshChangedFiles()

    override fun resolveCustomApkSignScript(): String {
        val current = services.configurationStore.loadCurrent() ?: return ""
        return current.customApkSignScript.takeIf { current.enableCustomApkSignScript }.orEmpty()
    }

    override fun <T> withProjectStateLocked(action: () -> T): T {
        return withProjectStateLocked("Read Jugg status", action)
    }

    override fun <T> withProjectStateLocked(command: String, action: () -> T): T {
        return services.runProjectWriteLocked(command, action)
    }

    override fun <T : Any> tryWithProjectStateLocked(action: () -> T): T? {
        return services.tryRunProjectWriteLocked("Read Jugg status", action)
    }

    override fun isAppReadyDeploy(): Boolean = deployStateManager.updateDeployState().isReadyDeploy

    internal fun deployEnvironment() = services.deployEnvironment()

    override fun close() = services.close()
}
