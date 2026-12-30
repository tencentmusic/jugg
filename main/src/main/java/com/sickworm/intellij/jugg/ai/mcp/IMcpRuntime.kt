package com.sickworm.intellij.jugg.ai.mcp

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.IIncrementalCompileFallbackChecker
import com.sickworm.intellij.jugg.compiler.IncrementalApkExporter
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.project.runtime.ICompileCacheManager
import com.sickworm.intellij.jugg.project.runtime.IRunConfigManager

/**
 * IMcpRuntime exposes project/runtime services required by MCP tool actions.
 */
interface IMcpRuntime {
    val logger: Logger
    val projectDir: String
    val compileLatestLogPath: String
    val deployTargetManager: IDeployTargetManager
    val deployStateManager: IDeployStateManager?
    val deployFileManager: DeployFileManager?
    val forceGradleCompileHelper: ForceGradleCompileHelper
    val juggConfigurationRunner: IJuggConfigurationRunner

    /**
     * Checks at status-query time whether incremental compile would fall back to Gradle.
     * Returns the fallback reason when fallback is required, or null when incremental compile
     * can proceed.
     */
    val incrementalCompileFallbackChecker: IIncrementalCompileFallbackChecker?

    /** Project-scoped run configuration manager for CLI/MCP CRUD and selection operations. */
    val runConfigManager: IRunConfigManager? get() = null

    /** Project-scoped compilation cache manager for copy, save, restore, list, and drop operations. */
    val cacheManager: ICompileCacheManager? get() = null

    /** Project-scoped exporter shared by IDEA UI and MCP/CLI for exporting compiled incremental APKs. */
    val apkExporter: IncrementalApkExporter? get() = null

    /** Returns the active run configuration's custom APK signing script when enabled, or empty otherwise. */
    fun resolveCustomApkSignScript(): String = ""

    /** Ensures the target project run configuration is initialized before a cross-worktree cache copy. */
    fun ensureProjectInitializedForCacheCopy(): CacheCopyInitResult = CacheCopyInitResult()

    /**
     * Refreshes file-change state before status snapshots are read.
     */
    fun refreshChangedFilesForStatus()

    /** Serializes status refresh and snapshot reads with project write transactions. */
    fun <T> withProjectStateLocked(action: () -> T): T

    /** Serializes a named project write transaction with runtime-owner recovery. */
    fun <T> withProjectStateLocked(command: String, action: () -> T): T = withProjectStateLocked(action)

    /** Reads project state under the project lock only when the lock is immediately available. */
    fun <T : Any> tryWithProjectStateLocked(action: () -> T): T?

    /**
     * Returns whether app process/deploy state is currently ready for runtime tools.
     */
    fun isAppReadyDeploy(): Boolean
}

/**
 * Outcome of preparing the target project's run configuration before a cross-worktree cache copy.
 */
data class CacheCopyInitResult(
    val errorMessage: String? = null,
    val migrationSummary: String? = null,
)

/**
 * IMcpInvoker executes one MCP JSON-RPC request and returns a JSON-RPC response.
 */
interface IMcpInvoker {
    fun invokeMcp(request: McpJsonRpcRequest): McpJsonRpcResponse
}
