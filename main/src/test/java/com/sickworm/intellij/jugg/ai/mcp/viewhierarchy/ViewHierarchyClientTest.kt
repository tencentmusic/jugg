package com.sickworm.intellij.jugg.ai.mcp.viewhierarchy

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import org.junit.Assert
import org.junit.Test
import java.io.File

class ViewHierarchyClientTest {

    @Test
    fun testCompactVirtualIdsRoundTripThroughExistingRuntimeSelectors() {
        val data = jsonObject("""{"className":"View","resourceId":"_vir_id_1","density":2,
            "matchCount":1,"x":10,"y":10,"result":"PASS","values":[],
            "matchedElement":{"resourceId":"_vir_id_1","bounds":[0,0,20,20],"centerX":10,"centerY":10},
            "elements":[{"resourceId":"_vir_id_1","bounds":[0,0,20,20],"centerX":10,"centerY":10}]}""")
        val client = StubViewHierarchyClient(FakeDeviceAdb(emptyMap()), "com.example.app", listOf("jugg_vh"),
            mapOf("jugg_vh" to ViewHierarchyResponse("ok", null, data, "1.2")))
        client.dumpLayout("_vid_1")
        Assert.assertEquals("_vir_id_1", client.requests.last().params["rootLayout"])
        val found = client.findElements("_vid_literal", "_vid_1", null, null, true, 10)
        Assert.assertEquals("_vir_id_1", client.requests.last().params["resourceId"])
        Assert.assertEquals("_vid_literal", client.requests.last().params["text"])
        Assert.assertEquals("_vid_1", found?.matches?.single()?.resourceId)
        val tapped = client.findAndTap(null, "_vid_1", null, null) as FindAndTapResult.Success
        Assert.assertEquals("_vir_id_1", client.requests.last().params["resourceId"])
        Assert.assertEquals("_vid_1", tapped.matchedElement.resourceId)
        client.findAndLongPress(null, "_vid_1", null, null, 500)
        Assert.assertEquals("_vir_id_1", client.requests.last().params["resourceId"])
        val inspected = client.evalView(null, "_vid_1", null, null, listOf("getText()"))
        Assert.assertEquals("_vir_id_1", (client.requests.last().params["target"] as Map<*, *>)["resourceId"])
        Assert.assertEquals("_vid_1", inspected?.resourceId)
        client.verify(mapOf("target" to mapOf("resourceId" to "_vid_1"),
            "target2" to mapOf("resourceId" to "_vid_2")))
        Assert.assertEquals("_vir_id_2", (client.requests.last().params["target2"] as Map<*, *>)["resourceId"])
        client.findElements(null, "_vir_id_1", null, null, true, 10)
        Assert.assertEquals("_vir_id_1", client.requests.last().params["resourceId"])
        client.findElements(null, "real_id", null, null, true, 10)
        Assert.assertEquals("real_id", client.requests.last().params["resourceId"])
    }

    @Test
    fun testIncompleteCaptureDoesNotBecomeTapTargetNotFound() {
        val client = StubViewHierarchyClient(
            FakeDeviceAdb(emptyMap()), "com.example.app", listOf("jugg_vh"),
            mapOf("jugg_vh" to ViewHierarchyResponse(
                "error", "UI_HIERARCHY_INCOMPLETE: Compose tooling unavailable",
                jsonObject("""{"matchCount":0,"elements":[],"warnings":["Compose tooling unavailable"]}"""),
            )),
        )
        val result = client.findAndTap("Missing", null, null, null)
        Assert.assertTrue(result is FindAndTapResult.Failure)
    }

    @Test
    fun testResolveSocketCandidatesPreferMainProcessAndKeepAllPids() {
        val adb = FakeDeviceAdb(
            shellOutputs = mapOf(
                "pidof com.example.app 2>/dev/null" to "111 222",
                "ps | grep \"com.example.app\"" to """
                    u0_a123      111   100  0  0 ?  00:00:00 com.example.app:worker
                    u0_a123      222   100  0  0 ?  00:00:00 com.example.app
                """.trimIndent(),
            ),
        )
        val client = StubViewHierarchyClient(adb, "com.example.app")

        val sockets = client.socketCandidates()

        Assert.assertEquals(listOf("jugg_vh_222", "jugg_vh_111", "jugg_vh"), sockets)
    }

    @Test
    fun testResolveSocketCandidatesFallbackToPsIgnoresPrefixCollisionPackages() {
        val adb = FakeDeviceAdb(
            shellOutputs = mapOf(
                "pidof com.example.app 2>/dev/null" to "",
                "ps | grep \"com.example.app\"" to """
                    u0_a123      123   100  0  0 ?  00:00:00 com.example.app.debug
                    u0_a123      345   100  0  0 ?  00:00:00 com.example.app
                    u0_a123      456   100  0  0 ?  00:00:00 com.example.app:remote
                    u0_a123      789   100  0  0 ?  00:00:00 com.example.app2
                """.trimIndent(),
            ),
        )
        val client = StubViewHierarchyClient(adb, "com.example.app")

        val sockets = client.socketCandidates()

        Assert.assertEquals(listOf("jugg_vh_345", "jugg_vh_456", "jugg_vh"), sockets)
    }

    @Test
    fun testResolveSocketCandidatesFallbackToPsWhenPidofEmpty() {
        val adb = FakeDeviceAdb(
            shellOutputs = mapOf(
                "pidof com.example.app 2>/dev/null" to "",
                "ps | grep \"com.example.app\"" to """
                    u0_a123      345   100  0  0 ?  00:00:00 com.example.app
                    u0_a123      456   100  0  0 ?  00:00:00 com.example.app:remote
                """.trimIndent(),
            ),
        )
        val client = StubViewHierarchyClient(adb, "com.example.app")

        val sockets = client.socketCandidates()

        Assert.assertEquals(listOf("jugg_vh_345", "jugg_vh_456", "jugg_vh"), sockets)
    }

    @Test
    fun testDumpLayoutTryNextPidSocketWhenPrimarySocketUnavailable() {
        val adb = FakeDeviceAdb(
            shellOutputs = mapOf(
                "pidof com.example.app 2>/dev/null" to "111 222",
                "ps | grep \"com.example.app\"" to """
                    u0_a123      111   100  0  0 ?  00:00:00 com.example.app:worker
                    u0_a123      222   100  0  0 ?  00:00:00 com.example.app
                """.trimIndent(),
            ),
        )
        val client = StubViewHierarchyClient(
            adb = adb,
            packageName = "com.example.app",
            responsesBySocket = mapOf(
                "jugg_vh_222" to null,
                "jugg_vh_111" to okResponse(),
            ),
        )

        val result = client.dumpLayout()

        Assert.assertNotNull(result)
        Assert.assertEquals(listOf("jugg_vh_222", "jugg_vh_111"), client.attemptedSockets)
    }

    @Test
    fun testDumpLayoutTryLegacySocketAfterPidSocketsFail() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh_100", "jugg_vh_200", "jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh_100" to null,
                "jugg_vh_200" to null,
                "jugg_vh" to okResponse(),
            ),
        )

        val result = client.dumpLayout()

        Assert.assertNotNull(result)
        Assert.assertEquals(listOf("jugg_vh_100", "jugg_vh_200", "jugg_vh"), client.attemptedSockets)
    }

    @Test
    fun testVersionMismatchOnlyWarnsAndDoesNotBreakRequest() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to okResponse(version = "0.9"),
            ),
        )

        val result = client.dumpLayout()

        Assert.assertNotNull(result)
        Assert.assertEquals(1, client.versionWarnings.size)
        Assert.assertEquals("0.9", client.versionWarnings[0])
    }

    @Test
    fun testVersionMatchedNoWarning() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to okResponse(version = "1.3"),
            ),
        )

        val result = client.dumpLayout()

        Assert.assertNotNull(result)
        Assert.assertTrue(client.versionWarnings.isEmpty())
    }

    @Test
    fun testExecDexSendsEncodedPayloadAndParsesResultAndUnsupportedAction() {
        val okData = jsonObject(
            """{"result":{"count":3},"resultType":"java.util.LinkedHashMap","truncated":false,"execMs":12,"thread":"main","allowWrite":true,"processMutated":true}"""
        )
        val okClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf("jugg_vh" to ViewHierarchyResponse("ok", null, okData, "1.2")),
        )

        val okResult = okClient.execDex(
            dexBytes = byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte()),
            className = "com.sickworm.intellij.jugg.probe.generated.JuggProbe_1",
            thread = "main",
            allowWrite = true,
            maxDepth = 3,
            timeoutMs = 4000,
        )

        Assert.assertNotNull(okResult)
        Assert.assertTrue(okResult!!.ok)
        Assert.assertEquals("""{"count":3}""", okResult.resultJson)
        Assert.assertEquals("java.util.LinkedHashMap", okResult.resultType)
        Assert.assertEquals(12L, okResult.execMs)
        Assert.assertTrue(okResult.processMutated)
        val sent = okClient.requests.single()
        Assert.assertEquals("exec_dex", sent.action)
        Assert.assertEquals("ZGV4Cg==", sent.params["dexBase64"])
        Assert.assertEquals("com.sickworm.intellij.jugg.probe.generated.JuggProbe_1", sent.params["className"])
        Assert.assertEquals(true, sent.params["allowWrite"])
        Assert.assertEquals(3, sent.params["maxDepth"])
        Assert.assertEquals(4000, sent.params["timeoutMs"])

        val oldClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf("jugg_vh" to ViewHierarchyResponse("error", "Unsupported action: exec_dex", null, "1.1")),
        )
        val oldResult = oldClient.execDex(byteArrayOf(1, 2, 3, 4), "Test")
        Assert.assertNotNull(oldResult)
        Assert.assertFalse(oldResult!!.ok)
        Assert.assertEquals("Unsupported action: exec_dex", oldResult.errorMessage)
        Assert.assertEquals("1.1", oldResult.serverVersion)
    }

    @Test
    fun testExecDexStopsAfterDispatchedSocketFailureWithoutRetryingSecondaryProcesses() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh_222", "jugg_vh_111", "jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh_222" to null,
                "jugg_vh_111" to ViewHierarchyResponse("ok", null, jsonObject("""{"execMs":1}"""), "1.2"),
            ),
            dispatchedSockets = setOf("jugg_vh_222"),
        )

        val result = client.execDex(byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte()), "Test")
        Assert.assertNull(result)
        Assert.assertEquals(listOf("jugg_vh_222"), client.attemptedSockets)
    }

    @Test
    fun testProbeActionsRoundTripAndStopAfterDispatchOnMutations() {
        val statusClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    "ok",
                    null,
                    jsonObject("""{"jvmtiReady":true,"abi":"arm64-v8a","pid":4321,"packageName":"com.example.app","activeProbes":1,"pendingProbes":0,"totalProbes":1,"processMutated":false}"""),
                    "1.3",
                ),
            ),
        )
        val status = statusClient.probeStatus()
        Assert.assertNotNull(status)
        Assert.assertTrue(status!!.ok)
        Assert.assertTrue(status.jvmtiReady)
        Assert.assertEquals("arm64-v8a", status.abi)
        Assert.assertEquals(4321, status.pid)
        Assert.assertEquals("com.example.app", status.packageName)
        Assert.assertEquals("probe_status", statusClient.requests.single().action)

        val installClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh_222", "jugg_vh_111"),
            responsesBySocket = mapOf(
                "jugg_vh_222" to null,
                "jugg_vh_111" to ViewHierarchyResponse("ok", null, jsonObject("""{"probeId":"p_1"}"""), "1.3"),
            ),
            dispatchedSockets = setOf("jugg_vh_222"),
        )
        Assert.assertNull(installClient.probeInstall(mapOf("at" to "com.example.Foo#bar")))
        Assert.assertEquals(listOf("jugg_vh_222"), installClient.attemptedSockets)

        val pollClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    "ok",
                    null,
                    jsonObject("""{"probeId":"p_1","status":"active","at":"com.example.Foo#bar","mode":"snapshot","resolvedLocations":["com.example.Foo#bar()V"],"hitCount":1,"maxHits":20,"createdAtMs":100,"lastHitAtMs":200,"hits":[{"hitIndex":1}],"processMutated":false}"""),
                    "1.3",
                ),
            ),
        )
        val poll = pollClient.probePoll("p_1")
        Assert.assertNotNull(poll)
        Assert.assertTrue(poll!!.ok)
        Assert.assertEquals(1, poll.hitCount)
        Assert.assertEquals(listOf("com.example.Foo#bar()V"), poll.resolvedLocations)
        Assert.assertEquals("""[{"hitIndex":1}]""", poll.hitsJson)

        val listClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    "ok",
                    null,
                    jsonObject("""{"jvmtiReady":true,"pid":4321,"probes":[{"probeId":"p_1"}],"processMutated":true}"""),
                    "1.3",
                ),
            ),
        )
        val list = listClient.probeList()
        Assert.assertNotNull(list)
        Assert.assertTrue(list!!.ok)
        Assert.assertEquals(4321, list.pid)
        Assert.assertTrue(list.processMutated)
        Assert.assertEquals("""[{"probeId":"p_1"}]""", list.probesJson)

        val clearOkClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    "ok",
                    null,
                    jsonObject("""{"probeId":"all","pid":4321,"cleared":2,"remainingProbes":0}"""),
                    "1.3",
                ),
            ),
        )
        val clearOk = clearOkClient.probeClear("all")
        Assert.assertNotNull(clearOk)
        Assert.assertTrue(clearOk!!.ok)
        Assert.assertEquals(4321, clearOk.pid)
        Assert.assertEquals(2, clearOk.cleared)

        val timeoutExecClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    "error",
                    "exec_dex timed out on background thread after 100ms (execution already started and may still be running).",
                    jsonObject("""{"thread":"background","allowWrite":true,"processMutated":true,"timedOut":true,"mayStillBeRunning":true}"""),
                    "1.3",
                ),
            ),
        )
        val timedOutExec = timeoutExecClient.execDex(
            byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte()),
            "Test",
            thread = "background",
            allowWrite = true,
            timeoutMs = 100,
        )
        Assert.assertNotNull(timedOutExec)
        Assert.assertFalse(timedOutExec!!.ok)
        Assert.assertTrue(timedOutExec.processMutated)
        Assert.assertTrue(timedOutExec.timedOut)
        Assert.assertTrue(timedOutExec.mayStillBeRunning)

        val clearClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh_222", "jugg_vh_111"),
            responsesBySocket = mapOf(
                "jugg_vh_222" to null,
                "jugg_vh_111" to ViewHierarchyResponse("ok", null, jsonObject("""{"cleared":1}"""), "1.3"),
            ),
            dispatchedSockets = setOf("jugg_vh_222"),
        )
        Assert.assertNull(clearClient.probeClear("p_1"))
        Assert.assertEquals(listOf("jugg_vh_222"), clearClient.attemptedSockets)

        // Pinned PID targets ONLY jugg_vh_<pid> and preserves explicit null fields in hitsJson.
        val pinnedClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh_999", "jugg_vh_4321"),
            responsesBySocket = mapOf(
                "jugg_vh_4321" to ViewHierarchyResponse(
                    "ok",
                    null,
                    jsonObject("""{"probeId":"p_4321_abc123_1","status":"active","at":"Foo#bar","mode":"snapshot","resolvedLocations":[],"hitCount":1,"maxHits":20,"createdAtMs":1,"lastHitAtMs":2,"hits":[{"self":null,"locals":{"x":null,"id":9007199254740993}}],"processMutated":false}"""),
                    "1.3",
                ),
            ),
        )
        val pinnedPoll = pinnedClient.probePoll("p_4321_abc123_1", pinnedPid = 4321)
        Assert.assertNotNull(pinnedPoll)
        Assert.assertEquals(listOf("jugg_vh_4321"), pinnedClient.attemptedSockets)
        Assert.assertTrue(pinnedPoll!!.hitsJson!!.contains("\"self\":null"))
        Assert.assertTrue(pinnedPoll.hitsJson!!.contains("\"x\":null"))
        Assert.assertTrue(pinnedPoll.hitsJson!!.contains("9007199254740993"))

        // When pinned socket is unreachable, never falls back to other sockets.
        val missingPinnedClient = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh_999"),
            responsesBySocket = mapOf(
                "jugg_vh_999" to ViewHierarchyResponse("ok", null, jsonObject("""{"probeId":"p_4321_abc123_1"}"""), "1.3"),
            ),
        )
        Assert.assertNull(missingPinnedClient.probePoll("p_4321_abc123_1", pinnedPid = 4321))
        Assert.assertEquals(listOf("jugg_vh_4321"), missingPinnedClient.attemptedSockets)
    }

    @Test
    fun testDumpLayoutKeepsServerErrorMessage() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    status = "error",
                    message = "本工程没有 kotlin 依赖，不支持此功能",
                    data = null,
                ),
            ),
        )

        val result = client.dumpLayout()

        Assert.assertEquals("本工程没有 kotlin 依赖，不支持此功能", result?.errorMessage)
    }

    @Test
    fun testFindElementsSendsSelectorBudgetAndParsesSourceLocation() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    status = "ok",
                    message = null,
                    data = jsonObject(
                        """{
                          "warnings": ["Other Compose host failed"],
                          "matchCount": 3,
                          "returnedCount": 1,
                          "truncated": true,
                          "density": 2.0,
                          "elements": [{
                            "text": "Profile",
                            "resourceId": "profile_card",
                            "contentDesc": "Open profile",
                            "className": "ProfileCard",
                            "bounds": [10, 20, 110, 60],
                            "centerX": 60,
                            "centerY": 40,
                            "source": {"file": "ProfileScreen.kt", "line": 42}
                          }]
                        }"""
                    ),
                ),
            ),
        )

        val result = client.findElements(
            text = "Profile",
            resourceId = "profile_card",
            contentDesc = "Open profile",
            className = "com.example.ProfileCard",
            visibleOnly = false,
            maxResults = 1,
        )

        Assert.assertEquals("find_elements", client.requests.single().action)
        Assert.assertEquals(
            mapOf(
                "text" to "Profile",
                "resourceId" to "profile_card",
                "contentDesc" to "Open profile",
                "className" to "com.example.ProfileCard",
                "visibleOnly" to false,
                "maxResults" to 1,
                "topWindowOnly" to true,
            ),
            client.requests.single().params,
        )
        Assert.assertEquals(listOf("Other Compose host failed"), result?.warnings)
        Assert.assertEquals(3, result?.matchCount)
        Assert.assertEquals(1, result?.returnedCount)
        Assert.assertEquals(true, result?.truncated)
        Assert.assertEquals(2.0, result?.density ?: 0.0, 0.0)
        Assert.assertEquals("ProfileScreen.kt", result?.matches?.single()?.source?.file)
        Assert.assertEquals(42, result?.matches?.single()?.source?.line)
    }

    @Test
    fun testEvalViewParsesSourceLocation() {
        val client = StubViewHierarchyClient(
            adb = FakeDeviceAdb(emptyMap()),
            packageName = "com.example.app",
            socketCandidates = listOf("jugg_vh"),
            responsesBySocket = mapOf(
                "jugg_vh" to ViewHierarchyResponse(
                    status = "ok",
                    message = null,
                    data = jsonObject(
                        """{
                          "className": "android.widget.TextView",
                          "resourceId": "title",
                          "density": 3.0,
                          "source": {"file": "HomeScreen.kt", "line": 18},
                          "values": [{"expression": "getText()", "value": "Home", "type": "string"}]
                        }"""
                    ),
                ),
            ),
        )

        val result = client.evalView(null, "title", null, null, listOf("getText()"))

        Assert.assertEquals("HomeScreen.kt", result?.source?.file)
        Assert.assertEquals(18, result?.source?.line)
    }

    private fun okResponse(version: String = "1.0"): ViewHierarchyResponse {
        return ViewHierarchyResponse(
            status = "ok",
            message = null,
            data = jsonObject("""{"windows":[{"title":"Main"}]}"""),
            version = version,
        )
    }

    private fun jsonObject(raw: String): JsonObject {
        return JsonParser.parseString(raw).asJsonObject
    }

    private class FakeDeviceAdb(
        private val shellOutputs: Map<String, String>,
    ) : IDeviceAdb {
        override val displayName: String? = "fake_device"
        override val api: Int = 34
        override val serial: String = "emulator-5554"
        override val isOnline: Boolean = true

        override fun execAdbShellCmd(cmd: String): String {
            return shellOutputs[cmd].orEmpty()
        }

        override fun execAdbShellScript(cmd: String): String {
            return shellOutputs[cmd].orEmpty()
        }

        override fun push(from: File, to: String): Boolean = true
        override fun pull(from: String, to: File): Boolean = true
        override fun getDefaultLaunchActivity(apkFile: File): String? = null
        override fun getArch(packageName: String): String = "ARCH_64_BIT"
        override fun getProperty(name: String): String? = null
    }

    private class StubViewHierarchyClient(
        adb: IDeviceAdb,
        packageName: String,
        private val socketCandidates: List<String>? = null,
        private val responsesBySocket: Map<String, ViewHierarchyResponse?> = emptyMap(),
        private val dispatchedSockets: Set<String> = emptySet(),
    ) : ViewHierarchyClient(adb, packageName) {
        val attemptedSockets = mutableListOf<String>()
        val requests = mutableListOf<ViewHierarchyRequest>()
        val versionWarnings = mutableListOf<String?>()

        fun socketCandidates(): List<String> {
            return super.resolveSocketCandidates()
        }

        override fun resolveSocketCandidates(): List<String> {
            return socketCandidates ?: super.resolveSocketCandidates()
        }

        override fun sendRequestAttemptToSocket(
            socketName: String,
            request: ViewHierarchyRequest,
        ): SocketAttemptResult {
            val response = sendRequestToSocket(socketName, request)
            return SocketAttemptResult(response, requestDispatched = socketName in dispatchedSockets)
        }

        override fun sendRequestToSocket(
            socketName: String,
            request: ViewHierarchyRequest,
        ): ViewHierarchyResponse? {
            attemptedSockets.add(socketName)
            requests.add(request)
            return responsesBySocket[socketName]
        }

        override fun onServerVersionMismatch(serverVersion: String?) {
            versionWarnings.add(serverVersion)
        }
    }
}
