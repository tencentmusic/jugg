package com.sickworm.intellij.jugg.ai.mcp.viewhierarchy

import com.google.gson.Gson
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
        val resultJson = if (resultElement == null || resultElement.isJsonNull) null else gson.toJson(resultElement)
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
        data?.optJsonArray("warnings")?.mapNotNull { it.runCatching { asString }.getOrNull() }.orEmpty()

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
    ): ViewHierarchyResponse? {
        val socketNames = resolveSocketCandidates()
        if (socketNames.isEmpty()) {
            return null
        }

        val runtimeRequest = request.copy(params = runtimeSelectorParams(request.params))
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
                if (!processName.contains(packageName)) {
                    return@forEach
                }
                if (processName.contains("grep")) {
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
        val localPort = reserveLocalPort() ?: return null
        if (!createForward(localPort, socketName)) {
            return null
        }

        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", localPort), CONNECT_TIMEOUT_MS)
                socket.soTimeout = REQUEST_TIMEOUT_MS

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
            removeForward(localPort)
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

    private fun createForward(localPort: Int, socketName: String): Boolean {
        val command = listOf(
            adb.adbExecutablePath ?: AdbCmdHelper.findAdbExecutablePath(),
            "-s",
            adb.serial,
            "forward",
            "tcp:$localPort",
            "localabstract:$socketName",
        )
        val result = runHostCommand(command, timeoutSec = 1)
        return result.exitCode == 0
    }

    private fun removeForward(localPort: Int) {
        val command = listOf(
            adb.adbExecutablePath ?: AdbCmdHelper.findAdbExecutablePath(),
            "-s",
            adb.serial,
            "forward",
            "--remove",
            "tcp:$localPort",
        )
        runHostCommand(command, timeoutSec = 3)
    }

    private fun runHostCommand(command: List<String>, timeoutSec: Long): HostCommandResult {
        return try {
            val process = ProcessBuilder(command)
                .redirectErrorStream(false)
                .start()

            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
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
        private const val VIEW_HIERARCHY_PROTOCOL_VERSION = "1.2"
        private val PACKAGE_NAME_PATTERN = Regex("^[A-Za-z0-9_.]+$")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private const val CONNECT_TIMEOUT_MS = 500
        // Cover the server's 10-second main-thread deadline plus response transport time.
        private const val REQUEST_TIMEOUT_MS = 12_000
    }
}
