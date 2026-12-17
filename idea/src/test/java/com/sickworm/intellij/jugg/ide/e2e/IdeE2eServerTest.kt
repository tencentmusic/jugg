package com.sickworm.intellij.jugg.ide.e2e

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.SyncEvent
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.controlpanel.JuggControlPanelModel
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.ide.ui.CommonConfirmDialog
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.mock.TestGlobal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.swing.JLabel

class IdeE2eServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val registeredProjects = mutableListOf<Project>()
    private var previousPortProperty: String? = null

    @Before
    fun setUp() {
        TestGlobal.init()
        previousPortProperty = System.getProperty(IdeE2eServer.PORT_PROPERTY)
        System.clearProperty(IdeE2eServer.PORT_PROPERTY)
    }

    @After
    fun tearDown() {
        registeredProjects.forEach { IdeE2eServer.unregister(it) }
        registeredProjects.clear()
        if (previousPortProperty != null) {
            System.setProperty(IdeE2eServer.PORT_PROPERTY, previousPortProperty!!)
        } else {
            System.clearProperty(IdeE2eServer.PORT_PROPERTY)
        }
    }

    @Test
    fun `disabled by default when port property is unset`() {
        val (project, manager, panel) = createFixture("disabled-project")

        IdeE2eServer.register(project, manager, panel)

        assertFalse(IdeE2eServer.isRunning())
    }

    @Test
    fun `invokes panel manager fqcn and dialog override over loopback http`() {
        val port = allocateFreePort()
        System.setProperty(IdeE2eServer.PORT_PROPERTY, port.toString())

        val (project, manager, panel) = createFixture("demo-project")
        panel.model.updateContext(
            JuggControlPanelModel.Context(
                configuration = "app-debug",
                packageName = "com.example.demo",
                hasBaseline = true,
            )
        )
        registerTracked(project, manager, panel)
        assertTrue(IdeE2eServer.isRunning())

        // 1. Panel method with typed args (String + Enum) and dot-chained model.snapshot
        val actionResp = postInvoke(
            port,
            """{"target":"panel","method":"recordUserAction","args":["Clicked sync","Sync action","SUCCEEDED"]}""",
        )
        assertEquals(200, actionResp.status)
        assertTrue(actionResp.json.get("ok").asBoolean)

        val snapshotResp = postInvoke(
            port,
            """{"target":"panel","method":"model.snapshot","args":[]}""",
        )
        assertEquals(200, snapshotResp.status)
        assertTrue(snapshotResp.json.get("ok").asBoolean)
        val snapshot = snapshotResp.json.getAsJsonObject("result")
        assertEquals("app-debug", snapshot.getAsJsonObject("context").get("configuration").asString)
        val events = snapshot.getAsJsonArray("recentEvents")
        assertEquals(1, events.size())
        assertEquals("Sync action", events[0].asJsonObject.get("title").asString)
        assertEquals("Clicked sync", events[0].asJsonObject.get("detail").asString)

        // 2. Manager method with enum argument
        val managerResp = postInvoke(
            port,
            """{"projectDir":${quoteJson(project.basePath!!)},"target":"manager","method":"onSyncEvent","args":["SUCCEEDED"]}""",
        )
        assertEquals(200, managerResp.status)
        assertTrue(managerResp.json.get("ok").asBoolean)
        Mockito.verify(manager).onSyncEvent(SyncEvent.SUCCEEDED)

        // 3. FQCN target: Kotlin object with typed args (String, Boolean, Int, Enum, File, List, Set, null)
        val filePath = File(tempFolder.root, "sample.kt").absolutePath
        val objectResp = postInvoke(
            port,
            """{
                "target":"${IdeE2eFixtureObject::class.java.name}",
                "method":"describe",
                "args":["hello",true,42,"QUICK_DEPLOY",${quoteJson(filePath)},["a","b"],["x","y"],null]
            }""",
        )
        assertEquals(200, objectResp.status)
        assertTrue(objectResp.json.get("ok").asBoolean)
        assertEquals(
            "hello|true|42|QUICK_DEPLOY|sample.kt|a,b|x,y|null",
            objectResp.json.get("result").asString,
        )

        // 4. FQCN target: static Java method & safe Swing serialization fallback
        val staticResp = postInvoke(
            port,
            """{"target":"java.lang.Integer","method":"sum","args":[17,25]}""",
        )
        assertEquals(200, staticResp.status)
        assertEquals(42, staticResp.json.get("result").asInt)

        val swingResp = postInvoke(
            port,
            """{"target":"${IdeE2eFixtureObject::class.java.name}","method":"createSwingComponent","args":[]}""",
        )
        assertEquals(200, swingResp.status)
        assertTrue(swingResp.json.get("ok").asBoolean)
        assertTrue(swingResp.json.get("result").asString.contains("JLabel"))

        // 5. Dialog short-circuit: CANCEL does not call manager.cleanAndReinstall()
        val cancelResp = postInvoke(
            port,
            """{"target":"panel","method":"cleanAndReinstall","args":[],"dialogResult":"CANCEL"}""",
        )
        assertEquals(200, cancelResp.status)
        assertTrue(cancelResp.json.get("ok").asBoolean)
        Mockito.verify(manager, Mockito.never()).cleanAndReinstall()
        assertNull(IdeE2eServer.consumeDialogResult())

        // 6. Dialog short-circuit: POSITIVE confirms CommonConfirmDialog without Swing and calls manager.cleanAndReinstall()
        val confirmResp = postInvoke(
            port,
            """{"target":"panel","method":"cleanAndReinstall","args":[],"dialogResult":"POSITIVE"}""",
        )
        assertEquals(200, confirmResp.status)
        assertTrue(confirmResp.json.get("ok").asBoolean)
        Mockito.verify(manager).cleanAndReinstall()
        assertNull(IdeE2eServer.consumeDialogResult())

        // 7. Direct CommonConfirmDialog.showAndGetOrCancel via FQCN with LEFT override and checkbox callback
        val directDialogResp = postInvoke(
            port,
            """{"target":"${IdeE2eFixtureObject::class.java.name}","method":"askConfirmWithCheckbox","args":[],"dialogResult":"LEFT"}""",
        )
        assertEquals(200, directDialogResp.status)
        assertEquals("LEFT:checkbox=false", directDialogResp.json.get("result").asString)
        assertNull(IdeE2eServer.consumeDialogResult())

        // 8. Async one-shot dialog queue works across threads, triggers doNotAskAction, and captures dialog title/content
        val queueResp = postInvoke(
            port,
            """{"target":"${IdeE2eServer::class.java.name}","method":"queueDialogResult","args":["NEGATIVE",true]}""",
        )
        assertEquals(200, queueResp.status)
        assertTrue(queueResp.json.get("result").asBoolean)

        var rememberTriggered = false
        var checkboxChecked = false
        val workerResult = java.util.concurrent.CompletableFuture.supplyAsync {
            CommonConfirmDialog.showAndGetOrCancel(
                title = "Back up compilation cache before switching",
                content = "<html>Quota reached (2/2)</html>",
                doNotAskAction = { rememberTriggered = true },
                checkBoxText = "Remember",
                checkBoxSelectionAction = { checkboxChecked = it },
            )
        }.get()
        assertEquals(ConfirmResult.NEGATIVE, workerResult)
        assertTrue("doNotAskAction must fire when queued checkBoxSelected=true even on NEGATIVE", rememberTriggered)
        assertFalse("checkBoxSelectionAction stays POSITIVE-only", checkboxChecked)

        val capturedResp = postInvoke(
            port,
            """{"target":"${IdeE2eServer::class.java.name}","method":"lastInterceptedDialog","args":[]}""",
        )
        assertEquals(200, capturedResp.status)
        val captured = capturedResp.json.getAsJsonObject("result")
        assertEquals("Back up compilation cache before switching", captured.get("title").asString)
        assertEquals("<html>Quota reached (2/2)</html>", captured.get("content").asString)
        assertEquals("NEGATIVE", captured.get("result").asString)
        assertTrue(captured.get("checkBoxSelected").asBoolean)
        assertNull("Queued choice must be consumed once", IdeE2eServer.consumeDialogChoice("x", "y"))
    }

    @Test
    fun `rejects non-loopback host, any origin header, and non-json content-type`() {
        val port = allocateFreePort()
        System.setProperty(IdeE2eServer.PORT_PROPERTY, port.toString())

        val (project, manager, panel) = createFixture("security-project")
        registerTracked(project, manager, panel)

        val validPayload = """{"target":"panel","method":"model.snapshot","args":[]}"""

        // Non-loopback Host -> 403
        for (badHost in listOf("evil.example:$port", "localhost.evil.example:$port", "192.168.1.5:$port", "localhost:99999")) {
            val resp = sendRawHttp(
                port = port,
                method = "POST",
                headers = listOf(
                    "Host: $badHost",
                    "Content-Type: application/json",
                ),
                body = validPayload,
            )
            assertEquals("Expected 403 for Host '$badHost'", 403, resp.status)
            assertFalse(resp.json.get("ok").asBoolean)
        }

        // Any Origin header (even loopback) -> 403
        for (origin in listOf("https://evil.example", "http://localhost:3000", "null")) {
            val resp = sendRawHttp(
                port = port,
                method = "POST",
                headers = listOf(
                    "Host: 127.0.0.1:$port",
                    "Origin: $origin",
                    "Content-Type: application/json",
                ),
                body = validPayload,
            )
            assertEquals("Expected 403 for Origin '$origin'", 403, resp.status)
            assertFalse(resp.json.get("ok").asBoolean)
            assertTrue(resp.json.get("error").asString.contains("Origin"))
        }

        // Non-JSON or missing Content-Type -> 415
        for (contentType in listOf(null, "text/plain", "application/x-www-form-urlencoded", "text/html; charset=utf-8")) {
            val headers = mutableListOf("Host: 127.0.0.1:$port")
            if (contentType != null) headers += "Content-Type: $contentType"
            val resp = sendRawHttp(
                port = port,
                method = "POST",
                headers = headers,
                body = validPayload,
            )
            assertEquals("Expected 415 for Content-Type '$contentType'", 415, resp.status)
            assertFalse(resp.json.get("ok").asBoolean)
        }

        // Valid loopback Host ([::1] / localhost) + case-insensitive application/json -> 200
        for (goodHost in listOf("localhost:$port", "127.0.0.1:$port", "[::1]:$port")) {
            val resp = sendRawHttp(
                port = port,
                method = "POST",
                headers = listOf(
                    "Host: $goodHost",
                    "Content-Type: Application/JSON; charset=utf-8",
                ),
                body = validPayload,
            )
            assertEquals("Expected 200 for valid Host '$goodHost'", 200, resp.status)
            assertTrue(resp.json.get("ok").asBoolean)
        }
    }

    @Test
    fun `returns 400 for wrong json field types`() {
        val port = allocateFreePort()
        System.setProperty(IdeE2eServer.PORT_PROPERTY, port.toString())

        val (project, manager, panel) = createFixture("type-error-project")
        registerTracked(project, manager, panel)

        val badPayloads = listOf(
            """[]""",
            """{"target":123,"method":"refresh"}""",
            """{"target":"panel","method":true}""",
            """{"target":"panel","method":"refresh","edt":"invalid"}""",
            """{"projectDir":42,"target":"panel","method":"refresh"}""",
            """{"target":"panel","method":"refresh","dialogResult":123}""",
            """{"target":"panel","method":"refresh","args":"not-an-array"}""",
        )
        for (payload in badPayloads) {
            val resp = postInvoke(port, payload)
            assertEquals("Expected 400 for payload $payload", 400, resp.status)
            assertFalse(resp.json.get("ok").asBoolean)
        }
    }

    @Test
    fun `returns structured error for bad json unknown method missing project and invalid dialogResult`() {
        val port = allocateFreePort()
        System.setProperty(IdeE2eServer.PORT_PROPERTY, port.toString())

        val (project, manager, panel) = createFixture("error-project")
        registerTracked(project, manager, panel)

        val badJson = postInvoke(port, "{not-json")
        assertEquals(400, badJson.status)
        assertFalse(badJson.json.get("ok").asBoolean)
        assertTrue(badJson.json.get("error").asString.contains("Invalid JSON"))

        val missingProject = postInvoke(
            port,
            """{"projectDir":"/nonexistent/project","target":"panel","method":"refresh","args":[]}""",
        )
        assertEquals(400, missingProject.status)
        assertFalse(missingProject.json.get("ok").asBoolean)
        assertTrue(missingProject.json.get("error").asString.contains("Project not registered"))

        val invalidDialog = postInvoke(
            port,
            """{"target":"panel","method":"refresh","args":[],"dialogResult":"UNKNOWN_BTN"}""",
        )
        assertEquals(400, invalidDialog.status)
        assertFalse(invalidDialog.json.get("ok").asBoolean)
        assertTrue(invalidDialog.json.get("error").asString.contains("Invalid dialogResult"))

        val unknownMethod = postInvoke(
            port,
            """{"target":"panel","method":"doesNotExist","args":[]}""",
        )
        assertEquals(500, unknownMethod.status)
        assertFalse(unknownMethod.json.get("ok").asBoolean)
        assertTrue(unknownMethod.json.get("error").asString.contains("doesNotExist"))
        assertNotNull(unknownMethod.json.get("stack"))
    }

    @Test
    fun `unregister stops server when last project is removed`() {
        val port = allocateFreePort()
        System.setProperty(IdeE2eServer.PORT_PROPERTY, port.toString())

        val (project1, manager1, panel1) = createFixture("proj-one")
        val (project2, manager2, panel2) = createFixture("proj-two")
        registerTracked(project1, manager1, panel1)
        registerTracked(project2, manager2, panel2)
        assertTrue(IdeE2eServer.isRunning())

        // Ambiguous projectDir when two projects are registered
        val ambiguous = postInvoke(port, """{"target":"panel","method":"model.snapshot","args":[]}""")
        assertEquals(400, ambiguous.status)
        assertFalse(ambiguous.json.get("ok").asBoolean)

        // Removing first project keeps server running
        IdeE2eServer.unregister(project1)
        registeredProjects.remove(project1)
        assertTrue(IdeE2eServer.isRunning())

        // Removing last project stops the server and releases the port
        IdeE2eServer.unregister(project2)
        registeredProjects.remove(project2)
        assertFalse(IdeE2eServer.isRunning())

        // Port should be bindable again immediately after stop
        ServerSocket(port).use { socket ->
            assertEquals(port, socket.localPort)
        }
    }

    private fun createFixture(name: String): Triple<Project, JuggManager, JuggControlPanelController> {
        val dir = tempFolder.newFolder(name)
        val project = Mockito.mock(Project::class.java)
        Mockito.`when`(project.basePath).thenReturn(dir.absolutePath)
        Mockito.`when`(project.name).thenReturn(name)
        val manager = Mockito.mock(JuggManager::class.java)
        val panel = JuggControlPanelController(
            project = project,
            manager = manager,
            deployTargetManager = Mockito.mock(IDeployTargetManager::class.java),
            deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
            deployFileManager = Mockito.mock(DeployFileManager::class.java),
            logger = TestGlobal.logger,
        )
        return Triple(project, manager, panel)
    }

    private fun registerTracked(project: Project, manager: JuggManager, panel: JuggControlPanelController) {
        registeredProjects.add(project)
        IdeE2eServer.register(project, manager, panel)
    }

    private fun allocateFreePort(): Int = ServerSocket(0).use { it.localPort }

    private data class HttpResponse(val status: Int, val json: JsonObject)

    private fun postInvoke(port: Int, body: String): HttpResponse {
        val conn = URL("http://127.0.0.1:$port/invoke").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }

        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        conn.disconnect()
        return HttpResponse(status, JsonParser.parseString(text).asJsonObject)
    }

    private fun quoteJson(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun sendRawHttp(
        port: Int,
        method: String,
        headers: List<String>,
        body: String,
    ): HttpResponse {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val request = buildString {
            append("$method /invoke HTTP/1.1\r\n")
            headers.forEach { append("$it\r\n") }
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write(request.toByteArray(StandardCharsets.UTF_8))
            out.write(bodyBytes)
            out.flush()
            val rawResponse = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val splitIndex = rawResponse.indexOf("\r\n\r\n")
            val headerPart = if (splitIndex >= 0) rawResponse.substring(0, splitIndex) else rawResponse
            val bodyPart = if (splitIndex >= 0) rawResponse.substring(splitIndex + 4) else ""
            val statusLine = headerPart.lineSequence().first()
            val status = statusLine.split(' ')[1].toInt()
            return HttpResponse(status, JsonParser.parseString(bodyPart).asJsonObject)
        }
    }
}

object IdeE2eFixtureObject {

    fun describe(
        text: String,
        flag: Boolean,
        count: Int,
        setting: JuggControlPanelController.Setting,
        file: File,
        items: List<String>,
        tags: Set<String>,
        optional: String?,
    ): String {
        return listOf(
            text,
            flag.toString(),
            count.toString(),
            setting.name,
            file.name,
            items.joinToString(","),
            tags.joinToString(","),
            optional.toString(),
        ).joinToString("|")
    }

    fun createSwingComponent(): JLabel = JLabel("hello-e2e")

    fun askConfirmWithCheckbox(): String {
        var checkboxSelected: Boolean? = null
        val result = CommonConfirmDialog.showAndGetOrCancel(
            title = "Test dialog",
            content = "Should be short-circuited without Swing",
            checkBoxText = "Remember choice",
            checkBoxSelectionAction = { selected -> checkboxSelected = selected },
        )
        return "${result.name}:checkbox=$checkboxSelected"
    }
}
