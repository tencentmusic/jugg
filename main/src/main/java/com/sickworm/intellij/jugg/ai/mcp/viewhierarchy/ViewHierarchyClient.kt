package com.sickworm.intellij.jugg.ai.mcp.viewhierarchy

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.deploy.AdbCmdHelper
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.logger.JuggLogger
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * ViewHierarchyClient talks to app-side LocalSocket server through `adb forward`.
 */
open class ViewHierarchyClient(
    private val adb: IDeviceAdb,
    private val packageName: String,
) {
    private val gson = Gson()
    private val preserveNullsGson = GsonBuilder().serializeNulls().create()
    private val activeRequestTimeoutMs = ThreadLocal<Int?>()

    /**
     * Execute one compiled single-DEX probe in the target app process via LocalSocket.
     */
    fun execDex(
        dexBytes: ByteArray,
        className: String,
        thread: String = "main",
        allowWrite: Boolean = false,
        maxDepth: Int = 2,
        timeoutMs: Int = 5000,
    ): ExecDexResult? {
        val response = sendRequest(
            request = ViewHierarchyRequest(
                action = "exec_dex",
                params = linkedMapOf(
                    "dexBase64" to Base64.getEncoder().encodeToString(dexBytes),
                    "className" to className,
                    "thread" to thread,
                    "allowWrite" to allowWrite,
                    "maxDepth" to maxDepth,
                    "timeoutMs" to timeoutMs,
                ),
            ),
            stopAfterDispatch = true,
        ) ?: return null

        val data = response.data
        val execMs = data?.get("execMs")?.runCatching { asLong }?.getOrDefault(0L) ?: 0L
        val resolvedThread = data?.optStringOrNull("thread") ?: thread
        val resolvedAllowWrite = data?.get("allowWrite")?.runCatching { asBoolean }?.getOrDefault(allowWrite) ?: allowWrite
        val processMutated = data?.get("processMutated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false
        val timedOut = data?.get("timedOut")?.runCatching { asBoolean }?.getOrDefault(false) ?: false
        val mayStillBeRunning = data?.get("mayStillBeRunning")?.runCatching { asBoolean }?.getOrDefault(false) ?: false

        if (!response.isOk()) {
            return ExecDexResult(
                ok = false,
                execMs = execMs,
                thread = resolvedThread,
                allowWrite = resolvedAllowWrite,
                processMutated = processMutated,
                timedOut = timedOut,
                mayStillBeRunning = mayStillBeRunning,
                errorMessage = response.message ?: "exec_dex failed",
                errorType = data?.optStringOrNull("errorType"),
                stackTrace = data?.optStringOrNull("stackTrace"),
                serverVersion = response.version,
            )
        }

        val resultElement = data?.get("result")
        val resultJson = if (resultElement == null || resultElement.isJsonNull) null else preserveNullsGson.toJson(resultElement)
        return ExecDexResult(
            ok = true,
            resultJson = resultJson,
            resultType = data?.optStringOrNull("resultType"),
            truncated = data?.get("truncated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            execMs = execMs,
            thread = resolvedThread,
            allowWrite = resolvedAllowWrite,
            processMutated = processMutated,
            serverVersion = response.version,
        )
    }

    /** Query JVMTI breakpoint probe readiness, process ABI, PID, and active/pending probe counts. */
    fun probeStatus(pinnedPid: Int? = null, requestTimeoutMs: Int? = null): ProbeStatusResult? {
        val response = sendRequest(
            request = ViewHierarchyRequest(action = "probe_status"),
            stopAfterDispatch = pinnedPid != null,
            pinnedPid = pinnedPid,
            requestTimeoutMs = requestTimeoutMs,
        ) ?: return null
        val data = response.data
        if (!response.isOk()) {
            return ProbeStatusResult(
                ok = false,
                errorMessage = response.message ?: "probe_status failed",
                serverVersion = response.version,
            )
        }
        return ProbeStatusResult(
            ok = true,
            jvmtiReady = data?.get("jvmtiReady")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            abi = data?.optStringOrNull("abi") ?: "unknown",
            pid = data?.optIntOrNull("pid") ?: 0,
            packageName = data?.optStringOrNull("packageName"),
            activeProbes = data?.optIntOrNull("activeProbes") ?: 0,
            pendingProbes = data?.optIntOrNull("pendingProbes") ?: 0,
            totalProbes = data?.optIntOrNull("totalProbes") ?: 0,
            processMutated = data?.get("processMutated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            serverVersion = response.version,
        )
    }

    /** Install one breakpoint probe (Mode 2 snapshot or Mode 3 compiled DEX snippet). */
    fun probeInstall(params: Map<String, Any?>, pinnedPid: Int? = null): ProbeInstallResult? {
        val response = sendRequest(
            request = ViewHierarchyRequest(action = "probe_install", params = params),
            stopAfterDispatch = true,
            pinnedPid = pinnedPid,
        ) ?: return null
        val data = response.data
        if (!response.isOk()) {
            return ProbeInstallResult(
                ok = false,
                errorMessage = response.message ?: "probe_install failed",
                serverVersion = response.version,
            )
        }
        return ProbeInstallResult(
            ok = true,
            probeId = data?.optStringOrNull("probeId"),
            status = data?.optStringOrNull("status"),
            at = data?.optStringOrNull("at"),
            mode = data?.optStringOrNull("mode"),
            resolvedLocations = parseStringList(data?.optJsonArray("resolvedLocations")),
            hitCount = data?.optIntOrNull("hitCount") ?: 0,
            maxHits = data?.optIntOrNull("maxHits") ?: 0,
            createdAtMs = data?.get("createdAtMs")?.runCatching { asLong }?.getOrDefault(0L) ?: 0L,
            processMutated = data?.get("processMutated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            serverVersion = response.version,
        )
    }

    /** Idempotently poll captured hits for one registered breakpoint probe. */
    fun probePoll(probeId: String, pinnedPid: Int? = null): ProbePollResult? {
        val response = sendRequest(
            request = ViewHierarchyRequest(
                action = "probe_poll",
                params = mapOf("probeId" to probeId),
            ),
            stopAfterDispatch = pinnedPid != null,
            pinnedPid = pinnedPid,
        ) ?: return null
        val data = response.data
        if (!response.isOk()) {
            return ProbePollResult(
                ok = false,
                errorMessage = response.message ?: "probe_poll failed",
                serverVersion = response.version,
            )
        }
        val hitsElement = data?.get("hits")
        val hitsJson = if (hitsElement == null || hitsElement.isJsonNull) "[]" else preserveNullsGson.toJson(hitsElement)
        return ProbePollResult(
            ok = true,
            probeId = data?.optStringOrNull("probeId") ?: probeId,
            status = data?.optStringOrNull("status"),
            at = data?.optStringOrNull("at"),
            mode = data?.optStringOrNull("mode"),
            resolvedLocations = parseStringList(data?.optJsonArray("resolvedLocations")),
            hitCount = data?.optIntOrNull("hitCount") ?: 0,
            maxHits = data?.optIntOrNull("maxHits") ?: 0,
            createdAtMs = data?.get("createdAtMs")?.runCatching { asLong }?.getOrDefault(0L) ?: 0L,
            lastHitAtMs = data?.get("lastHitAtMs")?.runCatching { asLong }?.getOrDefault(0L) ?: 0L,
            hitsJson = hitsJson,
            error = data?.optStringOrNull("error"),
            memoryBudgetExceeded = data?.get("memoryBudgetExceeded")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            processMutated = data?.get("processMutated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            serverVersion = response.version,
        )
    }

    /** List all registered breakpoint probes in the running app process. */
    fun probeList(pinnedPid: Int? = null): ProbeListResult? {
        val response = sendRequest(
            request = ViewHierarchyRequest(action = "probe_list"),
            stopAfterDispatch = pinnedPid != null,
            pinnedPid = pinnedPid,
        ) ?: return null
        val data = response.data
        if (!response.isOk()) {
            return ProbeListResult(
                ok = false,
                errorMessage = response.message ?: "probe_list failed",
                serverVersion = response.version,
            )
        }
        val probesElement = data?.get("probes")
        val probesJson = if (probesElement == null || probesElement.isJsonNull) "[]" else preserveNullsGson.toJson(probesElement)
        return ProbeListResult(
            ok = true,
            jvmtiReady = data?.get("jvmtiReady")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            pid = data?.optIntOrNull("pid") ?: 0,
            probesJson = probesJson,
            processMutated = data?.get("processMutated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            serverVersion = response.version,
        )
    }

    /** Clear one probe by probeId or clear all registered probes when probeId is null/"all". */
    fun probeClear(probeId: String?, pinnedPid: Int? = null): ProbeClearResult? {
        val params = if (probeId.isNullOrBlank()) emptyMap<String, Any?>() else mapOf("probeId" to probeId)
        val response = sendRequest(
            request = ViewHierarchyRequest(action = "probe_clear", params = params),
            stopAfterDispatch = true,
            pinnedPid = pinnedPid,
        ) ?: return null
        val data = response.data
        if (!response.isOk()) {
            return ProbeClearResult(
                ok = false,
                errorMessage = response.message ?: "probe_clear failed",
                serverVersion = response.version,
            )
        }
        return ProbeClearResult(
            ok = true,
            probeId = data?.optStringOrNull("probeId") ?: (probeId ?: "all"),
            pid = data?.optIntOrNull("pid") ?: 0,
            cleared = data?.optIntOrNull("cleared") ?: 0,
            remainingProbes = data?.optIntOrNull("remainingProbes") ?: 0,
            serverVersion = response.version,
        )
    }

    /**
     * Execute a live verify request on the app side.
     * Returns VerifyResult with PASS/FAIL/ERROR and details.
     */
    fun verify(params: Map<String, Any?>): VerifyResult? {
        val response = sendRequest(
            ViewHierarchyRequest(
                action = "verify",
                params = params,
            )
        ) ?: return null
        if (!response.isOk() && response.data == null) {
            return VerifyResult(
                result = "ERROR",
                message = response.message ?: "verify failed",
            )
        }
        val data = response.data ?: return null
        val result = data.optStringOrNull("result") ?: return null
        val message = data.optStringOrNull("message") ?: ""
        val actual = data.get("actual")?.let { if (it.isJsonNull) null else it.asString }
        val expected = data.get("expected")?.let { if (it.isJsonNull) null else it.asString }
        val unit = data.optStringOrNull("unit")
        val candidates = parseCandidates(data)
        return VerifyResult(
            result = result,
            message = message,
            actual = actual,
            expected = expected,
            unit = unit,
            candidates = candidates,
        )
    }

    /**
     * Request layout dump from app process, optionally scoped to a subtree.
     * When excludeGone is true, GONE nodes and their subtrees are omitted from output.
     * When topWindowOnly is true, only the topmost window is included in the dump.
     */
    fun dumpLayout(rootLayout: String? = null, excludeGone: Boolean = false, topWindowOnly: Boolean = true): LayoutDumpResult? {
        val params = linkedMapOf<String, Any?>()
        if (!rootLayout.isNullOrBlank()) {
            params["rootLayout"] = rootLayout
        }
        if (excludeGone) {
            params["excludeGone"] = true
        }
        params["topWindowOnly"] = topWindowOnly
        val response = sendRequest(
            ViewHierarchyRequest(
                action = "layout_dump",
                params = params,
            )
        ) ?: return null
        if (!response.isOk()) {
            return LayoutDumpResult(
                payloadJson = null,
                remoteFilePath = null,
                errorMessage = response.message ?: "layout_dump failed",
            )
        }
        val data = response.data ?: return null

        val mode = data.optStringOrNull("mode")
        return if (mode == "file") {
            LayoutDumpResult(
                payloadJson = null,
                remoteFilePath = data.optStringOrNull("filePath"),
            )
        } else {
            LayoutDumpResult(
                payloadJson = gson.toJson(data),
                remoteFilePath = null,
            )
        }
    }

    /**
     * Find elements on one live hierarchy snapshot with a bounded response.
     */
    fun findElements(
        text: String?,
        resourceId: String?,
        contentDesc: String?,
        className: String?,
        visibleOnly: Boolean,
        maxResults: Int,
    ): FindElementsResult? {
        val response = sendRequest(
            ViewHierarchyRequest(
                action = "find_elements",
                params = linkedMapOf(
                    "text" to text,
                    "resourceId" to resourceId,
                    "contentDesc" to contentDesc,
                    "className" to className,
                    "visibleOnly" to visibleOnly,
                    "maxResults" to maxResults,
                    "topWindowOnly" to true,
                ),
            )
        ) ?: return null
        if (!response.isOk()) {
            return FindElementsResult(
                matchCount = 0,
                returnedCount = 0,
                truncated = false,
                density = 0.0,
                matches = emptyList(),
                errorMessage = response.message ?: "find_elements failed",
                warnings = parseWarnings(response.data),
            )
        }
        val data = response.data ?: return null
        val matches = parseCandidates(data)
        return FindElementsResult(
            matchCount = data.optIntOrNull("matchCount") ?: matches.size,
            returnedCount = data.optIntOrNull("returnedCount") ?: matches.size,
            truncated = data.get("truncated")?.runCatching { asBoolean }?.getOrDefault(false) ?: false,
            density = data.get("density")?.runCatching { asDouble }?.getOrDefault(0.0) ?: 0.0,
            matches = matches,
            warnings = parseWarnings(data),
        )
    }

    /**
     * Execute atomic find-and-tap on device side.
     */
    fun findAndTap(
        text: String?,
        resourceId: String?,
        contentDesc: String?,
        className: String?,
    ): FindAndTapResult? {
        return findAndPress(
            action = "find_and_tap",
            text = text,
            resourceId = resourceId,
            contentDesc = contentDesc,
            className = className,
            duration = null,
        )
    }

    /**
     * Execute atomic find-and-long-press on device side.
     */
    fun findAndLongPress(
        text: String?,
        resourceId: String?,
        contentDesc: String?,
        className: String?,
        duration: Int,
    ): FindAndTapResult? {
        return findAndPress(
            action = "find_and_long_press",
            text = text,
            resourceId = resourceId,
            contentDesc = contentDesc,
            className = className,
            duration = duration,
        )
    }

    /**
     * Execute eval_view on device side: find one element by selector and evaluate
     * getter expressions reflectively.
     */
    fun evalView(
        text: String?,
        resourceId: String?,
        contentDesc: String?,
        className: String?,
        expressions: List<String>,
    ): EvalViewResult? {
        val target = linkedMapOf<String, Any?>(
            "text" to text,
            "resourceId" to resourceId,
            "contentDesc" to contentDesc,
            "className" to className,
        )
        val params = linkedMapOf<String, Any?>(
            "target" to target,
            "expressions" to expressions,
        )
        val response = sendRequest(
            ViewHierarchyRequest(
                action = "eval_view",
                params = params,
            )
        ) ?: return null

        if (!response.isOk()) {
            val message = response.message ?: "eval_view failed"
            val data = response.data
            val candidates = parseCandidates(data)
            return EvalViewResult(
                className = "",
                resourceId = "",
                density = 0.0,
                values = emptyList(),
                errorMessage = message,
                warnings = parseWarnings(data),
            )
        }

        val data = response.data ?: return null
        val resolvedClassName = data.optStringOrNull("className").orEmpty()
        val resolvedResourceId = data.optStringOrNull("resourceId").orEmpty().compactVirtualId()
        val density = data.get("density")?.runCatching { asDouble }?.getOrDefault(0.0) ?: 0.0
        val source = parseSourceLocation(data.optJsonObject("source"))
        val valuesArray = data.optJsonArray("values") ?: return null

        val values = mutableListOf<EvalViewValue>()
        for (element in valuesArray) {
            val item = element.asJsonObjectOrNull() ?: continue
            val expr = item.optStringOrNull("expression").orEmpty()
            val type = item.optStringOrNull("type").orEmpty()
            val error = item.optStringOrNull("error")
            val rawValue = item.get("value")
            val value: Any? = when {
                rawValue == null || rawValue.isJsonNull -> null
                type == "int" -> rawValue.runCatching { asInt }.getOrNull()
                type == "long" -> rawValue.runCatching { asLong }.getOrNull()
                type == "float" || type == "double" -> rawValue.runCatching { asDouble }.getOrNull()
                type == "boolean" -> rawValue.runCatching { asBoolean }.getOrNull()
                else -> rawValue.runCatching { asString }.getOrNull()
            }
            values.add(EvalViewValue(expression = expr, value = value, type = type, error = error))
        }

        return EvalViewResult(
            className = resolvedClassName,
            resourceId = resolvedResourceId,
            density = density,
            values = values,
            source = source,
            warnings = parseWarnings(data),
        )
    }

    private fun findAndPress(
        action: String,
        text: String?,
        resourceId: String?,
        contentDesc: String?,
        className: String?,
        duration: Int?,
    ): FindAndTapResult? {
        val params = linkedMapOf<String, Any?>(
            "text" to text,
            "resourceId" to resourceId,
            "contentDesc" to contentDesc,
            "className" to className,
            "topWindowOnly" to true,
        )
        if (duration != null) {
            params["duration"] = duration
        }
        val response = sendRequest(
            ViewHierarchyRequest(
                action = action,
                params = params,
            )
        ) ?: return null

        if (response.isOk()) {
            val data = response.data ?: return FindAndTapResult.Failure("$action returned empty data")
            val x = data.optIntOrNull("x") ?: return FindAndTapResult.Failure("missing x in $action response")
            val y = data.optIntOrNull("y") ?: return FindAndTapResult.Failure("missing y in $action response")
            val matchedElement = parseMatchedElement(data.optJsonObject("matchedElement"))
                ?: return FindAndTapResult.Failure("missing matchedElement in $action response")
            val matchCount = data.optIntOrNull("matchCount") ?: 1
            return FindAndTapResult.Success(
                x = x,
                y = y,
                matchedElement = matchedElement,
                matchCount = matchCount,
                warnings = parseWarnings(data),
            )
        }

        val message = response.message ?: "$action failed"
        val data = response.data
        val matchCount = data?.optIntOrNull("matchCount")
        val candidates = parseCandidates(data)

        return when {
            message.startsWith("UI_HIERARCHY_INCOMPLETE:") -> FindAndTapResult.Failure(message)

            matchCount != null && matchCount > 1 -> FindAndTapResult.Multiple(
                matchCount = matchCount,
                matches = candidates,
                message = message,
                warnings = parseWarnings(data),
            )

            matchCount != null && matchCount == 0 -> FindAndTapResult.NotFound(
                candidates = candidates,
                message = message,
            )

            else -> FindAndTapResult.Failure(message)
        }
    }

    private fun parseWarnings(data: JsonObject?): List<String> =
        parseStringList(data?.optJsonArray("warnings"))

    private fun parseStringList(array: JsonArray?): List<String> =
        array?.mapNotNull { it.runCatching { asString }.getOrNull() }.orEmpty()

    private fun parseMatchedElement(element: JsonObject?): MatchedElementData? {
        if (element == null) {
            return null
        }
        val bounds = element.optJsonArray("bounds")
            ?.mapNotNull { it.asIntOrNull() }
            .orEmpty()
        if (bounds.size != 4) {
            return null
        }
        return MatchedElementData(
            text = element.optStringOrNull("text").orEmpty(),
            className = element.optStringOrNull("className").orEmpty(),
            resourceId = element.optStringOrNull("resourceId").orEmpty().compactVirtualId(),
            contentDesc = element.optStringOrNull("contentDesc").orEmpty(),
            bounds = bounds,
            centerX = element.optIntOrNull("centerX") ?: return null,
            centerY = element.optIntOrNull("centerY") ?: return null,
            source = parseSourceLocation(element.optJsonObject("source")),
        )
    }

    private fun parseCandidates(data: JsonObject?): List<MatchCandidate> {
        if (data == null) {
            return emptyList()
        }
        val array = data.optJsonArray("elements") ?: data.optJsonArray("matches") ?: return emptyList()
        return array.mapNotNull { element ->
            val item = element.asJsonObjectOrNull() ?: return@mapNotNull null
            MatchCandidate(
                text = item.optStringOrNull("text").orEmpty(),
                resourceId = item.optStringOrNull("resourceId").orEmpty().compactVirtualId(),
                contentDesc = item.optStringOrNull("contentDesc").orEmpty(),
                className = item.optStringOrNull("className").orEmpty(),
                bounds = item.optJsonArray("bounds")?.mapNotNull { it.asIntOrNull() }?.takeIf { it.size == 4 },
                centerX = item.optIntOrNull("centerX") ?: -1,
                centerY = item.optIntOrNull("centerY") ?: -1,
                source = parseSourceLocation(item.optJsonObject("source")),
            )
        }
    }

    private fun parseSourceLocation(source: JsonObject?): SourceLocation? {
        if (source == null) {
            return null
        }
        val file = source.optStringOrNull("file")
        val line = source.optIntOrNull("line")?.takeIf { it > 0 }
        return if (file.isNullOrBlank() && line == null) null else SourceLocation(file, line)
    }

    private fun sendRequest(
        request: ViewHierarchyRequest,
        stopAfterDispatch: Boolean = false,
        pinnedPid: Int? = null,
        requestTimeoutMs: Int? = null,
    ): ViewHierarchyResponse? {
        val socketNames = if (pinnedPid != null) {
            listOf("jugg_vh_$pinnedPid")
        } else {
            resolveSocketCandidates()
        }
        if (socketNames.isEmpty()) {
            return null
        }

        val runtimeRequest = request.copy(params = runtimeSelectorParams(request.params))
        activeRequestTimeoutMs.set(requestTimeoutMs)
        try {
            for (socketName in socketNames) {
                val attempt = sendRequestAttemptToSocket(socketName, runtimeRequest)
                if (attempt.response != null) {
                    checkServerVersion(attempt.response.version)
                    return attempt.response
                }
                if (stopAfterDispatch && attempt.requestDispatched) {
                    return null
                }
            }
            return null
        } finally {
            activeRequestTimeoutMs.remove()
        }
    }

    /** Expand only selector IDs, leaving text and getter expression values unchanged. */
    private fun runtimeSelectorParams(params: Map<String, Any?>): Map<String, Any?> = params.mapValues { (key, value) ->
        when (key) {
            "resourceId", "rootLayout" -> runtimeSelectorId(value)
            "target", "target2" -> (value as? Map<*, *>)?.mapValues { (name, id) ->
                if (name == "resourceId") runtimeSelectorId(id) else id
            } ?: value
            else -> value
        }
    }

    private fun runtimeSelectorId(value: Any?): Any? =
        if (value is String && value.startsWith("_vid_")) "_vir_id_" + value.removePrefix("_vid_") else value

    protected open fun resolveSocketCandidates(): List<String> {
        if (!PACKAGE_NAME_PATTERN.matches(packageName)) {
            return emptyList()
        }
        val processCandidates = resolveAppProcessCandidates()
        if (processCandidates.isEmpty()) {
            return listOf("jugg_vh")
        }

        val socketNames = mutableListOf<String>()
        processCandidates.forEach { socketNames.add("jugg_vh_${it.pid}") }
        socketNames.add("jugg_vh")
        return socketNames.distinct()
    }

    private fun resolveAppProcessCandidates(): List<ProcessCandidate> {
        val pidofOutput = adb.execAdbShellScript("pidof $packageName 2>/dev/null")
        val pidCandidates = parseAllPids(pidofOutput)
        val psOutput = adb.execAdbShellScript("ps | grep \"$packageName\"")
        val processNameByPid = parseProcessNameByPid(psOutput)

        val rawCandidates = mutableListOf<ProcessCandidate>()
        if (pidCandidates.isNotEmpty()) {
            pidCandidates.forEachIndexed { index, pid ->
                rawCandidates.add(
                    ProcessCandidate(
                        pid = pid,
                        processName = processNameByPid[pid],
                        order = index,
                    )
                )
            }
        } else {
            processNameByPid.entries.forEachIndexed { index, entry ->
                rawCandidates.add(
                    ProcessCandidate(
                        pid = entry.key,
                        processName = entry.value,
                        order = index,
                    )
                )
            }
        }

        val dedupByPid = LinkedHashMap<String, ProcessCandidate>()
        rawCandidates.forEach { candidate ->
            if (candidate.pid !in dedupByPid) {
                dedupByPid[candidate.pid] = candidate
            }
        }

        return dedupByPid.values
            .sortedWith(
                compareBy<ProcessCandidate> { processPriority(it.processName) }
                    .thenBy { it.order }
            )
    }

    private fun parseAllPids(output: String): List<String> {
        return output.split(WHITESPACE_REGEX)
            .map { it.trim() }
            .filter { token ->
                token.length >= 2 && token.all { it.isDigit() }
            }
            .distinct()
    }

    private fun parseProcessNameByPid(psOutput: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        psOutput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.contains(packageName) }
            .forEach { line ->
                val tokens = line.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                val pid = tokens.firstOrNull { token -> token.length >= 2 && token.all { it.isDigit() } } ?: return@forEach
                val processName = tokens.lastOrNull() ?: return@forEach
                if (processName != packageName && !processName.startsWith("$packageName:")) {
                    return@forEach
                }
                if (pid !in result) {
                    result[pid] = processName
                }
            }
        return result
    }

    private fun processPriority(processName: String?): Int {
        return when {
            processName == packageName -> 0
            processName?.startsWith("$packageName:") == true -> 1
            else -> 2
        }
    }

    protected open fun sendRequestAttemptToSocket(
        socketName: String,
        request: ViewHierarchyRequest,
    ): SocketAttemptResult {
        return SocketAttemptResult(sendRequestToSocket(socketName, request), requestDispatched = lastRequestDispatched)
    }

    @Volatile
    private var lastRequestDispatched: Boolean = false

    protected open fun sendRequestToSocket(socketName: String, request: ViewHierarchyRequest): ViewHierarchyResponse? {
        lastRequestDispatched = false
        val budgetMs = activeRequestTimeoutMs.get()
        val deadlineNanos = budgetMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it.toLong()) }
        fun remainingMsOr(defaultMs: Int): Int {
            if (deadlineNanos == null) return defaultMs
            val rem = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).toInt()
            return rem.coerceAtMost(defaultMs)
        }

        val forwardTimeoutMs = remainingMsOr(1_000)
        if (forwardTimeoutMs <= 0) return null
        val localPort = reserveLocalPort() ?: return null
        if (!createForward(localPort, socketName, forwardTimeoutMs.toLong())) {
            return null
        }

        return try {
            val connectTimeoutMs = remainingMsOr(CONNECT_TIMEOUT_MS)
            if (connectTimeoutMs <= 0) return null
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", localPort), connectTimeoutMs)
                val readTimeoutMs = remainingMsOr(REQUEST_TIMEOUT_MS)
                if (readTimeoutMs <= 0) return null
                socket.soTimeout = readTimeoutMs

                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))

                writer.write(gson.toJson(request))
                writer.newLine()
                writer.flush()
                lastRequestDispatched = true

                val responseLine = reader.readLine() ?: return null
                parseResponse(responseLine)
            }
        } catch (_: Exception) {
            null
        } finally {
            if (deadlineNanos == null) {
                removeForward(localPort, 3_000L)
            } else {
                val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (remMs > 0L) {
                    removeForward(localPort, minOf(3_000L, remMs))
                } else {
                    // Clean up adb forward asynchronously so an already-expired deadline is never overrun.
                    val cleanupThread = Thread({ removeForward(localPort, 1_000L) }, "jugg-adb-forward-cleanup")
                    cleanupThread.isDaemon = true
                    cleanupThread.start()
                }
            }
        }
    }

    protected data class SocketAttemptResult(
        val response: ViewHierarchyResponse?,
        val requestDispatched: Boolean,
    )

    private fun parseResponse(responseLine: String): ViewHierarchyResponse? {
        return try {
            val root = JsonParser.parseString(responseLine).asJsonObject
            ViewHierarchyResponse(
                status = root.optStringOrNull("status"),
                message = root.optStringOrNull("message"),
                data = root.optJsonObject("data"),
                version = root.optStringOrNull("version"),
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Compare server response version with the client expected protocol version.
     * Current behavior is warn-only to keep backward compatibility.
     */
    private fun checkServerVersion(serverVersion: String?) {
        if (serverVersion == VIEW_HIERARCHY_PROTOCOL_VERSION) {
            return
        }
        onServerVersionMismatch(serverVersion)
    }

    /**
     * Hook point for handling protocol-version mismatch.
     */
    protected open fun onServerVersionMismatch(serverVersion: String?) {
        logger.warn(
            "ViewHierarchy protocol version mismatch. " +
                "expected=$VIEW_HIERARCHY_PROTOCOL_VERSION, actual=${serverVersion ?: "<missing>"}"
        )
    }

    private fun reserveLocalPort(): Int? {
        return try {
            ServerSocket(0).use { serverSocket ->
                serverSocket.localPort
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun createForward(localPort: Int, socketName: String, timeoutMs: Long = 1_000L): Boolean {
        val command = listOf(
            adb.adbExecutablePath ?: AdbCmdHelper.findAdbExecutablePath(),
            "-s",
            adb.serial,
            "forward",
            "tcp:$localPort",
            "localabstract:$socketName",
        )
        val result = runHostCommand(command, timeoutMs = timeoutMs)
        return result.exitCode == 0
    }

    private fun removeForward(localPort: Int, timeoutMs: Long = 3_000L) {
        val command = listOf(
            adb.adbExecutablePath ?: AdbCmdHelper.findAdbExecutablePath(),
            "-s",
            adb.serial,
            "forward",
            "--remove",
            "tcp:$localPort",
        )
        runHostCommand(command, timeoutMs = timeoutMs)
    }

    private fun runHostCommand(command: List<String>, timeoutMs: Long): HostCommandResult {
        return try {
            val process = ProcessBuilder(command)
                .redirectErrorStream(false)
                .start()

            val finished = process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return HostCommandResult(exitCode = 124, stdout = "", stderr = "timeout")
            }

            HostCommandResult(
                exitCode = process.exitValue(),
                stdout = String(process.inputStream.readAllBytes()).trim(),
                stderr = String(process.errorStream.readAllBytes()).trim(),
            )
        } catch (e: Exception) {
            HostCommandResult(exitCode = 1, stdout = "", stderr = e.message ?: "unknown")
        }
    }

    private data class HostCommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    private data class ProcessCandidate(
        val pid: String,
        val processName: String?,
        val order: Int,
    )

    private fun ViewHierarchyResponse.isOk(): Boolean {
        return status.equals("ok", ignoreCase = true)
    }

    private fun JsonObject.optStringOrNull(name: String): String? {
        val value = get(name) ?: return null
        if (value.isJsonNull) {
            return null
        }
        return value.asString
    }

    private fun JsonObject.optIntOrNull(name: String): Int? {
        val value = get(name) ?: return null
        if (value.isJsonNull) {
            return null
        }
        return value.asInt
    }

    private fun JsonObject.optJsonObject(name: String): JsonObject? {
        val value = get(name) ?: return null
        return value.asJsonObjectOrNull()
    }

    private fun JsonObject.optJsonArray(name: String): JsonArray? {
        val value = get(name) ?: return null
        if (!value.isJsonArray) {
            return null
        }
        return value.asJsonArray
    }

    private fun JsonElement.asJsonObjectOrNull(): JsonObject? {
        return if (isJsonObject) asJsonObject else null
    }

    private fun JsonElement.asIntOrNull(): Int? {
        if (isJsonNull) {
            return null
        }
        return runCatching { asInt }.getOrNull()
    }

    companion object {
        private val logger = JuggLogger.getGlobalLogger("ViewHierarchyClient")
        private const val VIEW_HIERARCHY_PROTOCOL_VERSION = "1.3"
        private val PACKAGE_NAME_PATTERN = Regex("^[A-Za-z0-9_.]+$")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val CONNECT_TIMEOUT_MS = 500
        // Cover the server's 10-second main-thread deadline plus response transport time.
        private const val REQUEST_TIMEOUT_MS = 12_000
    }
}
