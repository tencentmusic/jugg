package com.sickworm.intellij.jugg.ai.mcp.actions

import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.mock.SettingsFileRule
import com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.IRunConfigManager
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.RunConfigDeleteResult
import com.sickworm.intellij.jugg.project.runtime.RunConfigEditor
import com.sickworm.intellij.jugg.project.runtime.RunConfigEntry
import com.sickworm.intellij.jugg.project.runtime.RunConfigValidationException
import com.sickworm.intellij.jugg.server.protocols.RunConfigurationTemplate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import java.util.UUID

class RunConfigMcpToolActionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val settingsRule = SettingsFileRule()

    @Test
    fun `fields returns full catalog without requiring manager`() {
        val projectDir = tempFolder.newFolder("fields_project")
        val runtime = buildRuntime(projectDir, manager = null)

        val result = RunConfigMcpToolAction().execute(
            mapOf("projectDir" to projectDir.absolutePath, "action" to "fields"),
            runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val fields = data["fields"] as List<Map<String, Any?>>
        assertEquals(24, fields.size)
        val passwordField = fields.first { it["key"] == "remoteSshPassword" }
        assertEquals(true, passwordField["sensitive"])
        assertEquals("remote", passwordField["group"])
    }

    @Test
    fun `list get select create set delete full lifecycle with redaction and current fallback`() {
        val projectDir = tempFolder.newFolder("lifecycle_project")
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))
        val initial = sampleConfig(name = "app debug")
        store.save(initial)
        store.select(initial.id)
        val manager = StoreBackedRunConfigManager(store)
        val runtime = buildRuntime(projectDir, manager)
        val action = RunConfigMcpToolAction()

        // list
        val listResult = action.execute(
            mapOf("projectDir" to projectDir.absolutePath, "action" to "list"),
            runtime,
        )
        assertEquals(McpToolStatus.OK, listResult.status)
        @Suppress("UNCHECKED_CAST")
        val listData = listResult.data as Map<String, Any?>
        assertEquals(initial.id, listData["currentId"])
        @Suppress("UNCHECKED_CAST")
        val items = listData["items"] as List<Map<String, Any?>>
        assertEquals(1, items.size)

        // set remote compile using string literals (CLI style) and verify default syncMode=rsync_simple + redaction
        val setResult = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf(
                    "isRemoteCompile" to "true",
                    "remoteSshIp" to "10.0.0.8",
                    "remoteSshPort" to "22",
                    "remoteSshUser" to "dev",
                    "remoteSshPassword" to "s3cr3t!",
                    "environmentVariables" to "JAVA_HOME=/opt/jdk17; TOKEN=abc",
                    "remoteSyncExcludePatterns" to ".git/objects/; custom/**",
                ),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, setResult.status)
        @Suppress("UNCHECKED_CAST")
        val setData = setResult.data as Map<String, Any?>
        assertEquals(true, setData["changed"])
        @Suppress("UNCHECKED_CAST")
        val updatedConfig = setData["config"] as Map<String, Any?>
        assertEquals(true, updatedConfig["isRemoteCompile"])
        assertEquals(SyncMode.RSYNC_SIMPLE.modeName, updatedConfig["syncMode"])
        assertEquals(RunConfigEditor.REDACTED, updatedConfig["remoteSshPassword"])
        assertEquals(true, updatedConfig["hasRemoteSshPassword"])
        assertEquals(RunConfigEditor.REDACTED, updatedConfig["environmentVariables"])
        assertEquals(true, updatedConfig["isRemoteSyncExcludePatternsCustomized"])
        assertEquals(listOf(".git/objects/", "custom/**"), updatedConfig["effectiveRemoteSyncExcludePatterns"])
        // Persisted secret remains intact in store
        assertEquals("s3cr3t!", store.load(initial.id)?.remoteSshPassword)

        // create cloned config and select it
        val createResult = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "create",
                "name" to "app release remote",
                "from" to "app debug",
                "select" to true,
                "config" to mapOf(
                    "compileCommand" to "./gradlew :app:assembleRelease",
                    "outputApkName" to "app/build/outputs/apk/release/*.apk",
                    "enableAndroidTest" to true,
                ),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, createResult.status)
        @Suppress("UNCHECKED_CAST")
        val createdConfig = (createResult.data as Map<String, Any?>)["config"] as Map<String, Any?>
        val createdId = createdConfig["id"] as String
        assertNotEquals(initial.id, createdId)
        assertEquals(true, createdConfig["isCurrent"])
        assertEquals(true, createdConfig["enableAndroidTest"])
        assertEquals("ANDROID_TEST", createdConfig["buildTarget"])
        assertEquals("10.0.0.8", createdConfig["remoteSshIp"])

        // duplicate name rejected
        val dupResult = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "create",
                "name" to "app release remote",
                "from" to "app debug",
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, dupResult.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, dupResult.errorCode)

        // delete current config auto-switches to remaining config
        val deleteResult = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "delete",
                "target" to "app release remote",
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, deleteResult.status)
        @Suppress("UNCHECKED_CAST")
        val deleteData = deleteResult.data as Map<String, Any?>
        assertEquals(createdId, deleteData["deletedId"])
        assertEquals(initial.id, deleteData["newCurrentId"])
        assertNull(store.load(createdId))
        assertEquals(initial.id, store.loadCurrent()?.id)

        // deleting last remaining config is rejected
        val deleteLast = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "delete",
                "target" to initial.id,
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, deleteLast.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, deleteLast.errorCode)
    }

    @Test
    fun `rejects redacted placeholders invalid ports incomplete remote and invalid exclude patterns`() {
        val projectDir = tempFolder.newFolder("validation_project")
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))
        val initial = sampleConfig(name = "app debug")
        store.save(initial)
        store.select(initial.id)
        val runtime = buildRuntime(projectDir, StoreBackedRunConfigManager(store))
        val action = RunConfigMcpToolAction()

        val redactedPwd = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf("remoteSshPassword" to RunConfigEditor.REDACTED),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, redactedPwd.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, redactedPwd.errorCode)

        val badPort = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf("remoteSshPort" to 70000),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, badPort.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, badPort.errorCode)

        // Enabling remote compile without host/user/port fails completeness validation
        val incompleteRemote = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf("isRemoteCompile" to true),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, incompleteRemote.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, incompleteRemote.errorCode)

        // Staging remote fields while disabled is allowed
        val staged = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf("remoteSshIp" to "10.1.2.3", "remoteSshPort" to 22),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, staged.status)

        // Parent path traversal in exclude patterns is rejected
        val badExclude = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf("remoteSyncExcludePatterns" to "../escape"),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, badExclude.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, badExclude.errorCode)
    }

    @Test
    fun `resetRemote fromDefaultRemote saveAsDefault and unset work together`() {
        val projectDir = tempFolder.newFolder("template_project")
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))
        val initial = sampleConfig(name = "app debug")
        store.save(initial)
        store.select(initial.id)
        val runtime = buildRuntime(projectDir, StoreBackedRunConfigManager(store))
        val action = RunConfigMcpToolAction()

        // Configure remote and saveAsDefault
        val saved = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "saveAsDefault" to true,
                "config" to mapOf(
                    "isRemoteCompile" to true,
                    "syncMode" to "rsync_simple",
                    "remoteSshIp" to "10.9.8.7",
                    "remoteSshPort" to 2222,
                    "remoteSshUser" to "builder",
                    "remoteSshPassword" to "topsecret",
                    "remoteSyncExcludePatterns" to "tmp/**",
                ),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, saved.status)
        assertEquals("10.9.8.7", JuggSettings.defaultCompileSettings.remoteSshIp)
        assertEquals(2222, JuggSettings.defaultCompileSettings.remoteSshPort)

        // resetRemote clears remote fields but preserves compileCommand
        val reset = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "resetRemote" to true,
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, reset.status)
        val afterReset = store.load(initial.id)!!
        assertFalse(afterReset.isRemoteCompile)
        assertEquals("", afterReset.remoteSshIp)
        assertEquals(initial.compileCommand, afterReset.compileCommand)

        // fromDefaultRemote restores global template and overlays config + unset
        val restored = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "fromDefaultRemote" to true,
                "unset" to listOf("remoteSyncExcludePatterns"),
                "config" to mapOf("remoteSshIp" to "10.9.8.9"),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, restored.status)
        val afterRestore = store.load(initial.id)!!
        assertTrue(afterRestore.isRemoteCompile)
        assertEquals("10.9.8.9", afterRestore.remoteSshIp)
        assertEquals("builder", afterRestore.remoteSshUser)
        assertEquals("topsecret", afterRestore.remoteSshPassword)
        assertFalse(afterRestore.isRemoteSyncExcludePatternsCustomized)
        assertEquals("", afterRestore.remoteSyncExcludePatterns)

        // create without --from inherits defaultCompileSettings remote template
        val createdFromDefault = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "create",
                "name" to "app qa",
                "config" to mapOf(
                    "compileCommand" to "./gradlew :app:assembleQaDebug",
                    "outputApkName" to "app/build/outputs/apk/qa/debug/*.apk",
                ),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, createdFromDefault.status)
        @Suppress("UNCHECKED_CAST")
        val qaConfig = (createdFromDefault.data as Map<String, Any?>)["config"] as Map<String, Any?>
        assertEquals(true, qaConfig["isRemoteCompile"])
        assertEquals("10.9.8.7", qaConfig["remoteSshIp"])
    }

    @Test
    fun `write actions are rejected while compilation is active`() {
        val projectDir = tempFolder.newFolder("busy_project")
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))
        val initial = sampleConfig(name = "app debug")
        store.save(initial)
        store.select(initial.id)
        val runtime = buildRuntime(projectDir, StoreBackedRunConfigManager(store), isCompiling = true)
        val action = RunConfigMcpToolAction()

        val setBusy = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "config" to mapOf("remoteSshIp" to "10.0.0.1"),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, setBusy.status)
        assertTrue(setBusy.message.contains("compilation is running"))

        // Read actions still succeed during compilation
        val getOk = action.execute(
            mapOf("projectDir" to projectDir.absolutePath, "action" to "get"),
            runtime,
        )
        assertEquals(McpToolStatus.OK, getOk.status)
    }

    @Test
    fun `rejects unexpected arguments per action and conflicting resetRemote with fromDefaultRemote`() {
        val projectDir = tempFolder.newFolder("args_project")
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))
        val initial = sampleConfig(name = "app debug")
        store.save(initial)
        store.select(initial.id)
        val runtime = buildRuntime(projectDir, StoreBackedRunConfigManager(store))
        val action = RunConfigMcpToolAction()

        val extraOnList = action.execute(
            mapOf("projectDir" to projectDir.absolutePath, "action" to "list", "target" to "app debug"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, extraOnList.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, extraOnList.errorCode)

        val conflictFlags = action.execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "set",
                "resetRemote" to true,
                "fromDefaultRemote" to true,
            ),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, conflictFlags.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, conflictFlags.errorCode)

        val emptySet = action.execute(
            mapOf("projectDir" to projectDir.absolutePath, "action" to "set"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, emptySet.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, emptySet.errorCode)
    }

    @Test
    fun `mcp server request log redacts run-config password and environmentVariables`() {
        val raw = """
            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"run-config","arguments":{"projectDir":"/tmp/demo","action":"set","config":{"remoteSshIp":"10.0.0.1","remoteSshPassword":"plain-secret","environmentVariables":"TOKEN=xyz"}}}}
        """.trimIndent()
        val redacted = McpLocalServer.redactRequestForLog(JsonParser.parseString(raw).asJsonObject, raw)
        assertFalse(redacted.contains("plain-secret"))
        assertFalse(redacted.contains("TOKEN=xyz"))
        assertTrue(redacted.contains("10.0.0.1"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `create with disabled historical iFt default template still defaults to rsync_simple when enabling remote`() {
        val projectDir = tempFolder.newFolder("legacy_template_project")
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))
        val initial = sampleConfig(name = "app debug")
        store.save(initial)
        store.select(initial.id)
        JuggSettings.defaultCompileSettings = RunConfigurationTemplate.default.copy(
            isRemoteCompile = false,
            syncMode = SyncMode.IFT.modeName,
        )
        val runtime = buildRuntime(projectDir, StoreBackedRunConfigManager(store))
        val result = RunConfigMcpToolAction().execute(
            mapOf(
                "projectDir" to projectDir.absolutePath,
                "action" to "create",
                "name" to "app remote",
                "config" to mapOf(
                    "compileCommand" to "./gradlew :app:assembleDebug",
                    "outputApkName" to "app/build/outputs/apk/debug/*.apk",
                    "isRemoteCompile" to true,
                    "remoteSshIp" to "10.0.0.5",
                    "remoteSshPort" to 22,
                    "remoteSshUser" to "dev",
                ),
            ),
            runtime,
        )
        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val cfg = (result.data as Map<String, Any?>)["config"] as Map<String, Any?>
        assertEquals(SyncMode.RSYNC_SIMPLE.modeName, cfg["syncMode"])
    }

    private fun sampleConfig(name: String): CliRunConfiguration {
        return CliRunConfiguration(
            id = UUID.randomUUID().toString(),
            name = name,
            generatedBy = "test",
            generatedAt = 1L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
    }

    private fun buildRuntime(
        projectDir: File,
        manager: IRunConfigManager?,
        isCompiling: Boolean = false,
    ): TestMcpRuntime {
        val runner = Mockito.mock(IJuggConfigurationRunner::class.java)
        Mockito.`when`(runner.isCompiling).thenReturn(isCompiling)
        return object : TestMcpRuntime() {
            override val projectDir: String = projectDir.absolutePath
            override val logger: Logger = Logger.getInstance("RunConfigMcpToolActionTest")
            override val deployTargetManager: IDeployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
            override val forceGradleCompileHelper: ForceGradleCompileHelper = Mockito.mock(ForceGradleCompileHelper::class.java)
            override val juggConfigurationRunner: IJuggConfigurationRunner = runner
            override val runConfigManager: IRunConfigManager? = manager
        }
    }

    private class StoreBackedRunConfigManager(
        private val store: CliRunConfigurationStore,
    ) : IRunConfigManager {
        override fun list(): List<RunConfigEntry> {
            val currentId = store.loadCurrent()?.id
            return store.loadAll().map { RunConfigEntry(it, it.id == currentId) }
        }

        override fun get(target: String?): RunConfigEntry = RunConfigEditor.resolveTarget(list(), target)

        override fun select(target: String): RunConfigEntry {
            val entry = RunConfigEditor.resolveTarget(list(), target)
            store.select(entry.configuration.id)
            return entry.copy(isCurrent = true)
        }

        override fun create(
            name: String,
            fromTarget: String?,
            select: Boolean,
            applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
        ): RunConfigEntry {
            val entries = list()
            if (entries.any { it.configuration.name == name }) {
                throw RunConfigValidationException("name", "Run configuration '$name' already exists.")
            }
            val base = if (fromTarget != null) {
                RunConfigEditor.resolveTarget(entries, fromTarget).configuration.copy(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    generatedBy = "cli",
                    generatedAt = System.currentTimeMillis(),
                )
            } else {
                CliRunConfiguration(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    generatedBy = "cli",
                    generatedAt = System.currentTimeMillis(),
                    moduleName = "app",
                    variant = "debug",
                    buildTarget = BuildTarget.APP,
                    compileCommand = "",
                    outputApkName = "",
                    syncMode = SyncMode.RSYNC_SIMPLE.modeName,
                )
            }
            val created = applyEdit(base)
            store.save(created)
            if (select) {
                store.select(created.id)
            }
            return RunConfigEntry(created, isCurrent = select || store.loadCurrent()?.id == created.id)
        }

        override fun update(
            target: String?,
            applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
        ): Pair<RunConfigEntry, Boolean> {
            val entry = RunConfigEditor.resolveTarget(list(), target)
            val updated = applyEdit(entry.configuration)
            val changed = RunConfigEditor.hasEditableChanges(entry.configuration, updated)
            if (changed) {
                store.save(updated.copy(generatedAt = System.currentTimeMillis()))
            }
            return RunConfigEntry(updated, entry.isCurrent) to changed
        }

        override fun delete(target: String): RunConfigDeleteResult {
            val entries = list()
            if (entries.size <= 1) {
                throw RunConfigValidationException("target", "Cannot delete the last remaining run configuration.")
            }
            val entry = RunConfigEditor.resolveTarget(entries, target)
            store.delete(entry.configuration.id)
            val remaining = list()
            val newCurrent = if (entry.isCurrent) {
                val next = remaining.first()
                store.select(next.configuration.id)
                next.configuration
            } else {
                remaining.firstOrNull { it.isCurrent }?.configuration ?: remaining.first().configuration
            }
            return RunConfigDeleteResult(
                deletedId = entry.configuration.id,
                deletedName = entry.configuration.name,
                newCurrentId = newCurrent.id,
                newCurrentName = newCurrent.name,
            )
        }
    }
}
