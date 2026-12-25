package com.sickworm.intellij.jugg.ai.mcp.actions

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpArtifact
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaObject
import com.sickworm.intellij.jugg.ai.mcp.McpJsonSchemaProperty
import com.sickworm.intellij.jugg.ai.mcp.McpToolDefinition
import com.sickworm.intellij.jugg.ai.mcp.McpToolResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.probe.ProbeTargetParser
import com.sickworm.intellij.jugg.ai.mcp.probe.RuntimeProbeCompiler
import com.sickworm.intellij.jugg.ai.mcp.viewhierarchy.ViewHierarchyClient
import com.sickworm.intellij.jugg.compiler.ui.TargetDeviceInfo
import com.sickworm.intellij.jugg.deploy.JuggJvmtiAgentManager
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * ExecMcpToolAction implements MCP tool `exec`:
 * 1. Immediate execution (`code`)
 * 2. Breakpoint zero-compile snapshot (`at` [+ `vars`])
 * 3. Breakpoint custom code (`at` + `code`)
 * 4. Non-blocking probe management (`poll` / `list` / `clear`)
 */
class ExecMcpToolAction : McpToolAction {

    override val toolName: String = McpToolActionRegistry.ToolNames.EXEC

    // Do NOT declare schema `default = ...` on mode-specific properties because
    // McpRequestValidator.applyDefaults() populates them prior to execute(), which would
    // collide with cross-mode mutual-exclusion validation. Defaults are applied per mode in execute().
    override val definition: McpToolDefinition = McpToolDefinition(
        name = toolName,
        description = "Execute an isolated Kotlin/Java probe immediately inside the running Jugg-deployed " +
            "debuggable app, or install/poll/list/clear non-blocking on-demand JVMTI SetBreakpoint probes " +
            "at `Class#method[(desc)]` or `File.kt:line` (ARM devices only). " +
            "Modes (mutually exclusive): immediate (`code`), breakpoint snapshot (`at` [+ `vars`]), " +
            "breakpoint custom code (`at` + `code`), `poll` (`probeId`), `list` (`true`), `clear` (`probeId` or `'all'`). " +
            "ProbeContext (`ctx`) provides `ctx.app`, `ctx.topActivity`, `ctx.viewModels()`, `ctx.rootViews()`, " +
            "`ctx.field`, `ctx.setField` (requires allowWrite=true), `ctx.call`, and in breakpoint mode " +
            "`ctx.self`, `ctx.locals`, `ctx.local(name)`, `ctx.hitLocation`. " +
            "Never auto-retries mutating executions after sending to the device.",
        inputSchema = McpJsonSchemaObject(
            properties = mapOf(
                "projectDir" to McpToolSchemas.projectDirProperty,
                "serial" to McpToolSchemas.serialProperty,
                "code" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Kotlin or Java snippet body to run with `ctx: ProbeContext`. " +
                        "Used alone for immediate execution, or combined with `at` for breakpoint custom code.",
                ),
                "lang" to McpJsonSchemaProperty(
                    type = "string",
                    `enum` = listOf("kotlin", "java"),
                    description = "Snippet language (with `code`). Default: kotlin.",
                ),
                "imports" to McpJsonSchemaProperty(
                    type = "array",
                    description = "Optional extra import declarations (with `code`, e.g. 'android.view.ViewGroup').",
                    items = McpJsonSchemaProperty(type = "string"),
                ),
                "thread" to McpJsonSchemaProperty(
                    type = "string",
                    `enum` = listOf("main", "background"),
                    description = "Execution thread for immediate `code` mode only. Forbidden with `at`. Default: main.",
                ),
                "allowWrite" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "Explicit opt-in for mutating runtime state (enables ctx.setField and marks processMutated=true; requires `code`). Default: false.",
                ),
                "depth" to McpJsonSchemaProperty(
                    type = "integer",
                    minimum = 1.0,
                    maximum = 5.0,
                    description = "Max object serialization depth (1..5). Default: 2.",
                ),
                "timeoutMs" to McpJsonSchemaProperty(
                    type = "integer",
                    minimum = 100.0,
                    maximum = 10000.0,
                    description = "App-side execution timeout in milliseconds for immediate mode only (100..10000). Default: 5000.",
                ),
                "at" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Install a JVMTI breakpoint probe at `Class#method`, `Class#method(desc)`, " +
                        "`File.kt:line`, or `pkg/File.kt:line`. Without `code`, captures `this` + locals snapshot.",
                ),
                "vars" to McpJsonSchemaProperty(
                    type = "array",
                    description = "Optional local variable/parameter names to capture in breakpoint snapshot mode (only with `at` without `code`).",
                    items = McpJsonSchemaProperty(type = "string"),
                ),
                "maxHits" to McpJsonSchemaProperty(
                    type = "integer",
                    minimum = 1.0,
                    maximum = 200.0,
                    description = "Max hits to capture before auto-disabling the breakpoint probe (with `at`, 1..200). Default: 20.",
                ),
                "poll" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Idempotently poll captured hits for a registered probeId (keeps hits until `clear`).",
                ),
                "list" to McpJsonSchemaProperty(
                    type = "boolean",
                    description = "Set true to list all registered breakpoint probes.",
                ),
                "clear" to McpJsonSchemaProperty(
                    type = "string",
                    description = "Clear a specific probeId or 'all' to remove breakpoints and free resources.",
                ),
            ),
            required = listOf("projectDir"),
            additionalProperties = false,
        ),
        outputSchema = McpToolSchemas.baseOutputSchema,
    )

    override fun execute(arguments: Map<String, Any?>, runtime: IMcpRuntime): McpToolResult {
        val rawAt = arguments["at"]
        val rawPoll = arguments["poll"]
        val rawList = arguments["list"]
        val rawClear = arguments["clear"]
        val rawCode = arguments["code"]

        if (rawAt != null && (rawAt !is String || rawAt.isBlank())) {
            return invalidParams("'at' must be a non-blank string.")
        }
        if (rawPoll != null && (rawPoll !is String || rawPoll.isBlank())) {
            return invalidParams("'poll' must be a non-blank probeId string.")
        }
        if (rawList != null && rawList !is Boolean) {
            return invalidParams("'list' must be a boolean.")
        }
        if (rawClear != null && (rawClear !is String || rawClear.isBlank())) {
            return invalidParams("'clear' must be a non-blank probeId or 'all'.")
        }
        if (rawCode != null && (rawCode !is String || rawCode.isBlank())) {
            return invalidParams("'code' must be a non-blank string.")
        }

        val hasAt = rawAt is String
        val hasPoll = rawPoll is String
        val hasList = rawList == true
        val hasClear = rawClear is String
        val hasCode = rawCode is String
        val hasVars = arguments["vars"] != null
        val hasThread = arguments["thread"] != null
        val hasTimeoutMs = arguments["timeoutMs"] != null
        val hasMaxHits = arguments["maxHits"] != null
        val hasLang = arguments["lang"] != null
        val hasImports = arguments["imports"] != null
        val hasDepth = arguments["depth"] != null
        val rawAllowWrite = arguments["allowWrite"]
        if (rawAllowWrite != null && rawAllowWrite !is Boolean) {
            return invalidParams("'allowWrite' must be a boolean.")
        }
        val hasAllowWrite = rawAllowWrite != null
        val allowWrite = (rawAllowWrite as? Boolean) ?: false

        val managementModeCount = listOf(hasAt, hasPoll, hasList, hasClear).count { it }
        if (managementModeCount > 1) {
            return invalidParams("'at', 'poll', 'list', and 'clear' are mutually exclusive.")
        }

        if (hasPoll || hasList || hasClear) {
            if (hasCode || hasVars || hasThread || hasTimeoutMs || hasMaxHits || hasLang || hasImports || hasAllowWrite || hasDepth) {
                return invalidParams(
                    "'poll', 'list', and 'clear' cannot be combined with 'code', 'vars', 'thread', " +
                        "'timeoutMs', 'maxHits', 'lang', 'imports', 'allowWrite', or 'depth'."
                )
            }
            return when {
                hasPoll -> executeProbePoll((rawPoll as String).trim(), arguments, runtime)
                hasList -> executeProbeList(arguments, runtime)
                else -> executeProbeClear((rawClear as String).trim(), arguments, runtime)
            }
        }

        if (hasAt) {
            if (hasThread) {
                return invalidParams("'thread' cannot be used with 'at'; breakpoint probes run on the triggering thread.")
            }
            if (hasTimeoutMs) {
                return invalidParams("'timeoutMs' cannot be used with 'at'.")
            }
            if (hasVars && hasCode) {
                return invalidParams("'vars' cannot be combined with 'code' in breakpoint mode.")
            }
            if (!hasCode && (hasLang || hasImports || hasAllowWrite)) {
                return invalidParams("'lang', 'imports', and 'allowWrite' require 'code'.")
            }
            return executeProbeInstall(
                at = (rawAt as String).trim(),
                code = rawCode as? String,
                allowWrite = allowWrite,
                arguments = arguments,
                runtime = runtime,
            )
        }

        if (!hasCode) {
            return invalidParams(
                "One of 'code' (immediate), 'at' (breakpoint probe), 'poll', 'list', or 'clear' is required."
            )
        }
        if (hasVars) {
            return invalidParams("'vars' can only be used with 'at' (breakpoint snapshot mode).")
        }
        if (hasMaxHits) {
            return invalidParams("'maxHits' can only be used with 'at'.")
        }
        return executeImmediate(
            code = rawCode as String,
            allowWrite = allowWrite,
            arguments = arguments,
            runtime = runtime,
        )
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun executeImmediate(
        code: String,
        allowWrite: Boolean,
        arguments: Map<String, Any?>,
        runtime: IMcpRuntime,
    ): McpToolResult {
        val logger = runtime.logger.getInstance("ExecMcpToolAction")

        val language = RuntimeProbeCompiler.Language.parse(arguments["lang"] as? String)
            ?: return invalidParams("'lang' must be 'kotlin' or 'java'.")

        val imports = parseStringList(arguments["imports"])
            ?: return invalidParams("'imports' must be an array of strings.")

        val thread = (arguments["thread"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "main"
        if (thread != "main" && thread != "background") {
            return invalidParams("'thread' must be 'main' or 'background'.")
        }

        val depth = parseBoundedInt(arguments["depth"], DEFAULT_DEPTH, 1, 5)
            ?: return invalidParams("'depth' must be an integer.")
        val timeoutMs = parseBoundedInt(arguments["timeoutMs"], DEFAULT_TIMEOUT_MS, 100, 10_000)
            ?: return invalidParams("'timeoutMs' must be an integer.")

        val compileContext = runtime.compileContext
            ?: return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec failed. Reason: project compile context is unavailable. " +
                    "Run a full build (`gradle-build`) or sync first.",
                errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
            )

        val targetContext = resolveDeviceAndReadyApp(arguments, runtime, logger)
        if (targetContext is TargetResolution.Failure) {
            return targetContext.result
        }
        val target = targetContext as TargetResolution.Ready

        val compileOutcome = compileSnippet(runtime, compileContext, code, language, imports)
        if (!compileOutcome.ok || compileOutcome.dexBytes == null || compileOutcome.className == null) {
            return compileFailureResult(language, compileOutcome).withTargetDevices(target.targetDevices)
        }

        // Never auto-retry after sending DEX to the app process to avoid re-executing side effects.
        val client = ViewHierarchyClient(target.selected.adb, target.packageName)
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
                adb = target.selected.adb,
                packageName = target.packageName,
                fallbackMessage = "ViewHierarchy server is unavailable or timed out during exec_dex",
                data = mapOf(
                    "stage" to "execute",
                    "compileMs" to compileOutcome.compileMs,
                    "allowWrite" to allowWrite,
                ),
            ),
            caution = "Probe execution may already have started on device; avoid blindly retrying mutating code.",
        ).withTargetDevices(target.targetDevices)

        if (!execOutcome.ok) {
            val errorMsg = execOutcome.errorMessage ?: "exec_dex failed"
            if (errorMsg.contains("Unsupported action: exec_dex")) {
                return unsupportedRuntimeResult(
                    actionName = "exec_dex",
                    serverVersion = execOutcome.serverVersion,
                    extraData = mapOf("stage" to "execute", "compileMs" to compileOutcome.compileMs),
                ).withTargetDevices(target.targetDevices)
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
            ).withTargetDevices(target.targetDevices)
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
            artifactFile = writeOverflowArtifact(runtime, "exec_${System.currentTimeMillis()}.json", resultJson)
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
                ).withTargetDevices(target.targetDevices)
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
        ).withTargetDevices(target.targetDevices)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun executeProbeInstall(
        at: String,
        code: String?,
        allowWrite: Boolean,
        arguments: Map<String, Any?>,
        runtime: IMcpRuntime,
    ): McpToolResult {
        val logger = runtime.logger.getInstance("ExecMcpToolAction")

        val parsedTarget = when (val parsed = ProbeTargetParser.parse(at)) {
            is ProbeTargetParser.ParseResult.Success -> parsed.target
            is ProbeTargetParser.ParseResult.Error -> return invalidParams(parsed.message)
        }

        val vars = parseStringList(arguments["vars"], allowBlankItems = false)
            ?: return invalidParams("'vars' must be an array of non-blank strings.")
        if (arguments["vars"] != null && vars.isEmpty()) {
            return invalidParams("'vars' must contain at least one variable name when provided.")
        }

        val maxHits = parseBoundedInt(arguments["maxHits"], DEFAULT_MAX_HITS, 1, MAX_HITS_LIMIT)
            ?: return invalidParams("'maxHits' must be an integer.")

        val depth = parseBoundedInt(arguments["depth"], DEFAULT_DEPTH, 1, 5)
            ?: return invalidParams("'depth' must be an integer.")

        var language: RuntimeProbeCompiler.Language? = null
        var imports: List<String> = emptyList()
        val compileContext = runtime.compileContext
        if (code != null) {
            language = RuntimeProbeCompiler.Language.parse(arguments["lang"] as? String)
                ?: return invalidParams("'lang' must be 'kotlin' or 'java'.")
            imports = parseStringList(arguments["imports"])
                ?: return invalidParams("'imports' must be an array of strings.")
            if (compileContext == null) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec failed. Reason: project compile context is unavailable. " +
                        "Run a full build (`gradle-build`) or sync first.",
                    errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
                )
            }
        }

        val targetContext = resolveDeviceAndReadyApp(arguments, runtime, logger)
        if (targetContext is TargetResolution.Failure) {
            return targetContext.result
        }
        val target = targetContext as TargetResolution.Ready

        // Compile Mode 3 snippet first before touching device JVMTI state.
        var compileOutcome: RuntimeProbeCompiler.CompileProbeResult? = null
        if (code != null) {
            val outcome = compileSnippet(runtime, compileContext!!, code, language!!, imports)
            if (!outcome.ok || outcome.dexBytes == null || outcome.className == null) {
                return compileFailureResult(language, outcome).withTargetDevices(target.targetDevices)
            }
            compileOutcome = outcome
        }

        val client = ViewHierarchyClient(target.selected.adb, target.packageName)
        var status = client.probeStatus()
            ?: return ViewHierarchyFailureDiagnoser.unavailableResult(
                toolName = toolName,
                adb = target.selected.adb,
                packageName = target.packageName,
                fallbackMessage = "ViewHierarchy server is unavailable during probe_status",
                data = mapOf("stage" to "probe_status"),
            ).withTargetDevices(target.targetDevices)

        if (!status.ok) {
            val errMsg = status.errorMessage ?: "probe_status failed"
            if (errMsg.contains("Unsupported action: probe_status")) {
                return unsupportedRuntimeResult(
                    actionName = "probe_status",
                    serverVersion = status.serverVersion,
                    extraData = mapOf("stage" to "probe_status"),
                ).withTargetDevices(target.targetDevices)
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe_status failed: $errMsg",
                data = mapOf("stage" to "probe_status"),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            ).withTargetDevices(target.targetDevices)
        }

        if (!isSupportedArmAbi(status.abi)) {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec breakpoint probe is not supported on ABI '${status.abi}'. " +
                    "Only ARM targets (arm64-v8a / armeabi-v7a) are supported.",
                data = mapOf("stage" to "probe_status", "abi" to status.abi),
                errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
            ).withTargetDevices(target.targetDevices)
        }

        val packageMismatch = validateReportedPackage(target.packageName, status.packageName, status.pid)
        if (packageMismatch != null) {
            return packageMismatch.withTargetDevices(target.targetDevices)
        }

        val pinnedPid = status.pid
        if (pinnedPid <= 0) {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe attach failed: probe_status returned invalid PID ($pinnedPid) for ${target.packageName}.",
                data = mapOf("stage" to "probe_status", "pid" to pinnedPid),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            ).withTargetDevices(target.targetDevices)
        }

        if (!status.jvmtiReady) {
            val appArch = if (status.abi.equals("armeabi-v7a", ignoreCase = true)) {
                "ARCH_32_BIT"
            } else {
                "ARCH_64_BIT"
            }
            val agentManager = JuggJvmtiAgentManager(target.selected.adb, runtime.logger)
            val agentPath = agentManager.prepareProbeAgent(target.packageName, appArch = appArch)
                ?: return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe attach failed: unable to prepare JVMTI probe agent inside app sandbox.",
                    data = mapOf("stage" to "attach", "pid" to pinnedPid, "abi" to status.abi),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(target.targetDevices)

            if (!agentManager.attachProbeAgent(pinnedPid, agentPath)) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe attach failed: `am attach-agent` failed for pid=$pinnedPid.",
                    data = mapOf("stage" to "attach", "pid" to pinnedPid, "abi" to status.abi),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(target.targetDevices)
            }

            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ATTACH_READY_TIMEOUT_MS)
            var ready = false
            while (true) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).toInt()
                if (remainingMs <= 0) {
                    break
                }
                val polled = client.probeStatus(pinnedPid = pinnedPid, requestTimeoutMs = remainingMs)
                if (System.nanoTime() > deadlineNanos) {
                    break
                }
                if (polled != null && polled.ok && polled.jvmtiReady) {
                    if (polled.pid != pinnedPid) {
                        return McpToolResult(
                            status = McpToolStatus.ERROR,
                            message = "exec probe attach failed: readiness probe_status returned unexpected PID " +
                                "${polled.pid} (expected $pinnedPid).",
                            data = mapOf(
                                "stage" to "attach",
                                "expectedPid" to pinnedPid,
                                "actualPid" to polled.pid,
                            ),
                            errorCode = McpErrorCode.INTERNAL_ERROR,
                        ).withTargetDevices(target.targetDevices)
                    }
                    val readinessPackageError = validateReportedPackage(
                        target.packageName,
                        polled.packageName,
                        polled.pid,
                    )
                    if (readinessPackageError != null) {
                        return readinessPackageError.withTargetDevices(target.targetDevices)
                    }
                    status = polled
                    ready = true
                    break
                }
                val afterPollRemainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (afterPollRemainingMs <= 0) {
                    break
                }
                val sleepMs = minOf(ATTACH_READY_POLL_MS, afterPollRemainingMs)
                if (sleepMs > 0) {
                    Thread.sleep(sleepMs)
                }
            }
            if (!ready) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe attach timed out: JVMTI probe agent did not become ready within " +
                        "${ATTACH_READY_TIMEOUT_MS}ms (pid=$pinnedPid).",
                    data = mapOf("stage" to "attach", "pid" to pinnedPid, "abi" to status.abi),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(target.targetDevices)
            }
        }

        val installParams = linkedMapOf<String, Any?>(
            "at" to at,
            "mode" to if (code != null) "code" else "snapshot",
            "maxHits" to maxHits,
            "maxDepth" to depth,
        )
        when (parsedTarget) {
            is ProbeTargetParser.ProbeTarget.MethodTarget -> {
                installParams["targetType"] = "method"
                installParams["classSignature"] = parsedTarget.classSignature
                installParams["methodName"] = parsedTarget.methodName
                parsedTarget.methodDescriptor?.let { installParams["methodDesc"] = it }
            }
            is ProbeTargetParser.ProbeTarget.LineTarget -> {
                installParams["targetType"] = "line"
                installParams["sourceFile"] = parsedTarget.sourceFile
                parsedTarget.packagePrefix?.let { installParams["packagePrefix"] = it }
                installParams["lineNumber"] = parsedTarget.lineNumber
            }
        }
        if (code != null) {
            installParams["dexBase64"] = Base64.getEncoder().encodeToString(compileOutcome!!.dexBytes)
            installParams["className"] = compileOutcome.className
            installParams["allowWrite"] = allowWrite
        } else if (vars.isNotEmpty()) {
            installParams["vars"] = vars
        }

        val installResult = client.probeInstall(installParams, pinnedPid = pinnedPid)
            ?: return withDispatchCaution(
                ViewHierarchyFailureDiagnoser.unavailableResult(
                    toolName = toolName,
                    adb = target.selected.adb,
                    packageName = target.packageName,
                    fallbackMessage = "ViewHierarchy server (pid=$pinnedPid) did not return a probe_install response",
                    data = mapOf("stage" to "install", "at" to at, "pid" to pinnedPid, "maybeInstalled" to true),
                ),
                caution = "Probe for '$at' may already be installed in pid=$pinnedPid; " +
                    "run `exec --list` (and check the returned pid) to verify before retrying.",
            ).withTargetDevices(target.targetDevices)

        if (!installResult.ok) {
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe install failed: ${installResult.errorMessage ?: "probe_install failed"}",
                data = mapOf("stage" to "install", "at" to at, "pid" to pinnedPid),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            ).withTargetDevices(target.targetDevices)
        }

        val data = buildMap<String, Any?> {
            put("probeId", installResult.probeId)
            put("pid", pinnedPid)
            put("status", installResult.status ?: "active")
            put("at", installResult.at ?: at)
            put("mode", installResult.mode ?: if (code != null) "code" else "snapshot")
            put("resolvedLocations", installResult.resolvedLocations)
            put("hitCount", installResult.hitCount)
            put("maxHits", installResult.maxHits)
            put("createdAtMs", installResult.createdAtMs)
            put("processMutated", installResult.processMutated)
            if (compileOutcome != null) {
                put("lang", language!!.wireValue)
                put("compileMs", compileOutcome.compileMs)
                put("allowWrite", allowWrite)
            }
        }

        val summary = buildString {
            append("Breakpoint probe ${installResult.probeId} installed (status=${installResult.status}")
            append(", mode=${installResult.mode}, locations=${installResult.resolvedLocations.size}")
            append(", maxHits=${installResult.maxHits}).")
        }
        return McpToolResult(
            status = McpToolStatus.OK,
            message = summary,
            data = data,
        ).withTargetDevices(target.targetDevices)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun executeProbePoll(
        probeId: String,
        arguments: Map<String, Any?>,
        runtime: IMcpRuntime,
    ): McpToolResult {
        val logger = runtime.logger.getInstance("ExecMcpToolAction")
        val targetContext = resolveDeviceAndReadyApp(arguments, runtime, logger)
        if (targetContext is TargetResolution.Failure) {
            return targetContext.result
        }
        val target = targetContext as TargetResolution.Ready

        val pinnedPid = extractPinnedPidFromProbeId(probeId)
        val client = ViewHierarchyClient(target.selected.adb, target.packageName)
        val pollResult = client.probePoll(probeId, pinnedPid = pinnedPid)
            ?: return if (pinnedPid != null) {
                McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe poll failed: owning process pid=$pinnedPid for probeId '$probeId' " +
                        "is no longer reachable (app may have restarted).",
                    data = mapOf("stage" to "poll", "probeId" to probeId, "pid" to pinnedPid),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(target.targetDevices)
            } else {
                ViewHierarchyFailureDiagnoser.unavailableResult(
                    toolName = toolName,
                    adb = target.selected.adb,
                    packageName = target.packageName,
                    fallbackMessage = "ViewHierarchy server is unavailable during probe_poll",
                    data = mapOf("stage" to "poll", "probeId" to probeId),
                ).withTargetDevices(target.targetDevices)
            }

        if (!pollResult.ok) {
            val errMsg = pollResult.errorMessage ?: "probe_poll failed"
            if (errMsg.contains("Unsupported action: probe_poll")) {
                return unsupportedRuntimeResult("probe_poll", pollResult.serverVersion)
                    .withTargetDevices(target.targetDevices)
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe poll failed: $errMsg",
                data = mapOf("stage" to "poll", "probeId" to probeId),
                errorCode = if (errMsg.startsWith("Unknown probeId:")) {
                    McpErrorCode.INVALID_PARAMS
                } else {
                    McpErrorCode.INTERNAL_ERROR
                },
            ).withTargetDevices(target.targetDevices)
        }

        val artifacts = mutableListOf<McpArtifact>()
        val hitsJson = pollResult.hitsJson ?: "[]"
        val hitsBytes = hitsJson.toByteArray(StandardCharsets.UTF_8).size
        var artifactFile: File? = null
        val inlineHits: Any? = if (hitsBytes <= MAX_INLINE_BYTES) {
            parseJsonToKotlinValue(hitsJson)
        } else {
            val safeId = probeId.replace(Regex("[^A-Za-z0-9_-]"), "_")
            artifactFile = writeOverflowArtifact(runtime, "probe_${safeId}_${System.currentTimeMillis()}.json", hitsJson)
            if (artifactFile == null) {
                return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe poll succeeded ($hitsBytes bytes), but failed to write overflow artifact file.",
                    data = mapOf("stage" to "artifact", "probeId" to probeId, "contentBytes" to hitsBytes),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(target.targetDevices)
            }
            artifacts.add(McpArtifact(type = "json", path = artifactFile.absolutePath))
            null
        }

        val data = buildMap<String, Any?> {
            put("probeId", pollResult.probeId ?: probeId)
            put("status", pollResult.status ?: "unknown")
            put("at", pollResult.at ?: "")
            put("mode", pollResult.mode ?: "snapshot")
            put("resolvedLocations", pollResult.resolvedLocations)
            put("hitCount", pollResult.hitCount)
            put("maxHits", pollResult.maxHits)
            put("createdAtMs", pollResult.createdAtMs)
            put("lastHitAtMs", pollResult.lastHitAtMs)
            put("processMutated", pollResult.processMutated)
            pollResult.error?.let { put("error", it) }
            if (pollResult.memoryBudgetExceeded) {
                put("memoryBudgetExceeded", true)
            }
            if (artifactFile != null) {
                put("file", artifactFile.absolutePath)
                put("contentBytes", hitsBytes)
            } else {
                put("hits", inlineHits)
            }
        }

        val summary = buildString {
            append("Probe ${pollResult.probeId ?: probeId}: status=${pollResult.status}, ")
            append("hits=${pollResult.hitCount}/${pollResult.maxHits}")
            pollResult.error?.let { append(", error=$it") }
            if (artifactFile != null) append(", hits written to ${artifactFile.absolutePath}")
            append(".")
        }
        return McpToolResult(
            status = McpToolStatus.OK,
            message = summary,
            data = data,
            artifacts = artifacts,
        ).withTargetDevices(target.targetDevices)
    }

    private fun executeProbeList(
        arguments: Map<String, Any?>,
        runtime: IMcpRuntime,
    ): McpToolResult {
        val logger = runtime.logger.getInstance("ExecMcpToolAction")
        val targetContext = resolveDeviceAndReadyApp(arguments, runtime, logger)
        if (targetContext is TargetResolution.Failure) {
            return targetContext.result
        }
        val target = targetContext as TargetResolution.Ready

        val client = ViewHierarchyClient(target.selected.adb, target.packageName)
        val listResult = client.probeList()
            ?: return ViewHierarchyFailureDiagnoser.unavailableResult(
                toolName = toolName,
                adb = target.selected.adb,
                packageName = target.packageName,
                fallbackMessage = "ViewHierarchy server is unavailable during probe_list",
                data = mapOf("stage" to "list"),
            ).withTargetDevices(target.targetDevices)

        if (!listResult.ok) {
            val errMsg = listResult.errorMessage ?: "probe_list failed"
            if (errMsg.contains("Unsupported action: probe_list")) {
                return unsupportedRuntimeResult("probe_list", listResult.serverVersion)
                    .withTargetDevices(target.targetDevices)
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe list failed: $errMsg",
                data = mapOf("stage" to "list"),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            ).withTargetDevices(target.targetDevices)
        }

        val probesList = parseJsonToKotlinValue(listResult.probesJson ?: "[]") as? List<*> ?: emptyList<Any>()
        val pidSuffix = if (listResult.pid > 0) " in pid=${listResult.pid}" else ""
        val data = linkedMapOf<String, Any>(
            "jvmtiReady" to listResult.jvmtiReady,
            "scope" to "process",
            "probes" to probesList,
            "processMutated" to listResult.processMutated,
        )
        if (listResult.pid > 0) {
            data["pid"] = listResult.pid
        }
        return McpToolResult(
            status = McpToolStatus.OK,
            message = "Listed ${probesList.size} breakpoint probe(s)$pidSuffix (jvmtiReady=${listResult.jvmtiReady}).",
            data = data,
        ).withTargetDevices(target.targetDevices)
    }

    private fun executeProbeClear(
        clearTarget: String,
        arguments: Map<String, Any?>,
        runtime: IMcpRuntime,
    ): McpToolResult {
        val logger = runtime.logger.getInstance("ExecMcpToolAction")
        val targetContext = resolveDeviceAndReadyApp(arguments, runtime, logger)
        if (targetContext is TargetResolution.Failure) {
            return targetContext.result
        }
        val target = targetContext as TargetResolution.Ready

        val pinnedPid = if (clearTarget == "all") null else extractPinnedPidFromProbeId(clearTarget)
        val client = ViewHierarchyClient(target.selected.adb, target.packageName)
        val clearResult = client.probeClear(clearTarget, pinnedPid = pinnedPid)
            ?: return if (pinnedPid != null) {
                McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe clear failed: owning process pid=$pinnedPid for probeId '$clearTarget' " +
                        "is no longer reachable (app may have restarted).",
                    data = mapOf("stage" to "clear", "probeId" to clearTarget, "pid" to pinnedPid),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                ).withTargetDevices(target.targetDevices)
            } else {
                ViewHierarchyFailureDiagnoser.unavailableResult(
                    toolName = toolName,
                    adb = target.selected.adb,
                    packageName = target.packageName,
                    fallbackMessage = "ViewHierarchy server is unavailable during probe_clear",
                    data = mapOf("stage" to "clear", "probeId" to clearTarget),
                ).withTargetDevices(target.targetDevices)
            }

        if (!clearResult.ok) {
            val errMsg = clearResult.errorMessage ?: "probe_clear failed"
            if (errMsg.contains("Unsupported action: probe_clear")) {
                return unsupportedRuntimeResult("probe_clear", clearResult.serverVersion)
                    .withTargetDevices(target.targetDevices)
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe clear failed: $errMsg",
                data = mapOf("stage" to "clear", "probeId" to clearTarget),
                errorCode = if (errMsg.startsWith("Unknown probeId:")) {
                    McpErrorCode.INVALID_PARAMS
                } else {
                    McpErrorCode.INTERNAL_ERROR
                },
            ).withTargetDevices(target.targetDevices)
        }

        val pidSuffix = if (clearResult.pid > 0) " in pid=${clearResult.pid}" else ""
        val data = linkedMapOf<String, Any>(
            "probeId" to (clearResult.probeId ?: clearTarget),
            "scope" to "process",
            "cleared" to clearResult.cleared,
            "remainingProbes" to clearResult.remainingProbes,
        )
        if (clearResult.pid > 0) {
            data["pid"] = clearResult.pid
        }
        return McpToolResult(
            status = McpToolStatus.OK,
            message = "Cleared ${clearResult.cleared} probe(s)$pidSuffix (target=${clearResult.probeId}, " +
                "remaining=${clearResult.remainingProbes}).",
            data = data,
        ).withTargetDevices(target.targetDevices)
    }

    private sealed class TargetResolution {
        data class Ready(
            val selected: McpSingleDeviceResult.Selected,
            val targetDevices: List<TargetDeviceInfo>,
            val packageName: String,
        ) : TargetResolution()

        data class Failure(val result: McpToolResult) : TargetResolution()
    }

    private fun resolveDeviceAndReadyApp(
        arguments: Map<String, Any?>,
        runtime: IMcpRuntime,
        logger: com.intellij.openapi.diagnostic.Logger,
    ): TargetResolution {
        val targetDeviceSerial = arguments.deviceSerial()
        val selected = when (val result = resolveMcpSingleDevice(runtime, toolName, targetDeviceSerial)) {
            is McpSingleDeviceResult.Selected -> result
            is McpSingleDeviceResult.Failure -> {
                logger.warn("exec failed: device selection failed")
                return TargetResolution.Failure(result.result)
            }
        }
        val targetDevices = selected.targetDevices()

        val packageName = resolvePackageName(runtime)
            ?: return TargetResolution.Failure(
                McpToolResult.internalErrorResult(
                    toolName,
                    "failed to resolve package name for ViewHierarchy server",
                ).withTargetDevices(targetDevices)
            )

        val preWaitResult = McpAppReadyGuard.waitBeforeRuntimeObserve(runtime, toolName, targetDeviceSerial)
        if (!preWaitResult.isReady) {
            logger.warn("exec failed: app not ready")
            return TargetResolution.Failure(
                (preWaitResult.errorResult
                    ?: McpToolResult.internalErrorResult(toolName, "app is not ready"))
                    .withTargetDevices(targetDevices)
            )
        }
        return TargetResolution.Ready(selected, targetDevices, packageName)
    }

    private fun compileSnippet(
        runtime: IMcpRuntime,
        compileContext: com.sickworm.intellij.jugg.compiler.ICompileContext,
        code: String,
        language: RuntimeProbeCompiler.Language,
        imports: List<String>,
    ): RuntimeProbeCompiler.CompileProbeResult {
        val compiler = synchronized(compilersByRuntime) {
            compilersByRuntime.getOrPut(runtime) { RuntimeProbeCompiler(runtime.logger) }
        }
        return synchronized(compiler) {
            compiler.compile(compileContext, code, language, imports)
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun compileFailureResult(
        language: RuntimeProbeCompiler.Language,
        compileOutcome: RuntimeProbeCompiler.CompileProbeResult,
    ): McpToolResult {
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
        )
    }

    private fun unsupportedRuntimeResult(
        actionName: String,
        serverVersion: String?,
        extraData: Map<String, Any> = emptyMap(),
    ): McpToolResult {
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "exec failed. Reason: target app embeds an older Jugg runtime " +
                "(${serverVersion ?: "unknown"}) without $actionName support. " +
                "Run `gradle-build` or `clean-reinstall` to update the embedded jugg-runtime.jar.",
            data = extraData + mapOf("serverVersion" to (serverVersion ?: "unknown")),
            errorCode = McpErrorCode.FEATURE_NOT_SUPPORTED,
        )
    }

    private fun invalidParams(reason: String): McpToolResult {
        return McpToolResult(
            status = McpToolStatus.ERROR,
            message = "exec failed. Reason: $reason",
            errorCode = McpErrorCode.INVALID_PARAMS,
        )
    }

    private fun parseStringList(
        raw: Any?,
        allowBlankItems: Boolean = true,
    ): List<String>? {
        if (raw == null) return emptyList()
        if (raw !is List<*>) return null
        val list = mutableListOf<String>()
        for (item in raw) {
            if (item !is String) return null
            val value = item.trim()
            if (!allowBlankItems && value.isEmpty()) return null
            if (value.isNotEmpty()) {
                list.add(value)
            }
        }
        return list
    }

    private fun parseBoundedInt(raw: Any?, defaultValue: Int, min: Int, max: Int): Int? {
        if (raw == null) return defaultValue
        if (raw !is Number) return null
        val longVal = when (raw) {
            is Byte, is Short, is Int, is Long -> raw.toLong()
            is Double -> {
                if (!raw.isFinite() || raw % 1.0 != 0.0) return null
                if (raw < Int.MIN_VALUE.toDouble() || raw > Int.MAX_VALUE.toDouble()) return null
                raw.toLong()
            }
            is Float -> {
                if (!raw.isFinite() || raw % 1.0f != 0.0f) return null
                if (raw < Int.MIN_VALUE.toFloat() || raw > Int.MAX_VALUE.toFloat()) return null
                raw.toLong()
            }
            else -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d % 1.0 != 0.0) return null
                if (d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble()) return null
                d.toLong()
            }
        }
        if (longVal < Int.MIN_VALUE || longVal > Int.MAX_VALUE) return null
        return longVal.toInt().coerceIn(min, max)
    }

    private fun writeOverflowArtifact(runtime: IMcpRuntime, fileName: String, contentJson: String): File? {
        return runCatching {
            val dir = File(JuggPathManager(File(runtime.projectDir)).mcpFetchDir, "exec")
            dir.mkdirs()
            val file = File(dir, fileName)
            file.writeText(contentJson, StandardCharsets.UTF_8)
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
        private const val DEFAULT_MAX_HITS = 20
        private const val MAX_HITS_LIMIT = 200
        private const val MAX_INLINE_BYTES = 16 * 1024
        private const val ATTACH_READY_TIMEOUT_MS = 2_000L
        private const val ATTACH_READY_POLL_MS = 100L
        private val SCOPED_PROBE_ID_REGEX = Regex("""^p_(\d+)_[0-9a-fA-F]+_\d+$""")
        private val compilersByRuntime = Collections.synchronizedMap(WeakHashMap<IMcpRuntime, RuntimeProbeCompiler>())

        internal fun isSupportedArmAbi(abi: String): Boolean {
            val normalized = abi.trim().lowercase()
            return normalized == "arm64-v8a" || normalized == "armeabi-v7a"
        }

        internal fun validateReportedPackage(
            expectedPackage: String,
            reportedPackage: String?,
            pid: Int,
        ): McpToolResult? {
            val actual = reportedPackage?.trim()?.takeIf { it.isNotEmpty() }
                ?: return McpToolResult(
                    status = McpToolStatus.ERROR,
                    message = "exec probe_status did not report packageName (expected '$expectedPackage', pid=$pid).",
                    data = mapOf(
                        "stage" to "probe_status",
                        "expectedPackage" to expectedPackage,
                        "pid" to pid,
                    ),
                    errorCode = McpErrorCode.INTERNAL_ERROR,
                )
            if (actual == expectedPackage) {
                return null
            }
            return McpToolResult(
                status = McpToolStatus.ERROR,
                message = "exec probe_status package mismatch: expected '$expectedPackage', " +
                    "got '$actual' (pid=$pid).",
                data = mapOf(
                    "stage" to "probe_status",
                    "expectedPackage" to expectedPackage,
                    "actualPackage" to actual,
                    "pid" to pid,
                ),
                errorCode = McpErrorCode.INTERNAL_ERROR,
            )
        }

        internal fun extractPinnedPidFromProbeId(probeId: String): Int? {
            val match = SCOPED_PROBE_ID_REGEX.matchEntire(probeId.trim()) ?: return null
            return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
        }

        internal fun parseJsonToKotlinValue(json: String): Any? {
            return runCatching {
                jsonElementToKotlinValue(JsonParser.parseString(json))
            }.getOrDefault(json)
        }

        internal fun jsonElementToKotlinValue(element: JsonElement): Any? {
            return when {
                element.isJsonNull -> null
                element.isJsonPrimitive -> {
                    val prim = element.asJsonPrimitive
                    when {
                        prim.isBoolean -> prim.asBoolean
                        prim.isString -> prim.asString
                        prim.isNumber -> {
                            val raw = prim.asString
                            if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
                                prim.asDouble
                            } else {
                                raw.toLongOrNull() ?: prim.asBigDecimal
                            }
                        }
                        else -> prim.asString
                    }
                }
                element.isJsonArray -> element.asJsonArray.map { jsonElementToKotlinValue(it) }
                element.isJsonObject -> {
                    val out = LinkedHashMap<String, Any?>()
                    for ((key, value) in element.asJsonObject.entrySet()) {
                        out[key] = jsonElementToKotlinValue(value)
                    }
                    out
                }
                else -> null
            }
        }
    }
}
