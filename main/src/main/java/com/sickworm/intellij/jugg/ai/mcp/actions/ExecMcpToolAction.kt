package com.sickworm.intellij.jugg.ai.mcp.actions

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpArtifact
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.probe.RuntimeProbeCompiler
import com.sickworm.intellij.jugg.ai.mcp.viewhierarchy.ViewHierarchyClient
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.WeakHashMap

/**
 * ExecMcpToolAction implements MCP tool `exec`: compiles an isolated Kotlin/Java probe snippet
 * against the merged non-test project classpath and executes it once inside the running Jugg-deployed app.
 */
class ExecMcpToolAction : McpToolAction {

    override val toolName: String = McpToolActionRegistry.ToolNames.EXEC

    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Compile an isolated Kotlin/Java snippet and execute it once inside the running " +
            "Jugg-deployed debuggable app without restarting or editing project files. " +
            "Receives a slim ProbeContext (`ctx`): `ctx.app`, `ctx.topActivity`, `ctx.viewModels()`, " +
            "`ctx.rootViews()`, `ctx.field(target, name)`, `ctx.setField(target, name, value)`, " +
            "and `ctx.call(target, name, ...args)`. " +
            "Never auto-retries after sending to the device. " +
            "Use for: inspecting live Activity/Fragment/ViewModel/singleton heap state, checking touch/view overlays, " +
            "or injecting edge-case runtime state with allowWrite=true.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "serial" to McpToolSchemas.serialProperty,
                "code" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Kotlin or Java snippet body to run with `ctx: ProbeContext`. " +
                        "Kotlin snippets support both implicit last-expression return and explicit `return`.",
                ),
                "lang" to McpJsonSchemaProperty(
                    type = "string",
                    `enum` = listOf("kotlin", "java"),
                    default = "kotlin",
                    description = "Snippet language. Default: kotlin.",
                ),
                "imports" to McpJsonSchemaProperty(
                    type = "array",
                    description = "Optional extra import declarations (e.g. 'android.view.ViewGroup').",
                    items = McpJsonSchemaProperty(type = "string"),
                ),
                "thread" to McpJsonSchemaProperty(
                    type = "string",
                    `enum` = listOf("main", "background"),
                    default = "main",
                    description = "Execution thread inside the app process. Default: main.",
                ),
                "allowWrite" to McpJsonSchemaProperty(
                    type = "boolean",
                    default = false,
                    description = "Explicit opt-in for mutating runtime state (enables ctx.setField and marks processMutated=true). Default: false.",
                ),
                "depth" to McpJsonSchemaProperty(
                    type = "integer",
                    default = 2,
                    minimum = 1.0,
                    maximum = 5.0,
                    description = "Max object serialization depth (1..5). Default: 2.",
                ),
                "timeoutMs" to McpJsonSchemaProperty(
                    type = "integer",
                    default = 5000,
                    minimum = 100.0,
                    maximum = 10000.0,
                    description = "App-side execution timeout in milliseconds (100..10000). Default: 5000.",
                ),
            ),
            required = listOf("projectDir", "code"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    @OptIn(ExperimentalStdlibApi::class)
    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val logger = runtime.logger.getInstance("ExecMcpToolAction")

        val code = (arguments["code"] as? String)?.takeIf { it.isNotBlank() }
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec failed. Reason: 'code' is required and must be non-blank.",
                errorCode = McpErrorCode.INVALID_PARAMS,
            )

        val language = RuntimeProbeCompiler.Language.parse(arguments["lang"] as? String)
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec failed. Reason: 'lang' must be 'kotlin' or 'java'.",
                errorCode = McpErrorCode.INVALID_PARAMS,
            )

        val imports = parseImports(arguments["imports"])
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec failed. Reason: 'imports' must be an array of strings.",
                errorCode = McpErrorCode.INVALID_PARAMS,
            )

        val thread = (arguments["thread"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "main"
        if (thread != "main" && thread != "background") {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec failed. Reason: 'thread' must be 'main' or 'background'.",
                errorCode = McpErrorCode.INVALID_PARAMS,
            )
        }

        val allowWrite = (arguments["allowWrite"] as? Boolean) ?: false
        val depth = ((arguments["depth"] as? Number)?.toInt() ?: DEFAULT_DEPTH).coerceIn(1, 5)
        val timeoutMs = ((arguments["timeoutMs"] as? Number)?.toInt() ?: DEFAULT_TIMEOUT_MS).coerceIn(100, 10_000)

        val compileContext = runtime.compileContext
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec failed. Reason: project compile context is unavailable. " +
                    "Run a full build (`gradle-build`) or sync first.",
                errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
            )

        val targetDeviceSerial = arguments.deviceSerial()
        val selected = when (val result = resolveMcpSingleDevice(runtime, toolName, targetDeviceSerial)) {
            is McpSingleDeviceResult.Selected -> result
            is McpSingleDeviceResult.Failure -> {
                logger.warn("exec failed: device selection failed")
                return result.result
            }
        }
        val targetDevices = selected.targetDevices()

        val packageName = resolvePackageName(runtime)
            ?: return McpToolResult.internalErrorResult(
                toolName,
                "failed to resolve package name for ViewHierarchy server",
            ).withTargetDevices(targetDevices)

        val preWaitResult = McpAppReadyGuard.waitBeforeRuntimeObserve(runtime, toolName, targetDeviceSerial)
        if (!preWaitResult.isReady) {
            logger.warn("exec failed: app not ready")
            return (preWaitResult.errorResult
                ?: McpToolResult.internalErrorResult(toolName, "app is not ready"))
                .withTargetDevices(targetDevices)
        }

        val compiler = synchronized(compilersByRuntime) {
            compilersByRuntime.getOrPut(runtime) { RuntimeProbeCompiler(runtime.logger) }
        }
        val compileOutcome = synchronized(compiler) {
            compiler.compile(compileContext, code, language, imports)
        }
        if (!compileOutcome.ok || compileOutcome.dexBytes == null || compileOutcome.className == null) {
            val data = buildMap<String, Any> {
                put("stage", "compile")
                put("lang", language.wireValue)
                put("compileMs", compileOutcome.compileMs)
                if (compileOutcome.diagnostics.isNotEmpty()) {
                    put("diagnostics", compileOutcome.diagnostics)
                }
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec compile failed: ${compileOutcome.errorMessage ?: "unknown compile error"}",
                data = data,
                errorCode = McpErrorCode.INTERNAL_ERROR,
            ).withTargetDevices(targetDevices)
        }

        // Never auto-retry after sending DEX to the app process to avoid re-executing side effects.
        val client = ViewHierarchyClient(selected.adb, packageName)
        val execOutcome = client.execDex(
            dexBytes = compileOutcome.dexBytes,
            className = compileOutcome.className,
            thread = thread,
            allowWrite = allowWrite,
            maxDepth = depth,
            timeoutMs = timeoutMs,
        ) ?: return withDispatchCaution(
            ViewHierarchyFailureDiagnoser.unavailableResult(
                toolName = toolName,
                adb = selected.adb,
                packageName = packageName,
                fallbackMessage = "ViewHierarchy server is unavailable or timed out during exec_dex",
                data = mapOf(
                    "stage" to "execute",
                    "compileMs" to compileOutcome.compileMs,
                    "allowWrite" to allowWrite,
                ),
            ),
            caution = "Probe execution may already have started on device; avoid blindly retrying mutating code.",
        ).withTargetDevices(targetDevices)

        if (!execOutcome.ok) {
            val errorMsg = execOutcome.errorMessage ?: "exec_dex failed"
            if (errorMsg.contains("Unsupported action: exec_dex")) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec failed. Reason: target app embeds an older Jugg runtime " +
                        "(${execOutcome.serverVersion ?: "unknown"}) without exec_dex support. " +
                        "Run `gradle-build` or `clean-reinstall` to update the embedded jugg-runtime.jar.",
                    data = mapOf(
                        "stage" to "execute",
                        "compileMs" to compileOutcome.compileMs,
                        "serverVersion" to (execOutcome.serverVersion ?: "unknown"),
                    ),
                    errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
                ).withTargetDevices(targetDevices)
            }
            val data = buildMap<String, Any> {
                put("stage", "execute")
                put("lang", language.wireValue)
                put("compileMs", compileOutcome.compileMs)
                put("execMs", execOutcome.execMs)
                put("thread", execOutcome.thread)
                put("allowWrite", execOutcome.allowWrite)
                put("processMutated", execOutcome.processMutated)
                if (execOutcome.timedOut) put("timedOut", true)
                if (execOutcome.mayStillBeRunning) put("mayStillBeRunning", true)
                execOutcome.errorType?.let { put("errorType", it) }
                execOutcome.stackTrace?.let { put("stackTrace", it) }
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec runtime failed: $errorMsg",
                data = data,
                errorCode = McpErrorCode.INTERNAL_ERROR,
            ).withTargetDevices(targetDevices)
        }

        val artifacts = mutableListOf<McpArtifact>()
        val resultJson = execOutcome.resultJson
        val resultBytes = resultJson?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0
        var artifactFile: File? = null
        val inlineValue: Any? = if (resultJson == null) {
            null
        } else if (resultBytes <= MAX_INLINE_BYTES) {
            parseJsonToKotlinValue(resultJson)
        } else {
            artifactFile = writeOverflowArtifact(runtime, resultJson)
            if (artifactFile == null) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec succeeded on device ($resultBytes bytes), but failed to write overflow artifact file.",
                    data = buildMap<String, Any> {
                        put("stage", "artifact")
                        put("lang", language.wireValue)
                        put("compileMs", compileOutcome.compileMs)
                        put("execMs", execOutcome.execMs)
                        put("thread", execOutcome.thread)
                        put("allowWrite", execOutcome.allowWrite)
                        put("processMutated", execOutcome.processMutated)
                        put("contentBytes", resultBytes)
                    },
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(targetDevices)
            }
            artifacts.add(McpArtifact(type = "json", path = artifactFile.absolutePath))
            null
        }

        val data = buildMap<String, Any?> {
            put("lang", language.wireValue)
            put("compileMs", compileOutcome.compileMs)
            put("execMs", execOutcome.execMs)
            put("thread", execOutcome.thread)
            put("allowWrite", execOutcome.allowWrite)
            put("processMutated", execOutcome.processMutated)
            put("resultType", execOutcome.resultType ?: "null")
            put("truncated", execOutcome.truncated)
            if (artifactFile != null) {
                put("file", artifactFile.absolutePath)
                put("contentBytes", resultBytes)
            } else {
                put("result", inlineValue)
            }
        }

        val summary = buildString {
            append("exec succeeded (compile=${compileOutcome.compileMs}ms, exec=${execOutcome.execMs}ms, ")
            append("type=${execOutcome.resultType ?: "null"}")
            if (execOutcome.processMutated) append(", processMutated=true")
            if (artifactFile != null) append(", result written to ${artifactFile.absolutePath}")
            append(").")
        }

        return McpToolResult(
            status = McpToolStatus.OK,
            message = summary,
            data = data,
            artifacts = artifacts,
        ).withTargetDevices(targetDevices)
    }

    private fun parseImports(raw: Any?): List<String>? {
        if (raw == null) return emptyList()
        if (raw !is List<*>) return null
        val list = mutableListOf<String>()
        for (item in raw) {
            if (item !is String) return null
            list.add(item)
        }
        return list
    }

    private fun parseJsonToKotlinValue(json: String): Any? {
        return runCatching {
            val element = JsonParser.parseString(json)
            gson.fromJson(element, Any::class.java)
        }.getOrDefault(json)
    }

    private fun writeOverflowArtifact(runtime: IMcpRuntime, resultJson: String): File? {
        return runCatching {
            val dir = File(JuggPathManager(File(runtime.projectDir)).mcpFetchDir, "exec")
            dir.mkdirs()
            val file = File(dir, "exec_${System.currentTimeMillis()}.json")
            file.writeText(resultJson, StandardCharsets.UTF_8)
            file
        }.getOrNull()
    }

    private fun resolvePackageName(runtime: IMcpRuntime): String? {
        return try {
            runtime.deployTargetManager.getPackageName().takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    internal fun withDispatchCaution(result: McpToolResult, caution: String): McpToolResult {
        val cleaned = result.message
            .replace(" and retry.", ".")
            .trimEnd()
        return result.copy(message = "$cleaned $caution")
    }

    companion object {
        private const val DEFAULT_DEPTH = 2
        private const val DEFAULT_TIMEOUT_MS = 5000
        private const val MAX_INLINE_BYTES = 16 * 1024
        private val gson = Gson()
        private val compilersByRuntime = Collections.synchronizedMap(WeakHashMap<IMcpRuntime, RuntimeProbeCompiler>())
    }
}
