package com.sickworm.intellij.jugg.ai.mcp

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApi
import com.sickworm.intellij.jugg.ai.mcp.actions.McpToolActionRegistry
import com.sickworm.intellij.jugg.mock.SettingsFileRule
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class McpLocalServerTest {

    companion object {
        init {
            PlatformApi.impl = IdeaPlatformApi()
        }
    }

    @get:Rule
    val settingsFileRule = SettingsFileRule()

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    private val initializePayload = """
        {
          "jsonrpc": "2.0",
          "id": 100,
          "method": "initialize",
          "params": {
            "protocolVersion": "2025-06-18",
            "capabilities": {},
            "clientInfo": {"name": "test-client", "version": "1.0.0"}
          }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        System.clearProperty("jugg.mcp.port.range")
        PlatformApi.impl = IdeaPlatformApi()
        if (McpLocalServer.isRunning()) {
            McpLocalServer.stop()
        }
    }

    @After
    fun tearDown() {
        System.clearProperty("jugg.mcp.port.range")
        PlatformApi.impl = IdeaPlatformApi()
        if (McpLocalServer.isRunning()) {
            McpLocalServer.stop()
        }
    }

    @Test
    fun testServerStartAndStop() {
        Assert.assertFalse(McpLocalServer.isRunning())
        McpLocalServer.start()
        Assert.assertTrue(McpLocalServer.isRunning())
        Assert.assertTrue(McpLocalServer.getPort() in 12320..12329)
    }

    @Test
    fun testAnyHttpRequestRefreshesExternalActivity() {
        val activityCount = AtomicInteger()
        McpLocalServer.start { activityCount.incrementAndGet() }

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .get()
            .build()
        client.newCall(request).execute().close()

        Assert.assertEquals(1, activityCount.get())
    }

    @Test
    fun testToolsListRequest() {
        McpLocalServer.start()
        doInitialize()
        val requestJson = """
            {
              "jsonrpc": "2.0",
              "id": 1,
              "method": "tools/list",
              "params": {}
            }
        """.trimIndent()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post(requestJson.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
            val resultJson = gson.toJsonTree(rpcResponse.result).asJsonObject
            val tools = resultJson.getAsJsonArray("tools")
            val names = tools.mapNotNull { item ->
                val nameElement = item.asJsonObject.get("name")
                if (nameElement == null || nameElement.isJsonNull) {
                    null
                } else {
                    nameElement.asString
                }
            }
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.LIST_PROJECTS))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.RESTART))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.COMPILE))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.DEPLOY))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.REINSTALL))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.GRADLE_BUILD))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.GET_COMPILE_STATUS))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.REMOTE_COMMAND))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.DEVICES))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.LAYOUT_DUMP))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.ACTIVITY_STACK))
            Assert.assertTrue(names.contains(McpToolActionRegistry.ToolNames.TAP))
        }
    }

    @Test
    fun testToolsListWithoutInitialize() {
        McpLocalServer.start()
        val requestJson = """
            {
              "jsonrpc": "2.0",
              "id": 10,
              "method": "tools/list",
              "params": {}
            }
        """.trimIndent()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post(requestJson.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }
    }

    @Test
    fun testToolsCallMissingProjectDir() {
        McpLocalServer.start()
        doInitialize()
        val requestJson = """
            {
              "jsonrpc": "2.0",
              "id": 2,
              "method": "tools/call",
              "params": {
                "name": "${McpToolActionRegistry.ToolNames.RESTART}",
                "arguments": {}
              }
            }
        """.trimIndent()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post(requestJson.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
            val resultJson = gson.toJsonTree(rpcResponse.result).asJsonObject
            if (resultJson.has("isError")) {
                Assert.assertEquals(true, resultJson.get("isError").asBoolean)
                val structured = resultJson.getAsJsonObject("structuredContent")
                Assert.assertEquals("ERROR", structured.get("status").asString)
                Assert.assertEquals("INVALID_PARAMS", structured.get("errorCode").asString)
            } else {
                Assert.assertEquals("ERROR", resultJson.get("status").asString)
                Assert.assertEquals("INVALID_PARAMS", resultJson.get("errorCode").asString)
            }
        }
    }

    /**
     * Verifies that list-projects does NOT require projectDir and returns OK,
     * ensuring the whitelist in IdeaMcpRuntime bypasses the projectDir guard correctly.
     */
    @Test
    fun testListProjectsNoProjectDirRequired() {
        McpLocalServer.start()
        doInitialize()
        val requestJson = """
            {
              "jsonrpc": "2.0",
              "id": 3,
              "method": "tools/call",
              "params": {
                "name": "${McpToolActionRegistry.ToolNames.LIST_PROJECTS}",
                "arguments": {}
              }
            }
        """.trimIndent()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post(requestJson.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
            val resultJson = gson.toJsonTree(rpcResponse.result).asJsonObject
            val structured = resultJson.getAsJsonObject("structuredContent")
            // list-projects must succeed without projectDir (whitelist bypass)
            Assert.assertEquals("OK", structured.get("status").asString)
        }
    }

    @Test
    fun testGetEndpointMethodNotAllowed() {
        McpLocalServer.start()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(405, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNotNull(rpcResponse.error)
            Assert.assertEquals(McpJsonRpc.ErrorCode.MethodNotFound, rpcResponse.error?.code)
        }
    }

    @Test
    fun testNotificationReturns202() {
        McpLocalServer.start()
        doInitialize()

        val notificationJson = """
            {
              "jsonrpc": "2.0",
              "method": "notifications/initialized",
              "params": {}
            }
        """.trimIndent()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post(notificationJson.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(202, response.code)
            Assert.assertTrue((response.body?.string().orEmpty()).isEmpty())
        }
    }

    @Test
    fun testInvalidJson() {
        McpLocalServer.start()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("{invalid json}".toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(400, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNotNull(rpcResponse.error)
            Assert.assertEquals(McpJsonRpc.ErrorCode.ParseError, rpcResponse.error?.code)
        }
    }

    @Test
    fun testUnsupportedHttpMethod() {
        McpLocalServer.start()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .put("".toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(405, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNotNull(rpcResponse.error)
            Assert.assertEquals(McpJsonRpc.ErrorCode.MethodNotFound, rpcResponse.error?.code)
        }
    }

    @Test
    fun testPromptsAndResourcesList() {
        McpLocalServer.start()
        doInitialize()

        val promptsRequest = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""
                {"jsonrpc":"2.0","id":30,"method":"prompts/list","params":{}}
            """.trimIndent().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(promptsRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val body = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(body, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }

        val resourcesRequest = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""
                {"jsonrpc":"2.0","id":31,"method":"resources/list","params":{}}
            """.trimIndent().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(resourcesRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val body = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(body, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }
    }

    @Test
    fun testUnsupportedProtocolVersion() {
        McpLocalServer.start()
        val requestJson = """
            {
              "jsonrpc": "2.0",
              "id": 88,
              "method": "initialize",
              "params": {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "test-client", "version": "1.0.0"}
              }
            }
        """.trimIndent()

        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .addHeader("MCP-Protocol-Version", "2099-01-01")
            .post(requestJson.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(400, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNotNull(rpcResponse.error)
            Assert.assertEquals(McpJsonRpc.ErrorCode.InvalidRequest, rpcResponse.error?.code)
        }
    }

    @Test
    fun testSettingsSuccessResponseOmitsEnvelopeErrorAndNullErrorCodeWhilePreservingNullSettingValues() {
        PlatformApi.impl = object : IPlatformApi by IdeaPlatformApi() {
            override fun getRuntimeInfo(): RuntimeInfo = RuntimeInfo("idea", "test", "test-ide", "test-build")
        }
        McpLocalServer.start()
        doInitialize()

        val getRequest = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""
                {
                  "jsonrpc": "2.0",
                  "id": 40,
                  "method": "tools/call",
                  "params": {
                    "name": "${McpToolActionRegistry.ToolNames.SETTINGS}",
                    "arguments": {
                      "action": "get",
                      "key": "serverUrl"
                    }
                  }
                }
            """.trimIndent().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(getRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val root = JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
            Assert.assertTrue("JSON-RPC success response must include result", root.has("result"))
            Assert.assertFalse("JSON-RPC success response must not include error member", root.has("error"))
            val result = root.getAsJsonObject("result")
            Assert.assertFalse(result.get("isError").asBoolean)
            val structured = result.getAsJsonObject("structuredContent")
            Assert.assertEquals(McpToolStatus.OK, structured.get("status").asString)
            Assert.assertFalse("structuredContent must not emit null errorCode on success", structured.has("errorCode"))
            val data = structured.getAsJsonObject("data")
            Assert.assertTrue("settings data must preserve explicit null value", data.has("value") && data.get("value").isJsonNull)
        }

        val setRequest = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""
                {
                  "jsonrpc": "2.0",
                  "id": 41,
                  "method": "tools/call",
                  "params": {
                    "name": "${McpToolActionRegistry.ToolNames.SETTINGS}",
                    "arguments": {
                      "action": "set",
                      "key": "serverUrl",
                      "value": "https://example.com",
                      "confirm": true
                    }
                  }
                }
            """.trimIndent().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(setRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val root = JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
            Assert.assertTrue("JSON-RPC success response must include result", root.has("result"))
            Assert.assertFalse("JSON-RPC success response must not include error member", root.has("error"))
            val structured = root.getAsJsonObject("result").getAsJsonObject("structuredContent")
            Assert.assertFalse("structuredContent must not emit null errorCode on success", structured.has("errorCode"))
            val data = structured.getAsJsonObject("data")
            Assert.assertTrue("settings set data must preserve explicit null previousValue", data.has("previousValue") && data.get("previousValue").isJsonNull)
            Assert.assertEquals("https://example.com", data.get("value").asString)
        }

        val toolErrorRequest = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""
                {
                  "jsonrpc": "2.0",
                  "id": 42,
                  "method": "tools/call",
                  "params": {
                    "name": "${McpToolActionRegistry.ToolNames.SETTINGS}",
                    "arguments": {
                      "action": "get",
                      "key": "unknownSettingKey"
                    }
                  }
                }
            """.trimIndent().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(toolErrorRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val root = JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
            Assert.assertTrue("JSON-RPC tool error response must include result", root.has("result"))
            Assert.assertFalse("JSON-RPC tool error response must not include error member", root.has("error"))
            val result = root.getAsJsonObject("result")
            Assert.assertTrue(result.get("isError").asBoolean)
            val structured = result.getAsJsonObject("structuredContent")
            Assert.assertEquals(McpToolStatus.ERROR, structured.get("status").asString)
            Assert.assertEquals(McpErrorCode.INVALID_PARAMS, structured.get("errorCode").asString)
        }
    }

    @Test
    fun testSettingsJsonRpcErrorResponseOmitsEnvelopeResult() {
        McpLocalServer.start()

        val invalidVersionRequest = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""
                {
                  "jsonrpc": "1.0",
                  "id": 43,
                  "method": "tools/call",
                  "params": {
                    "name": "${McpToolActionRegistry.ToolNames.SETTINGS}",
                    "arguments": {
                      "action": "get",
                      "key": "serverUrl"
                    }
                  }
                }
            """.trimIndent().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(invalidVersionRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val root = JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
            Assert.assertTrue("JSON-RPC error response must include error member", root.has("error"))
            Assert.assertFalse("JSON-RPC error response must not include result member", root.has("result"))
            Assert.assertEquals(McpJsonRpc.ErrorCode.InvalidRequest, root.getAsJsonObject("error").get("code").asInt)
        }
    }

    @Test
    fun testServerBindsOnlyToLoopback() {
        McpLocalServer.start()
        val port = McpLocalServer.getPort()
        val boundAddress = McpLocalServer.getAddress()?.address
        Assert.assertNotNull(boundAddress)
        Assert.assertFalse("Server must not bind wildcard address", boundAddress!!.isAnyLocalAddress)
        Assert.assertTrue("Server must bind loopback address", boundAddress.isLoopbackAddress)
        Assert.assertTrue("Primary server socket must explicitly bind IPv4 loopback", boundAddress is Inet4Address)
        Assert.assertEquals("127.0.0.1", boundAddress.hostAddress)

        val pingRequest = Request.Builder()
            .url("http://127.0.0.1:$port/jugg-mcp")
            .post("""{"jsonrpc":"2.0","id":101,"method":"ping","params":{}}""".toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(pingRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
        }

        val nonLoopbackAddress = findNonLoopbackIpv4Address()
        if (nonLoopbackAddress != null) {
            // If the server bound wildcard 0.0.0.0, binding the same port on a non-loopback interface fails with BindException.
            ServerSocket().use { probeSocket ->
                probeSocket.reuseAddress = false
                probeSocket.bind(InetSocketAddress(nonLoopbackAddress, port))
            }
        }

        val nonLoopbackIpv6Address = findNonLoopbackIpv6Address()
        if (nonLoopbackIpv6Address != null) {
            // If the server bound wildcard ::, binding the same port on a non-loopback IPv6 interface fails with BindException.
            ServerSocket().use { probeSocket ->
                probeSocket.reuseAddress = false
                probeSocket.bind(InetSocketAddress(nonLoopbackIpv6Address, port))
            }
        }
    }

    @Test
    fun testServesBothIpv4AndIpv6LoopbackWithOriginAndHostGuards() {
        Assume.assumeTrue("IPv6 loopback is not available on this host", isIpv6LoopbackSupported())

        val activityCount = AtomicInteger()
        val invokeCount = AtomicInteger()
        val delegate = IdeaPlatformApi()
        PlatformApi.impl = object : IPlatformApi by delegate {
            override fun invokeMcp(request: McpJsonRpcRequest): McpJsonRpcResponse {
                invokeCount.incrementAndGet()
                return delegate.invokeMcp(request)
            }
        }

        McpLocalServer.start { activityCount.incrementAndGet() }
        val port = McpLocalServer.getPort()
        val pingBody = """{"jsonrpc":"2.0","id":204,"method":"ping","params":{}}"""

        // Valid IPv4 loopback request
        val ipv4Request = Request.Builder()
            .url("http://127.0.0.1:$port/jugg-mcp")
            .header("Host", "127.0.0.1:$port")
            .post(pingBody.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(ipv4Request).execute().use { response ->
            Assert.assertEquals(200, response.code)
            Assert.assertNull(response.header("Access-Control-Allow-Origin"))
            val rpcResponse = gson.fromJson(response.body?.string().orEmpty(), McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }

        // Valid IPv6 loopback request with Host: [::1]:<port> and no Origin
        val ipv6NoOriginRequest = Request.Builder()
            .url("http://[::1]:$port/jugg-mcp")
            .header("Host", "[::1]:$port")
            .post(pingBody.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(ipv6NoOriginRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            Assert.assertNull(response.header("Access-Control-Allow-Origin"))
            val rpcResponse = gson.fromJson(response.body?.string().orEmpty(), McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }

        // Valid IPv6 loopback request with Host: localhost:<port> and Origin: http://[::1]:3000
        val ipv6LoopbackOrigin = "http://[::1]:3000"
        val ipv6WithOriginRequest = Request.Builder()
            .url("http://[::1]:$port/jugg-mcp")
            .header("Host", "localhost:$port")
            .header("Origin", ipv6LoopbackOrigin)
            .post(pingBody.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(ipv6WithOriginRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            Assert.assertEquals(ipv6LoopbackOrigin, response.header("Access-Control-Allow-Origin"))
            Assert.assertEquals("Origin", response.header("Vary"))
            val rpcResponse = gson.fromJson(response.body?.string().orEmpty(), McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }

        // Valid IPv6 CORS preflight OPTIONS request
        val ipv6OptionsRequest = Request.Builder()
            .url("http://[::1]:$port/jugg-mcp")
            .header("Host", "[::1]:$port")
            .header("Origin", ipv6LoopbackOrigin)
            .method("OPTIONS", null)
            .build()
        client.newCall(ipv6OptionsRequest).execute().use { response ->
            Assert.assertEquals(204, response.code)
            Assert.assertEquals(ipv6LoopbackOrigin, response.header("Access-Control-Allow-Origin"))
            Assert.assertEquals("OPTIONS, POST", response.header("Allow"))
            Assert.assertEquals("Origin", response.header("Vary"))
        }

        Assert.assertEquals(4, activityCount.get())
        Assert.assertEquals(3, invokeCount.get())

        // Forbidden Origin and Host over IPv6 must still be rejected with 403 before activity/MCP dispatch
        val forbiddenIpv6Requests = listOf(
            Request.Builder()
                .url("http://[::1]:$port/jugg-mcp")
                .header("Origin", "https://evil.example")
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build(),
            Request.Builder()
                .url("http://[::1]:$port/jugg-mcp")
                .header("Origin", "https://evil.example")
                .method("OPTIONS", null)
                .build(),
            Request.Builder()
                .url("http://[::1]:$port/jugg-mcp")
                .header("Host", "evil.example:$port")
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build(),
            Request.Builder()
                .url("http://[::1]:$port/jugg-mcp")
                .header("Host", "[::]:$port")
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build(),
        )

        for (forbiddenRequest in forbiddenIpv6Requests) {
            client.newCall(forbiddenRequest).execute().use { response ->
                Assert.assertEquals(403, response.code)
                Assert.assertNull(response.header("Access-Control-Allow-Origin"))
            }
        }

        Assert.assertEquals("Forbidden IPv6 requests must not refresh activity", 4, activityCount.get())
        Assert.assertEquals("Forbidden IPv6 requests must not invoke MCP", 3, invokeCount.get())
    }

    @Test
    fun testStopReleasesBothIpv4AndIpv6LoopbackPorts() {
        Assume.assumeTrue("IPv6 loopback is not available on this host", isIpv6LoopbackSupported())

        McpLocalServer.start()
        val port = McpLocalServer.getPort()
        val pingBody = """{"jsonrpc":"2.0","id":205,"method":"ping","params":{}}"""

        // Confirm both listeners are active before stop()
        for (url in listOf("http://127.0.0.1:$port/jugg-mcp", "http://[::1]:$port/jugg-mcp")) {
            val request = Request.Builder()
                .url(url)
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                Assert.assertEquals("Expected 200 from $url before stop()", 200, response.code)
            }
        }

        McpLocalServer.stop()
        Assert.assertFalse(McpLocalServer.isRunning())
        Assert.assertNull(McpLocalServer.getAddress())

        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val ipv6Loopback = ipv6LoopbackAddress()

        // Confirm neither loopback listener accepts connections after stop()
        assertPortRefused(ipv4Loopback, port)
        assertPortRefused(ipv6Loopback, port)

        // Confirm both loopback ports are released and immediately re-bindable (reuseAddress allows re-binding over TIME_WAIT)
        ServerSocket().use { ipv4Socket ->
            ipv4Socket.reuseAddress = true
            ipv4Socket.bind(InetSocketAddress(ipv4Loopback, port))
            ServerSocket().use { ipv6Socket ->
                ipv6Socket.reuseAddress = true
                ipv6Socket.bind(InetSocketAddress(ipv6Loopback, port))
            }
        }

        // Confirm restart works cleanly on both IPv4 and IPv6 loopback after stop()
        McpLocalServer.start()
        val restartedPort = McpLocalServer.getPort()
        for (url in listOf("http://127.0.0.1:$restartedPort/jugg-mcp", "http://[::1]:$restartedPort/jugg-mcp")) {
            val request = Request.Builder()
                .url(url)
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                Assert.assertEquals("Expected 200 from $url after restart", 200, response.code)
            }
        }
    }

    @Test
    fun testSkipsPortOccupiedOnlyOnIpv6Loopback() {
        Assume.assumeTrue("IPv6 loopback is not available on this host", isIpv6LoopbackSupported())

        McpLocalServer.start()
        val preferredPort = McpLocalServer.getPort()
        McpLocalServer.stop()
        Assume.assumeTrue("Need at least one spare port above $preferredPort", preferredPort < 12329)

        ServerSocket().use { ipv6Blocker ->
            ipv6Blocker.reuseAddress = true
            ipv6Blocker.bind(InetSocketAddress(ipv6LoopbackAddress(), preferredPort))

            McpLocalServer.start()
            Assert.assertTrue(McpLocalServer.isRunning())
            val selectedPort = McpLocalServer.getPort()
            Assert.assertNotEquals(
                "Server must skip port occupied on IPv6 loopback to avoid split-brain localhost routing",
                preferredPort,
                selectedPort,
            )

            val pingBody = """{"jsonrpc":"2.0","id":206,"method":"ping","params":{}}"""
            for (url in listOf("http://127.0.0.1:$selectedPort/jugg-mcp", "http://[::1]:$selectedPort/jugg-mcp")) {
                val request = Request.Builder()
                    .url(url)
                    .post(pingBody.toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    Assert.assertEquals("Expected 200 from $url on fallback port $selectedPort", 200, response.code)
                }
            }
        }
    }

    @Test
    fun testRejectsNonLoopbackOriginWithoutInvokingMcp() {
        val invokeCount = AtomicInteger()
        val delegate = IdeaPlatformApi()
        PlatformApi.impl = object : IPlatformApi by delegate {
            override fun invokeMcp(request: McpJsonRpcRequest): McpJsonRpcResponse {
                invokeCount.incrementAndGet()
                return delegate.invokeMcp(request)
            }
        }

        McpLocalServer.start()
        val port = McpLocalServer.getPort()
        val pingBody = """{"jsonrpc":"2.0","id":201,"method":"ping","params":{}}"""
        val forbiddenOrigins = listOf(
            "https://evil.example",
            "null",
            "http://localhost.evil.example",
            "http://127.0.0.1.evil.example",
            "http://evil.localhost:6274",
            "http://evil.example@localhost:6274",
            "http://localhost:6274/path",
            "file://localhost",
            "",
        )

        for (origin in forbiddenOrigins) {
            val postRequest = Request.Builder()
                .url("http://127.0.0.1:$port/jugg-mcp")
                .header("Origin", origin)
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(postRequest).execute().use { response ->
                Assert.assertEquals("POST with Origin '$origin' must be rejected", 403, response.code)
                Assert.assertNull(
                    "POST with Origin '$origin' must not emit Access-Control-Allow-Origin",
                    response.header("Access-Control-Allow-Origin"),
                )
            }

            val optionsRequest = Request.Builder()
                .url("http://127.0.0.1:$port/jugg-mcp")
                .header("Origin", origin)
                .method("OPTIONS", null)
                .build()
            client.newCall(optionsRequest).execute().use { response ->
                Assert.assertEquals("OPTIONS with Origin '$origin' must be rejected", 403, response.code)
                Assert.assertNull(
                    "OPTIONS with Origin '$origin' must not emit Access-Control-Allow-Origin",
                    response.header("Access-Control-Allow-Origin"),
                )
            }
        }

        val duplicateOriginRequest = Request.Builder()
            .url("http://127.0.0.1:$port/jugg-mcp")
            .addHeader("Origin", "http://localhost:6274")
            .addHeader("Origin", "https://evil.example")
            .post(pingBody.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(duplicateOriginRequest).execute().use { response ->
            Assert.assertEquals(403, response.code)
            Assert.assertNull(response.header("Access-Control-Allow-Origin"))
        }

        Assert.assertEquals("Forbidden origins must be rejected before invoking MCP", 0, invokeCount.get())
    }

    @Test
    fun testRejectsNonLoopbackHostWithoutInvokingMcp() {
        val invokeCount = AtomicInteger()
        val delegate = IdeaPlatformApi()
        PlatformApi.impl = object : IPlatformApi by delegate {
            override fun invokeMcp(request: McpJsonRpcRequest): McpJsonRpcResponse {
                invokeCount.incrementAndGet()
                return delegate.invokeMcp(request)
            }
        }

        McpLocalServer.start()
        val port = McpLocalServer.getPort()
        val pingBody = """{"jsonrpc":"2.0","id":202,"method":"ping","params":{}}"""
        val forbiddenHosts = listOf(
            "evil.example:$port",
            "localhost.evil.example:$port",
            "127.0.0.1.evil.example:$port",
            "192.168.1.10:$port",
            "evil.localhost:$port",
            "localhost:0",
            "localhost:99999",
        )

        for (host in forbiddenHosts) {
            val postRequest = Request.Builder()
                .url("http://127.0.0.1:$port/jugg-mcp")
                .header("Host", host)
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(postRequest).execute().use { response ->
                Assert.assertEquals("POST with Host '$host' must be rejected", 403, response.code)
                Assert.assertNull(response.header("Access-Control-Allow-Origin"))
            }
        }

        val rebindWithLoopbackOrigin = Request.Builder()
            .url("http://127.0.0.1:$port/jugg-mcp")
            .header("Host", "evil.example:$port")
            .header("Origin", "http://localhost:6274")
            .post(pingBody.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(rebindWithLoopbackOrigin).execute().use { response ->
            Assert.assertEquals(403, response.code)
            Assert.assertNull(response.header("Access-Control-Allow-Origin"))
        }

        Assert.assertEquals("Forbidden hosts must be rejected before invoking MCP", 0, invokeCount.get())
    }

    @Test
    fun testAllowsLocalRequestsWithoutOriginAndReflectsOnlyValidatedLoopbackOrigins() {
        McpLocalServer.start()
        val port = McpLocalServer.getPort()
        val pingBody = """{"jsonrpc":"2.0","id":203,"method":"ping","params":{}}"""

        for (host in listOf("127.0.0.1", "localhost")) {
            val request = Request.Builder()
                .url("http://$host:$port/jugg-mcp")
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                Assert.assertEquals(200, response.code)
                Assert.assertNull(
                    "Requests without Origin must not receive wildcard CORS headers",
                    response.header("Access-Control-Allow-Origin"),
                )
                val rpcResponse = gson.fromJson(response.body?.string().orEmpty(), McpJsonRpcResponse::class.java)
                Assert.assertNull(rpcResponse.error)
            }
        }

        val ipv6HostRequest = Request.Builder()
            .url("http://127.0.0.1:$port/jugg-mcp")
            .header("Host", "[::1]:$port")
            .post(pingBody.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(ipv6HostRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
            Assert.assertNull(response.header("Access-Control-Allow-Origin"))
        }

        val allowedOrigins = listOf(
            "http://127.0.0.1:6274",
            "http://localhost:6274",
            "https://localhost:8443",
            "http://[::1]:6274",
            "http://localhost",
        )
        for (origin in allowedOrigins) {
            val postRequest = Request.Builder()
                .url("http://127.0.0.1:$port/jugg-mcp")
                .header("Origin", origin)
                .post(pingBody.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(postRequest).execute().use { response ->
                Assert.assertEquals("POST with loopback Origin '$origin' must succeed", 200, response.code)
                Assert.assertEquals(origin, response.header("Access-Control-Allow-Origin"))
                Assert.assertEquals("Origin", response.header("Vary"))
            }

            val optionsRequest = Request.Builder()
                .url("http://127.0.0.1:$port/jugg-mcp")
                .header("Origin", origin)
                .method("OPTIONS", null)
                .build()
            client.newCall(optionsRequest).execute().use { response ->
                Assert.assertEquals("OPTIONS with loopback Origin '$origin' must succeed", 204, response.code)
                Assert.assertEquals(origin, response.header("Access-Control-Allow-Origin"))
                Assert.assertEquals("OPTIONS, POST", response.header("Allow"))
                Assert.assertEquals("Origin", response.header("Vary"))
            }
        }
    }

    private fun findNonLoopbackIpv4Address(): InetAddress? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            if (!networkInterface.isUp || networkInterface.isLoopback) {
                continue
            }
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    return address
                }
            }
        }
        return null
    }

    private fun findNonLoopbackIpv6Address(): InetAddress? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            if (!networkInterface.isUp || networkInterface.isLoopback) {
                continue
            }
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet6Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                    return address
                }
            }
        }
        return null
    }

    private fun ipv6LoopbackAddress(): InetAddress {
        return InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1))
    }

    private fun isIpv6LoopbackSupported(): Boolean {
        return try {
            ServerSocket().use { socket ->
                socket.bind(InetSocketAddress(ipv6LoopbackAddress(), 0))
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun assertPortRefused(address: InetAddress, port: Int) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), 500)
            }
            Assert.fail("Expected connection to ${address.hostAddress}:$port to fail after stop()")
        } catch (_: IOException) {
            // Expected once listener is stopped
        }
    }

    @Test
    fun testCustomPortRangeAndSinglePortBinding() {
        val freePort = ServerSocket(0, 0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }

        // Single-port override binds the exact requested port.
        System.setProperty("jugg.mcp.port.range", freePort.toString())
        McpLocalServer.start()
        Assert.assertTrue(McpLocalServer.isRunning())
        Assert.assertEquals(freePort, McpLocalServer.getPort())
        McpLocalServer.stop()

        // Inclusive range override binds inside the configured range and serves ping.
        val rangeEnd = minOf(freePort + 2, 65535)
        System.setProperty("jugg.mcp.port.range", "$freePort-$rangeEnd")
        McpLocalServer.start()
        Assert.assertTrue(McpLocalServer.isRunning())
        Assert.assertTrue(
            "Bound port ${McpLocalServer.getPort()} must be inside $freePort..$rangeEnd",
            McpLocalServer.getPort() in freePort..rangeEnd,
        )
        val pingRequest = Request.Builder()
            .url("http://127.0.0.1:${McpLocalServer.getPort()}/jugg-mcp")
            .post("""{"jsonrpc":"2.0","id":301,"method":"ping","params":{}}""".toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(pingRequest).execute().use { response ->
            Assert.assertEquals(200, response.code)
        }
    }

    @Test
    fun testMalformedPortRangeFailsFastWithoutBinding() {
        val malformedValues = listOf("abc", "0", "65536", "13329-13320", "13320-13325-13329", "-13320", "13320-")
        for (value in malformedValues) {
            System.setProperty("jugg.mcp.port.range", value)
            try {
                McpLocalServer.start()
                Assert.fail("Expected IllegalArgumentException for malformed jugg.mcp.port.range='$value'")
            } catch (_: IllegalArgumentException) {
                Assert.assertFalse("Server must not start on malformed port range '$value'", McpLocalServer.isRunning())
            }
        }
    }

    private fun doInitialize() {
        val request = Request.Builder()
            .url("http://localhost:${McpLocalServer.getPort()}/jugg-mcp")
            .post(initializePayload.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            Assert.assertEquals(200, response.code)
            val responseBody = response.body?.string().orEmpty()
            val rpcResponse = gson.fromJson(responseBody, McpJsonRpcResponse::class.java)
            Assert.assertNull(rpcResponse.error)
        }
    }
}
