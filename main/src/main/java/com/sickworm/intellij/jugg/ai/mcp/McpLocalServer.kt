package com.sickworm.intellij.jugg.ai.mcp

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSerializer
import com.google.gson.JsonSyntaxException
import com.sickworm.intellij.jugg.ai.mcp.actions.McpToolActionRegistry
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * McpLocalServer hosts the local MCP HTTP endpoint, validates protocol headers, and routes JSON-RPC requests to tool handlers.
 */
object McpLocalServer {
    private const val DEFAULT_PORT_START = 12320
    private const val DEFAULT_PORT_END = 12329
    private const val PORT_RANGE_PROPERTY = "jugg.mcp.port.range"
    private const val PORT_RANGE_ENV = "JUGG_MCP_PORT_RANGE"
    private const val PORT_PROBE_TIMEOUT_MS = 100
    private const val CONTEXT_PATH = "/jugg-mcp"

    private const val HEADER_CONTENT_TYPE = "Content-Type"
    private const val HEADER_HOST = "Host"
    private const val HEADER_ORIGIN = "Origin"
    private const val HEADER_VARY = "Vary"
    private const val HEADER_MCP_PROTOCOL_VERSION = "MCP-Protocol-Version"

    private val SUPPORTED_PROTOCOL_VERSIONS = setOf("2025-06-18", "2025-11-25")
    private val LOG_SENSITIVE_KEYS = setOf("password", "token", "secret", "credential", "environmentvariables")
    private val IPV4_LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val IPV6_LOOPBACK: InetAddress = InetAddress.getByAddress(
        byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
    )

    @Volatile
    private var server: HttpServer? = null
    private var ipv6Server: HttpServer? = null
    private var executor: ExecutorService? = null
    @Volatile
    private var actualPort: Int = 0
    @Volatile
    private var externalActivityListener: () -> Unit = {}
    private val gson = Gson()
    // Preserve explicit JSON null values inside settings payloads while omitting absent JSON-RPC envelope members.
    private val settingsGson = GsonBuilder()
        .serializeNulls()
        .registerTypeAdapter(
            McpJsonRpcResponse::class.java,
            JsonSerializer<McpJsonRpcResponse> { src, _, context ->
                JsonObject().apply {
                    addProperty("jsonrpc", src.jsonrpc)
                    if (src.id != null) {
                        add("id", context.serialize(src.id))
                    }
                    if (src.result != null) {
                        add("result", context.serialize(src.result))
                    }
                    if (src.error != null) {
                        add("error", context.serialize(src.error))
                    }
                }
            },
        )
        .create()

    private val logger = JuggLogger.getGlobalLogger("McpLocalServer")

    @Synchronized
    fun start(onExternalActivity: () -> Unit = {}) {
        if (server != null) {
            logger.debug("start: Server is already running")
            return
        }
        val portRange = resolvePortRange()
        externalActivityListener = onExternalActivity

        var lastException: IOException? = null
        for (port in portRange) {
            // Avoid shadowing an existing wildcard or loopback listener (e.g., an older IDE instance) via SO_REUSEADDR on BSD/macOS,
            // and avoid split-brain localhost routing if another process already owns the same port on IPv6 loopback.
            if (isLoopbackPortInUse(IPV4_LOOPBACK, port) || isLoopbackPortInUse(IPV6_LOOPBACK, port)) {
                logger.debug("start: Port $port is already accepting connections, trying next port")
                continue
            }
            var primaryServer: HttpServer? = null
            var sharedExecutor: ExecutorService? = null
            try {
                // Explicitly bind IPv4 127.0.0.1 instead of InetAddress.getLoopbackAddress() so -Djava.net.preferIPv6Addresses=true
                // cannot break hardcoded 127.0.0.1 callers.
                primaryServer = HttpServer.create(InetSocketAddress(IPV4_LOOPBACK, port), 0)
                val handler = McpRequestHandler()
                sharedExecutor = Executors.newFixedThreadPool(4)
                primaryServer.createContext(CONTEXT_PATH, handler)
                primaryServer.executor = sharedExecutor
                primaryServer.start()

                server = primaryServer
                executor = sharedExecutor
                actualPort = port
                // Best-effort IPv6 loopback companion prevents Windows localhost (::1-first) connect timeouts and serves [::1] clients.
                ipv6Server = startIpv6Companion(port, handler, sharedExecutor)
                val ipv6Suffix = if (ipv6Server != null) " and [::1]:$port" else ""
                logger.debug("start: MCP Local Server started on ${primaryServer.address.hostString}:$port$ipv6Suffix")
                return
            } catch (e: BindException) {
                runCatching { primaryServer?.stop(0) }
                sharedExecutor?.shutdownNow()
                logger.debug("start: Port $port is already in use, trying next port")
                lastException = e
                server = null
                ipv6Server = null
                executor = null
            } catch (e: IOException) {
                runCatching { primaryServer?.stop(0) }
                sharedExecutor?.shutdownNow()
                logger.debug("start: Failed to start MCP Local Server on port $port: ${e.message}")
                lastException = e
                server = null
                ipv6Server = null
                executor = null
            }
        }

        val lastError = lastException?.message ?: "all ports are already in use"
        val rangeLabel = if (portRange.first == portRange.last) "${portRange.first}" else "${portRange.first}-${portRange.last}"
        logger.warn("start: Failed to start MCP Local Server on any port in range $rangeLabel. Last error: $lastError")
    }

    internal fun resolvePortRange(): IntRange {
        val raw = System.getProperty(PORT_RANGE_PROPERTY)?.takeIf { it.isNotBlank() }
            ?: System.getenv(PORT_RANGE_ENV)?.takeIf { it.isNotBlank() }
            ?: return DEFAULT_PORT_START..DEFAULT_PORT_END
        return parsePortRange(raw)
    }

    internal fun parsePortRange(raw: String): IntRange {
        val trimmed = raw.trim()
        if ('-' !in trimmed) {
            val port = parsePortNumber(trimmed, raw)
            return port..port
        }
        val parts = trimmed.split('-')
        if (parts.size != 2) {
            throw IllegalArgumentException("Invalid MCP port range '$raw': expected '<port>' or '<start>-<end>'")
        }
        val start = parsePortNumber(parts[0], raw)
        val end = parsePortNumber(parts[1], raw)
        if (start > end) {
            throw IllegalArgumentException("Invalid MCP port range '$raw': start port $start exceeds end port $end")
        }
        return start..end
    }

    private fun parsePortNumber(text: String, raw: String): Int {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) {
            throw IllegalArgumentException("Invalid MCP port range '$raw': invalid port '$text'")
        }
        val port = trimmed.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid MCP port range '$raw': port out of range '$text'")
        if (port !in 1..65535) {
            throw IllegalArgumentException("Invalid MCP port range '$raw': port $port must be in 1..65535")
        }
        return port
    }

    @Synchronized
    fun stop() {
        ipv6Server?.let { httpServer ->
            runCatching { httpServer.stop(0) }
                .onFailure { logger.debug("stop: Failed to stop IPv6 MCP Local Server: ${it.message}") }
            ipv6Server = null
        }
        server?.let { httpServer ->
            httpServer.stop(0)
            server = null
            logger.debug("MCP Local Server stopped")
        }
        actualPort = 0
        executor?.shutdownNow()
        executor = null
        externalActivityListener = {}
    }

    fun isRunning(): Boolean {
        return server != null
    }

    fun getPort(): Int {
        return actualPort
    }

    fun getAddress(): InetSocketAddress? {
        return server?.address
    }

    private fun startIpv6Companion(
        port: Int,
        handler: HttpHandler,
        sharedExecutor: ExecutorService,
    ): HttpServer? {
        var companion: HttpServer? = null
        return try {
            companion = HttpServer.create(InetSocketAddress(IPV6_LOOPBACK, port), 0)
            companion.createContext(CONTEXT_PATH, handler)
            companion.executor = sharedExecutor
            companion.start()
            companion
        } catch (e: Exception) {
            runCatching { companion?.stop(0) }
            logger.debug("start: Skipping IPv6 loopback listener on [::1]:$port: ${e.message}")
            null
        }
    }

    private fun isLoopbackPortInUse(loopbackAddress: InetAddress, port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(loopbackAddress, port), PORT_PROBE_TIMEOUT_MS)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * McpRequestHandler processes one HTTP exchange:
     * host/origin/protocol checks, JSON-RPC parsing, method dispatch, and error mapping.
     */
    private class McpRequestHandler : HttpHandler {
        private data class OriginCheckResult(
            val allowed: Boolean,
            val validatedOrigin: String? = null,
        )

        override fun handle(exchange: HttpExchange) {
            try {
                if (!isHostAllowed(exchange)) {
                    logger.debug("[MCP] Rejected request with forbidden Host header: ${exchange.requestHeaders[HEADER_HOST]}")
                    sendForbidden(exchange, "Forbidden host")
                    return
                }

                val originCheck = validateOrigin(exchange)
                if (!originCheck.allowed) {
                    logger.debug("[MCP] Rejected request with forbidden Origin header: ${exchange.requestHeaders[HEADER_ORIGIN]}")
                    sendForbidden(exchange, "Forbidden origin")
                    return
                }

                runCatching { externalActivityListener() }
                    .onFailure { logger.warn("MCP external activity callback failed", it) }

                when (exchange.requestMethod) {
                    "GET" -> handleGetRequest(exchange, originCheck.validatedOrigin)
                    "POST" -> handlePostRequest(exchange, originCheck.validatedOrigin)
                    "OPTIONS" -> handleOptionsRequest(exchange, originCheck.validatedOrigin)
                    else -> sendMethodNotAllowed(exchange, originCheck.validatedOrigin)
                }
            } catch (e: Exception) {
                logger.warn("[MCP] request handling failed", e)
                try {
                    val errorResponse = McpJsonRpcResponse(
                        error = McpJsonRpcError(
                            code = McpJsonRpc.ErrorCode.InternalError,
                            message = "Internal Server Error: ${e.message}",
                            data = mapOf("errorCode" to McpErrorCode.INTERNAL_ERROR),
                        )
                    )
                    sendJsonResponse(exchange, 500, errorResponse)
                } catch (_: Exception) {
                }
            } finally {
                exchange.close()
            }
        }

        private fun handleGetRequest(exchange: HttpExchange, allowedOrigin: String?) {
            sendMethodNotAllowed(exchange, allowedOrigin)
        }

        /**
         * Handles CORS preflight OPTIONS requests by returning allowed methods and headers.
         */
        private fun handleOptionsRequest(exchange: HttpExchange, allowedOrigin: String?) {
            logger.debug("[MCP][OPTIONS] ${exchange.requestURI}")
            exchange.responseHeaders.add("Allow", "OPTIONS, POST")
            sendNoBodyResponse(exchange, 204, allowedOrigin)
        }

        /**
         * Adds CORS headers only when the request carries a validated loopback Origin header.
         */
        private fun addCorsHeaders(exchange: HttpExchange, allowedOrigin: String?) {
            if (allowedOrigin == null) {
                return
            }
            exchange.responseHeaders.add("Access-Control-Allow-Origin", allowedOrigin)
            exchange.responseHeaders.add("Access-Control-Allow-Methods", "OPTIONS, POST")
            exchange.responseHeaders.add("Access-Control-Allow-Headers", "$HEADER_CONTENT_TYPE, $HEADER_MCP_PROTOCOL_VERSION")
            exchange.responseHeaders.add("Access-Control-Max-Age", "86400")
            exchange.responseHeaders.add(HEADER_VARY, HEADER_ORIGIN)
        }

        private fun handlePostRequest(exchange: HttpExchange, allowedOrigin: String?) {
            val protocolVersionHeader = exchange.requestHeaders.getFirst(HEADER_MCP_PROTOCOL_VERSION)
            if (!protocolVersionHeader.isNullOrBlank() && protocolVersionHeader !in SUPPORTED_PROTOCOL_VERSIONS) {
                val errorResponse = McpJsonRpcResponse(
                    error = McpJsonRpcError(
                        code = McpJsonRpc.ErrorCode.InvalidRequest,
                        message = "Unsupported MCP protocol version: $protocolVersionHeader",
                        data = mapOf("errorCode" to McpErrorCode.INVALID_JSON_RPC),
                    )
                )
                sendJsonResponse(exchange, 400, errorResponse, allowedOrigin = allowedOrigin)
                return
            }

            val requestBody = exchange.requestBody.bufferedReader().use { it.readText() }

            if (requestBody.isBlank()) {
                val errorResponse = McpJsonRpcResponse(
                    error = McpJsonRpcError(
                        code = McpJsonRpc.ErrorCode.InvalidRequest,
                        message = "Empty request body",
                        data = mapOf("errorCode" to McpErrorCode.INVALID_JSON_RPC),
                    )
                )
                sendJsonResponse(exchange, 400, errorResponse, allowedOrigin = allowedOrigin)
                return
            }

            try {
                val jsonElement = JsonParser.parseString(requestBody)
                if (!jsonElement.isJsonObject) {
                    val errorResponse = McpJsonRpcResponse(
                        error = McpJsonRpcError(
                            code = McpJsonRpc.ErrorCode.InvalidRequest,
                            message = "Batch or non-object JSON-RPC payload is not supported",
                            data = mapOf("errorCode" to McpErrorCode.INVALID_JSON_RPC),
                        )
                    )
                    sendJsonResponse(exchange, 400, errorResponse, allowedOrigin = allowedOrigin)
                    return
                }

                val jsonObject = jsonElement.asJsonObject
                logger.debug("[MCP][IN ] ${redactRequestForLog(jsonObject, requestBody)}")


                if (!jsonObject.has("method")) {
                    logger.debug("[MCP] client response or notification envelope without method; return 202")
                    sendNoBodyResponse(exchange, 202, allowedOrigin)
                    return
                }

                val request = gson.fromJson(jsonObject, McpJsonRpcRequest::class.java)

                val isNotification = request.id == null
                if (isNotification) {
                    PlatformApi.invokeMcp(request)
                    logger.debug("[MCP][OUT][202] notification accepted")
                    sendNoBodyResponse(exchange, 202, allowedOrigin)
                    return
                }

                val response = PlatformApi.invokeMcp(request)
                val toolName = (request.params as? Map<*, *>)?.get("name") as? String
                val preserveNulls = shouldPreserveNulls(request.method, toolName)
                sendJsonResponse(
                    exchange,
                    200,
                    response,
                    includeNulls = preserveNulls && response.error == null,
                    allowedOrigin = allowedOrigin,
                )
            } catch (e: JsonSyntaxException) {
                val errorResponse = McpJsonRpcResponse(
                    error = McpJsonRpcError(
                        code = McpJsonRpc.ErrorCode.ParseError,
                        message = "Invalid JSON format: ${e.message}",
                        data = mapOf("errorCode" to McpErrorCode.INVALID_JSON_RPC),
                    )
                )
                sendJsonResponse(exchange, 400, errorResponse, allowedOrigin = allowedOrigin)
            } catch (e: Throwable) {
                logger.warn("handlePostRequest error", e)
                val errorResponse = McpJsonRpcResponse(
                    error = McpJsonRpcError(
                        code = McpJsonRpc.ErrorCode.InternalError,
                        message = "Error processing request: $e",
                        data = mapOf("errorCode" to McpErrorCode.INTERNAL_ERROR),
                    )
                )
                sendJsonResponse(exchange, 500, errorResponse, allowedOrigin = allowedOrigin)
            }
        }

        private fun sendForbidden(exchange: HttpExchange, message: String) {
            val errorResponse = McpJsonRpcResponse(
                error = McpJsonRpcError(
                    code = McpJsonRpc.ErrorCode.InvalidRequest,
                    message = message,
                    data = mapOf("errorCode" to McpErrorCode.INVALID_JSON_RPC),
                )
            )
            sendJsonResponse(exchange, 403, errorResponse)
        }

        private fun sendMethodNotAllowed(exchange: HttpExchange, allowedOrigin: String?) {
            logger.debug("[MCP] Method Not Allowed: ${exchange.requestMethod} ${exchange.requestURI}, headers=${exchange.requestHeaders}")
            val errorResponse = McpJsonRpcResponse(
                error = McpJsonRpcError(
                    code = McpJsonRpc.ErrorCode.MethodNotFound,
                    message = "Method Not Allowed",
                    data = mapOf("errorCode" to McpErrorCode.METHOD_NOT_SUPPORTED),
                )
            )
            sendJsonResponse(exchange, 405, errorResponse, allowedOrigin = allowedOrigin)
        }

        private fun sendNoBodyResponse(exchange: HttpExchange, statusCode: Int, allowedOrigin: String?) {
            logger.debug("[MCP][OUT][$statusCode] <empty>")
            addCorsHeaders(exchange, allowedOrigin)
            exchange.sendResponseHeaders(statusCode, -1)
        }

        private fun sendJsonResponse(
            exchange: HttpExchange,
            statusCode: Int,
            response: McpJsonRpcResponse,
            includeNulls: Boolean = false,
            allowedOrigin: String? = null,
        ) {
            val responseJson = serializeResponse(response, includeNulls)
            logger.debug("[MCP][OUT][${statusCode}] $responseJson")
            val responseBytes = responseJson.toByteArray(Charsets.UTF_8)

            addCorsHeaders(exchange, allowedOrigin)
            exchange.responseHeaders.add(HEADER_CONTENT_TYPE, "application/json")
            exchange.sendResponseHeaders(statusCode, responseBytes.size.toLong())
            exchange.responseBody.use { os ->
                os.write(responseBytes)
            }
        }

        private fun isHostAllowed(exchange: HttpExchange): Boolean {
            val hostHeaders = exchange.requestHeaders[HEADER_HOST] ?: return true
            if (hostHeaders.isEmpty()) {
                return true
            }
            if (hostHeaders.size != 1) {
                return false
            }
            return isAllowedHost(hostHeaders[0])
        }

        private fun validateOrigin(exchange: HttpExchange): OriginCheckResult {
            val originHeaders = exchange.requestHeaders[HEADER_ORIGIN] ?: return OriginCheckResult(allowed = true)
            if (originHeaders.isEmpty()) {
                return OriginCheckResult(allowed = true)
            }
            if (originHeaders.size != 1) {
                return OriginCheckResult(allowed = false)
            }
            val origin = originHeaders[0]
            return if (isAllowedOrigin(origin)) {
                OriginCheckResult(allowed = true, validatedOrigin = origin)
            } else {
                OriginCheckResult(allowed = false)
            }
        }

        private fun isAllowedOrigin(origin: String): Boolean {
            val schemeEnd = origin.indexOf("://")
            if (schemeEnd <= 0) {
                return false
            }
            val scheme = origin.substring(0, schemeEnd).lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                return false
            }
            val authority = origin.substring(schemeEnd + 3)
            return isAllowedHost(authority)
        }

        private fun isAllowedHost(host: String): Boolean {
            if (host.isEmpty()) {
                return false
            }
            if (host.startsWith("[")) {
                if (host == "[::1]") {
                    return true
                }
                if (host.startsWith("[::1]:")) {
                    return isValidPort(host.substring("[::1]:".length))
                }
                return false
            }
            val colonIndex = host.indexOf(':')
            val hostname = if (colonIndex == -1) {
                host
            } else {
                if (host.indexOf(':', colonIndex + 1) != -1) {
                    return false
                }
                if (!isValidPort(host.substring(colonIndex + 1))) {
                    return false
                }
                host.substring(0, colonIndex)
            }
            val normalizedHost = hostname.lowercase(Locale.ROOT)
            return normalizedHost == "localhost" || normalizedHost == "127.0.0.1"
        }

        private fun isValidPort(portStr: String): Boolean {
            if (portStr.isEmpty() || portStr.length > 5 || portStr[0] == '0' || !portStr.all { it in '0'..'9' }) {
                return false
            }
            val port = portStr.toIntOrNull() ?: return false
            return port in 1..65535
        }
    }

    internal fun shouldPreserveNulls(method: String?, toolName: String?): Boolean {
        return method == McpJsonRpc.Method.ToolsCall &&
            (toolName == McpToolActionRegistry.ToolNames.SETTINGS ||
                toolName == McpToolActionRegistry.ToolNames.EXEC)
    }

    internal fun serializeResponse(response: McpJsonRpcResponse, includeNulls: Boolean): String {
        return (if (includeNulls) settingsGson else gson).toJson(response)
    }

    internal fun redactRequestForLog(jsonObject: JsonObject, rawBody: String): String {
        val paramsForLog = jsonObject["params"]?.takeIf { it.isJsonObject }?.asJsonObject
        val toolName = paramsForLog?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
        return when (toolName) {
            McpToolActionRegistry.ToolNames.SETTINGS -> {
                val logged = jsonObject.deepCopy()
                logged.getAsJsonObject("params")["arguments"]
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?.remove("value")
                logged.toString()
            }
            McpToolActionRegistry.ToolNames.RUN_CONFIG -> {
                val logged = jsonObject.deepCopy()
                val configObj = logged.getAsJsonObject("params")["arguments"]
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?.get("config")
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject
                if (configObj != null) {
                    for (key in configObj.keySet().toList()) {
                        val normalized = key.lowercase(Locale.ROOT).replace("_", "").replace("-", "")
                        if (LOG_SENSITIVE_KEYS.any(normalized::contains)) {
                            configObj.addProperty(key, "[REDACTED]")
                        }
                    }
                }
                logged.toString()
            }
            else -> rawBody
        }
    }
}
