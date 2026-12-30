package com.sickworm.intellij.jugg.cmdline.standalone

import com.sickworm.intellij.jugg.cmdline.SettingsFileRule
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpc
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest
import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import com.sickworm.intellij.jugg.ai.mcp.McpProjectInfo
import com.sickworm.intellij.jugg.ai.mcp.McpToolCallResult
import com.sickworm.intellij.jugg.ai.mcp.McpToolsListResult
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.run.JuggDeployRunTaskRequest
import com.sickworm.intellij.jugg.deploy.run.LaunchResult
import com.sickworm.intellij.jugg.gradle.compile.RemoteGradleCompileClient
import com.sickworm.intellij.jugg.gradle.compile.RsyncCompatibleHelper
import com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationGenerator
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import com.sickworm.intellij.jugg.project.runtime.ProjectDirNormalizer
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.project.runtime.toCompileOptions
import com.sickworm.intellij.jugg.runtime.PluginInfoReader
import com.intellij.openapi.diagnostic.DefaultLogger
import com.sickworm.intellij.jugg.server.protocols.ModuleCustomConfig
import com.sickworm.intellij.jugg.server.protocols.ProjectCustomConfig
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.logger.JuggLogger
import org.junit.After
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StandaloneRuntimeTest {
    @get:Rule val settingsFileRule = SettingsFileRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var registry: StandaloneProjectRegistry? = null

    @After
    fun tearDown() {
        registry?.close()
    }

    @Test
    fun `standalone distribution exposes runtime version metadata`() {
        assertFalse(PluginInfoReader.getPluginVersion() == "unknown")
        assertTrue(PluginInfoReader.getPluginCompileTimestamp().isNotBlank())
    }

    @Test
    fun `daemon without projects preserves nullable settings over HTTP`() {
        val daemon = JuggDaemon()
        try {
            val port = daemon.start(emptyList())
            val connection = java.net.URL("http://localhost:$port/jugg-mcp").openConnection() as java.net.HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"settings","arguments":{"action":"list"}}}""".toByteArray()) }
            val response = connection.inputStream.use { com.google.gson.JsonParser.parseReader(it.reader()).asJsonObject }
            assertTrue(response.has("result"))
            assertFalse(response.has("error"))
            val structuredContent = response.getAsJsonObject("result").getAsJsonObject("structuredContent")
            assertFalse(structuredContent.has("errorCode"))
            val data = structuredContent.getAsJsonObject("data")
            val server = data.getAsJsonArray("items").first { it.asJsonObject["key"].asString == "serverUrl" }.asJsonObject
            assertTrue(server.has("value"))
            assertTrue(server["value"].isJsonNull)
            assertEquals(setOf("key", "value", "description"), server.keySet())
            assertFalse(com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager.settingsFile.exists())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `next standalone status applies global backup invalidation before baseline use`() {
        val project = temporaryFolder.newFolder("effects-project")
        val paths = JuggPathManager(project)
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-17", "build"))
        try {
            registry!!.initialize(project)
            val flag = paths.compileContextDbDir.resolve("complete_flag").apply { parentFile.mkdirs(); writeText("") }
            com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().set("isEnableBackupClasspath", "true", confirm = true)
            assertTrue(flag.exists())
            assertEquals("OK", call("status", mapOf("projectDir" to project.absolutePath)).structuredContent["status"])
            assertFalse(flag.exists())
            assertTrue(paths.settingsAppliedFile.exists())
            flag.parentFile.mkdirs(); flag.writeText("")
            call("status", mapOf("projectDir" to project.absolutePath))
            assertTrue(flag.exists())
        } finally {
            registry!!.close()
            registry = null
        }
    }

    @Test
    fun `global settings work with zero projects and explicit confirmation`() {
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-17", "build"))
        try {
            val failure = call("settings", mapOf("action" to "set", "key" to "isEnableBackupClasspath", "value" to "true"))
            assertEquals("CONFIRMATION_REQUIRED", failure.structuredContent["errorCode"])
            val success = call("settings", mapOf("action" to "set", "key" to "isEnableBackupClasspath", "value" to "true", "confirm" to true))
            assertEquals("OK", success.structuredContent["status"])
            assertEquals("global", success.data()["scope"])
            assertTrue(registry!!.getInitializedProjectDirs().isEmpty())
        } finally {
            registry?.close()
            registry = null
        }
    }

    @Test
    fun `registry serves version list projects and status without IDEA`() {
        val projectDir = temporaryFolder.newFolder("project")
        val runtimeInfo = RuntimeInfo(
            runtimeType = "standalone",
            runtimeVersion = "4.0",
            hostVersion = "java-11",
            buildTime = "build-1",
        )
        registry = StandaloneProjectRegistry(runtimeInfo).apply { initialize(projectDir) }

        val version = call("version")
        assertEquals("standalone", version.data()["runtimeType"])
        assertEquals("4.0", version.data()["runtimeVersion"])
        val expectedCapabilities = listOf(
            "version", "settings", "run-config", "cache", "export-apk", "list-projects", "compile", "deploy", "instrument", "gradle-build",
            "get-compile-status", "remote-command", "status",
            "restart", "report-prepare", "report-upload", "devices", "tap", "layout-dump", "view-locate",
            "view-inspect", "activity-stack", "wait-logs", "clean-reinstall",
        )
        assertEquals(expectedCapabilities, version.data()["capabilities"])

        val toolsResponse = registry!!.invokeMcp(McpJsonRpcRequest(method = McpJsonRpc.Method.ToolsList, id = 2))
        val tools = (toolsResponse.result as McpToolsListResult).tools.map { it.name }
        assertEquals(expectedCapabilities, tools)

        @Suppress("UNCHECKED_CAST")
        val projects = call("list-projects").data()["projects"] as List<McpProjectInfo>
        assertEquals(1, projects.size)
        assertEquals(ProjectDirNormalizer.normalizeProjectDir(projectDir.canonicalPath), projects.single().projectDir)
        assertEquals(projectDir.canonicalPath, registry!!.getInitializedProjectDirs().single().path)

        val status = call("status", mapOf("projectDir" to projectDir.absolutePath)).data()
        assertTrue(status["hasDevice"] is Boolean)
        assertEquals(false, status["isCompiling"])

        val exportBeforeBaseline = call("export-apk", mapOf("projectDir" to projectDir.absolutePath))
        assertEquals(false, exportBeforeBaseline.isError)
        assertEquals("ERROR", exportBeforeBaseline.structuredContent["status"])
        assertEquals("NO_DEPLOY_BASELINE", exportBeforeBaseline.structuredContent["errorCode"])
        assertEquals("noBaseline", exportBeforeBaseline.data()["reason"])
    }

    @Test
    fun `first standalone compile creates the current run configuration on demand`() {
        val projectDir = temporaryFolder.newFolder("project")
        val pathManager = JuggPathManager(projectDir)
        val moduleDir = projectDir.resolve("app")
        val app = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, "debug", buildDirRelativePath = ""),
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, Logger.getInstance("StandaloneRuntimeTest"))
            .save(JuggProjectInfo(linkedMapOf("app" to app), agpR8Classpath = null))
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1"))
        val runtime = registry!!.initialize(projectDir)

        runtime.juggConfigurationRunner.runFirstConfiguration(
            isRpcMode = true,
            isSkipDeploy = true,
            isAlwaysRestartApp = false,
        )

        val configuration = CliRunConfigurationStore(pathManager).loadCurrent()
        assertEquals("app", configuration?.moduleName)
        assertEquals("./gradlew :app:assembleDebug", configuration?.compileCommand)
    }

    @Test
    fun `cache copy initialization prepares the standalone run configuration first`() {
        val (projectDir, _, _) = createFullBuildProjectFixture("cache-copy-init")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1"))
        val runtime = registry!!.initialize(projectDir)
        val store = CliRunConfigurationStore(JuggPathManager(projectDir))

        assertNull(store.loadCurrent())
        val initResult = runtime.ensureProjectInitializedForCacheCopy()
        assertNull(initResult.errorMessage)
        assertNull(initResult.migrationSummary)

        val configuration = store.loadCurrent()
        assertNotNull(configuration)
        assertEquals(BuildTarget.APP, configuration.buildTarget)
    }

    @Test
    fun `cache copy initialization migrates the sibling selected androidTest configuration`() {
        val mainRepo = initGitRepositoryForCacheCopy("cache-copy-migration-main")
        val targetDir = addGitWorktreeForCacheCopy(mainRepo, "cache-copy-migration-target", "feature/cache-copy")
        val sourceStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val sourceConfiguration = CliRunConfigurationGenerator.generateForModuleIdentity(
            "app", "app", "debug", "app.apk",
        ).copy(buildTarget = BuildTarget.ANDROID_TEST)
        sourceStore.save(sourceConfiguration)
        sourceStore.select(sourceConfiguration.id)

        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1"))
        val runtime = registry!!.initialize(targetDir)
        val targetStore = CliRunConfigurationStore(JuggPathManager(targetDir))

        assertNull(targetStore.loadCurrent())
        val initResult = runtime.ensureProjectInitializedForCacheCopy()
        assertNull(initResult.errorMessage)
        assertTrue(initResult.migrationSummary.orEmpty().contains("Android test enabled"))
        assertEquals(BuildTarget.ANDROID_TEST, targetStore.loadCurrent()?.buildTarget)
    }

    @Test
    fun `standalone compile auto-recovers matching branch snapshot without invoking gradle`() {
        val projectDir = temporaryFolder.newFolder("standalone-auto-recover").canonicalFile
        File(projectDir, "settings.gradle").writeText("include ':app'\n")
        File(projectDir, "app/build.gradle").apply { parentFile.mkdirs(); writeText("// app\n") }
        File(projectDir, "app/src/main/java/com/demo/Main.kt").apply {
            parentFile.mkdirs()
            writeText("package com.demo\nclass Main\n")
        }
        val marker = projectDir.resolve("gradle_invoked.txt")
        val wrapper = if (isWindows) {
            projectDir.resolve("gradlew.bat").writeText(
                "@echo off\r\necho invoked > \"${marker.absolutePath}\"\r\nexit /b 1\r\n"
            )
            "gradlew.bat"
        } else {
            projectDir.resolve("gradlew").apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" > \"${marker.absolutePath}\"\nexit 1\n")
                setExecutable(true)
            }
            "./gradlew"
        }
        fun runGit(vararg args: String) {
            val proc = ProcessBuilder(listOf("git") + args)
                .directory(projectDir)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), "git ${args.joinToString(" ")} failed: $output")
        }
        runGit("init", "-b", "main")
        runGit("config", "user.email", "test@jugg.dev")
        runGit("config", "user.name", "Jugg Test")
        runGit("add", ".")
        runGit("commit", "-q", "-m", "Initial commit")

        val pathManager = JuggPathManager(projectDir)
        val compileCommand = "$wrapper :app:assembleDebug"
        val classesDir = File(projectDir, "app/build/tmp/kotlin-classes/debug").apply { mkdirs() }
        File(classesDir, "Main.class").writeBytes("compiled-main".toByteArray())
        val apkFile = File(projectDir, "app/build/outputs/apk/debug/app-debug.apk").also { target ->
            target.parentFile.mkdirs()
            ZipOutputStream(target.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write("apk-payload".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        val appModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            moduleRootDir = File(projectDir, "app"),
            projectRootDir = projectDir,
            sourceDirs = listOf(File(projectDir, "app/src/main/java")),
            resourceDirs = listOf(File(projectDir, "app/src/main/res")),
            assetsDirs = listOf(File(projectDir, "app/src/main/assets")),
            manifestFile = File(projectDir, "app/src/main/AndroidManifest.xml"),
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(projectDir, File(projectDir, "app"), "debug", buildDirRelativePath = ""),
            applicationId = "com.demo",
        )
        val testLogger = DefaultLogger("StandaloneAutoRecoverTest")
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, testLogger)
            .save(JuggProjectInfo(linkedMapOf("app" to appModule), agpR8Classpath = null))
        CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, testLogger).saveCompileContext(
            com.sickworm.intellij.jugg.deploy.FullBuildInfo(compileCommand, BuildTarget.APP, System.currentTimeMillis()),
            listOf(ApkInfo(listOf(ApkFileUnit("com.demo", "app", true, apkFile)), "com.demo")),
            mapOf("app" to appModule),
        )
        val head = (com.sickworm.intellij.jugg.git.GitManager.createGitManagerAndTrySearchParent(projectDir)
            as com.sickworm.intellij.jugg.git.GitManager).getLastCommitHash()!!
        com.sickworm.intellij.jugg.deploy.DeployHistoryData(head, emptyMap(), 0, emptyMap())
            .save(File(pathManager.deployHistoryDbDir, "deploy_history.json"))
        pathManager.historyProjectDirFile.parentFile.mkdirs()
        pathManager.historyProjectDirFile.writeText(projectDir.path)

        val configuration = CliRunConfigurationGenerator.generateForModule(appModule)
            .copy(compileCommand = compileCommand)
        CliRunConfigurationStore(pathManager).apply {
            save(configuration)
            select(configuration.id)
        }

        // Save snapshot via real MCP cache action.
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectDir)
        }
        val saveRes = call("cache", mapOf("projectDir" to projectDir.absolutePath, "action" to "save"))
        assertEquals("OK", saveRes.structuredContent["status"], saveRes.structuredContent.toString())
        registry!!.close()

        // Wipe active baseline to simulate cache loss after switching branches.
        pathManager.deployHistoryDbDir.deleteRecursively()
        pathManager.compileContextDbDir.deleteRecursively()
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectDir)
        }
        val beforeStatus = call("status", mapOf("projectDir" to projectDir.absolutePath))
        assertEquals(false, beforeStatus.data()["hasBeenFullCompiled"])

        // Real MCP compile auto-recovers snapshot and never invokes Gradle.
        val compileRes = call(
            "compile",
            mapOf("projectDir" to projectDir.absolutePath),
        )
        assertFalse(marker.exists(), "Gradle wrapper must not run during snapshot auto-recovery")
        val afterStatus = call("status", mapOf("projectDir" to projectDir.absolutePath))
        assertEquals(
            true,
            afterStatus.data()["hasBeenFullCompiled"],
            "Expected snapshot auto-recovery to restore baseline; compileRes=${compileRes.structuredContent}",
        )
        @Suppress("UNCHECKED_CAST")
        val runResult = compileRes.data()["runResult"] as? Map<String, Any?>
        if (runResult != null) {
            assertEquals(false, runResult["isGradleCompile"])
        }
    }

    @Test
    fun `standalone full build invokes gradle when run configuration exists without gradle project info`() {
        val projectDir = temporaryFolder.newFolder("handoff-missing-model")
        val pathManager = JuggPathManager(projectDir)
        val marker = projectDir.resolve("gradle_invoked.txt")
        val wrapper = if (isWindows) {
            projectDir.resolve("gradlew.bat").writeText(
                "@echo off\r\necho invoked > \"${marker.absolutePath}\"\r\nexit /b 1\r\n"
            )
            "gradlew.bat"
        } else {
            projectDir.resolve("gradlew").apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" > \"${marker.absolutePath}\"\nexit 1\n")
                setExecutable(true)
            }
            "./gradlew"
        }
        val configuration = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = "app",
            moduleName = "app",
            variant = "debug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        ).copy(compileCommand = "$wrapper :app:assembleDebug")
        CliRunConfigurationStore(pathManager).apply {
            save(configuration)
            select(configuration.id)
        }
        pathManager.configDir.mkdirs()
        pathManager.configDir.resolve("custom_config.json").writeText(
            com.google.gson.Gson().toJson(
                ProjectCustomConfig(
                    servers = null,
                    buildFileList = emptyList(),
                    buildFileRules = emptyList(),
                    dontFilterIgnoredFileRules = emptyList(),
                    moduleCustomConfigs = listOf(
                        ModuleCustomConfig(
                            moduleStdPath = "app",
                            customClasspath = listOf("libs/extra.jar"),
                            customSyncFilePath = emptyList(),
                            isDoNotIgnored = false,
                        ),
                    ),
                    customCompilers = emptyList(),
                    embeddedApksSearchRules = emptyList(),
                )
            )
        )
        assertFalse(pathManager.gradleProjectInfoFile.exists())
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1"))
        val runtime = registry!!.initialize(projectDir)

        val appResult = runtime.juggConfigurationRunner.runFirstConfiguration(
            isRpcMode = true,
            isSkipDeploy = true,
            isAlwaysRestartApp = false,
        )

        assertTrue(marker.exists(), "Expected APP full build to invoke Gradle instead of crashing with: ${appResult.errorMessage}")
        assertEquals(true, appResult.runResult?.isGradleCompile)
        assertFalse(appResult.errorMessage.orEmpty().contains("Project model is unavailable"))

        marker.delete()
        val androidTestResult = runtime.juggConfigurationRunner.runFirstConfigurationWithSpec(
            isRpcMode = true,
            isSkipDeploy = true,
            isAlwaysRestartApp = false,
            androidTestRunSpec = null,
            buildTargetOverride = BuildTarget.ANDROID_TEST,
            targetDeviceSerial = null,
        )

        assertTrue(marker.exists(), "Expected ANDROID_TEST full build to invoke Gradle instead of crashing with: ${androidTestResult.errorMessage}")
        assertEquals(true, androidTestResult.runResult?.isGradleCompile)
        assertFalse(androidTestResult.errorMessage.orEmpty().contains("Project model is unavailable"))
    }

    @Test
    fun `standalone accepts the selected remote profile and reports remote execution`() {
        val projectDir = temporaryFolder.newFolder("project")
        val pathManager = JuggPathManager(projectDir)
        val moduleDir = projectDir.resolve("app")
        val app = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, "debug", buildDirRelativePath = ""),
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, Logger.getInstance("StandaloneRuntimeTest"))
            .save(JuggProjectInfo(linkedMapOf("app" to app), agpR8Classpath = null))
        val configuration = CliRunConfigurationGenerator.generateForModule(app).copy(
            isRemoteCompile = true,
            remoteSshUser = "tester",
            remoteSshIp = "127.0.0.1",
            remoteSshPort = 1,
            syncMode = SyncMode.RSYNC_SIMPLE.modeName,
        )
        CliRunConfigurationStore(pathManager).apply {
            save(configuration)
            select(configuration.id)
        }
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectDir)
        }

        val statusResult = call("status", mapOf("projectDir" to projectDir.absolutePath))
        val compileResult = call("compile", mapOf("projectDir" to projectDir.absolutePath))

        assertEquals(configuration.id, CliRunConfigurationStore(pathManager).loadCurrent()?.id)
        assertEquals(true, CliRunConfigurationStore(pathManager).loadCurrent()?.isRemoteCompile)
        assertEquals("remote", statusResult.data()["executionType"])
        assertEquals("remote", compileResult.data()["executionType"])
        assertTrue(compileResult.data()["jobId"].toString().isNotBlank())
    }

    @Test
    fun `standalone credential input fails with a non interactive message`() {
        val runtimeInfo = RuntimeInfo("standalone", "4.0", "java-11", "build-1")
        val standaloneRegistry = StandaloneProjectRegistry(runtimeInfo)

        try {
            val error = assertFailsWith<JuggException> {
                StandalonePlatformApi(standaloneRegistry, runtimeInfo).showUserAndPasswordInputDialog(
                    content = "SSH Password or Key Path",
                    isPassword = true,
                )
            }

            assertTrue(error.message.orEmpty().contains("non-interactive"))
        } finally {
            standaloneRegistry.close()
        }
    }

    @Test
    fun `registry keeps one runtime per canonical project directory`() {
        val projectDir = temporaryFolder.newFolder("project")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1"))

        val first = registry!!.initialize(projectDir)
        val second = registry!!.initialize(projectDir.resolve("."))

        assertTrue(first === second)
        assertEquals(1, registry!!.getInitializedProjectDirs().size)
    }

    @Test
    fun `registry automatically initializes a project on its first valid request`() {
        val projectA = temporaryFolder.newFolder("project-a")
        val projectB = temporaryFolder.newFolder("project-b")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectA)
        }

        val status = call("status", mapOf("projectDir" to projectB.absolutePath))

        assertEquals("OK", status.structuredContent["status"])
        assertEquals(
            listOf(projectA.canonicalPath, projectB.canonicalPath),
            registry!!.getInitializedProjectDirs().map(File::getCanonicalPath),
        )
    }

    @Test
    fun `registry does not initialize a project for an invalid request`() {
        val projectA = temporaryFolder.newFolder("project-a")
        val projectB = temporaryFolder.newFolder("project-b")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectA)
        }

        val response = registry!!.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 1,
                params = mapOf(
                    "name" to "status",
                    "arguments" to mapOf("projectDir" to projectB.absolutePath, "unknown" to true),
                ),
            )
        )

        assertFalse(response.result == null)
        assertEquals(listOf(projectA.canonicalPath), registry!!.getInitializedProjectDirs().map(File::getCanonicalPath))
    }

    @Test
    fun `registry validates the tool before requiring project directory`() {
        val projectDir = temporaryFolder.newFolder("project")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectDir)
        }

        val missingName = registry!!.invokeMcp(
            McpJsonRpcRequest(method = McpJsonRpc.Method.ToolsCall, id = 1, params = emptyMap<String, Any?>())
        ).result as McpToolCallResult
        val unknownTool = call("unknown-tool")

        assertEquals(McpErrorCode.INVALID_PARAMS, missingName.structuredContent["errorCode"])
        assertTrue(missingName.content.first().text.contains("Tool name is required"))
        assertEquals(McpErrorCode.TOOL_NOT_FOUND, unknownTool.structuredContent["errorCode"])
    }

    @Test
    fun `failed automatic initialization does not affect registered projects`() {
        val projectA = temporaryFolder.newFolder("project-a")
        val missingProject = temporaryFolder.root.resolve("missing-project")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectA)
        }

        val failed = call("status", mapOf("projectDir" to missingProject.absolutePath))
        val existing = call("status", mapOf("projectDir" to projectA.absolutePath))

        assertEquals(McpErrorCode.PROJECT_NOT_INITIALIZED, failed.structuredContent["errorCode"])
        assertEquals("OK", existing.structuredContent["status"])
        assertEquals(listOf(projectA.canonicalPath), registry!!.getInitializedProjectDirs().map(File::getCanonicalPath))
    }

    @Test
    fun `initializing one project does not block requests for another project`() {
        val projectA = temporaryFolder.newFolder("project-a")
        val projectB = temporaryFolder.newFolder("project-b")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectA)
        }
        val executor = Executors.newFixedThreadPool(3)
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val lockHolder = holdProjectLock(projectB, executor, lockHeld, releaseLock)

        try {
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS))
            val initialization = executor.submit<StandaloneProjectRuntime> { registry!!.initialize(projectB) }
            Thread.sleep(100)
            assertFalse(initialization.isDone)

            val compileStatus = executor.submit<McpToolCallResult> {
                call(
                    "get-compile-status",
                    mapOf("projectDir" to projectA.absolutePath, "jobId" to "missing-job"),
                )
            }.get(2, TimeUnit.SECONDS)

            assertEquals("ERROR", compileStatus.structuredContent["status"])
            releaseLock.countDown()
            initialization.get(2, TimeUnit.SECONDS)
        } finally {
            releaseLock.countDown()
            lockHolder.get(2, TimeUnit.SECONDS)
            executor.shutdownNow()
        }
    }

    @Test
    fun `interrupted automatic initialization cleans resources and can retry`() {
        val projectA = temporaryFolder.newFolder("project-a")
        val projectB = temporaryFolder.newFolder("project-b")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectA)
        }
        val executor = Executors.newSingleThreadExecutor()
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val lockHolder = holdProjectLock(projectB, executor, lockHeld, releaseLock)
        val failure = AtomicReference<Throwable>()

        try {
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS))
            val initializationThread = thread(name = "standalone-project-initialization") {
                try {
                    registry!!.initialize(projectB)
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            waitUntilBlocked(initializationThread)
            initializationThread.interrupt()
            initializationThread.join(2_000)

            assertTrue(failure.get() is InterruptedException)
            assertFailsWith<IllegalAccessException> {
                JuggLogger.getInstance(projectB.canonicalPath, "StandaloneRuntimeTest")
            }

            releaseLock.countDown()
            lockHolder.get(2, TimeUnit.SECONDS)
            assertEquals(projectB.canonicalPath, registry!!.initialize(projectB).projectDir)
        } finally {
            releaseLock.countDown()
            lockHolder.get(2, TimeUnit.SECONDS)
            executor.shutdownNow()
        }
    }

    @Test
    fun `construction failure cleans resources and can retry`() {
        val projectA = temporaryFolder.newFolder("project-a")
        val projectB = temporaryFolder.newFolder("project-b")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1")).apply {
            initialize(projectA)
        }
        val runtimeLockFile = JuggPathManager(projectB).runtimeLockFile
        assertTrue(runtimeLockFile.mkdirs())

        val failure = runCatching { registry!!.initialize(projectB) }.exceptionOrNull()

        assertTrue(failure != null)
        assertFailsWith<IllegalAccessException> {
            JuggLogger.getInstance(projectB.canonicalPath, "StandaloneRuntimeTest")
        }
        assertTrue(runtimeLockFile.delete())
        assertEquals(projectB.canonicalPath, registry!!.initialize(projectB).projectDir)
    }

    @Test
    fun `standalone runtime exposes its dedicated compile log path`() {
        val projectDir = temporaryFolder.newFolder("project")
        registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "4.0", "java-11", "build-1"))

        val runtime = registry!!.initialize(projectDir)

        assertEquals(JuggPathManager(projectDir).standaloneCliLogDir.resolve("compile_latest.log").absolutePath,
            runtime.compileLatestLogPath)
    }

    @Test
    fun `standalone deploy environment tracks direct overlay setting dynamically`() {
        val environment = StandaloneDeployEnvironment(
            org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java),
            org.mockito.Mockito.mock(CompileContextManager::class.java),
            Logger.getInstance("StandaloneRuntimeTest"),
            "adb",
        )

        assertTrue(environment.isDirectOverlayEnabled)

        com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().set("isEnableDirectOverlayDeploy", "false")
        assertFalse(environment.isDirectOverlayEnabled)

        com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().set("isEnableDirectOverlayDeploy", "true")
        assertTrue(environment.isDirectOverlayEnabled)
    }

    @Test
    fun `standalone deploy environment reports no relaunch activity issues on Android 15 and newer`() {
        val logger = Logger.getInstance("StandaloneRuntimeTest")
        val environment = StandaloneDeployEnvironment(
            org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java),
            org.mockito.Mockito.mock(CompileContextManager::class.java),
            logger,
            "adb",
        )

        listOf(34, 35, 36).forEach { apiLevel ->
            val adb = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.IDeviceAdb::class.java)
            org.mockito.Mockito.`when`(adb.api).thenReturn(apiLevel)
            assertFalse(
                environment.hasRelaunchActivityIssues(adb, logger),
                "Expected Quail standalone deployer not to report pre-Meerkat relaunch activity issues on API $apiLevel",
            )
        }
    }

    @Test
    fun `standalone deploy environment tolerates absent package during clearAppData and uninstall`() {
        val device = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.api.IDevice::class.java)
        val operations = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager.StandaloneDeviceOperations::class.java)
        val deviceManager = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java)
        org.mockito.Mockito.`when`(deviceManager.deviceOperations(device)).thenReturn(operations)
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.missing")).thenReturn("Failed")
        org.mockito.Mockito.`when`(operations.shell("pm path com.example.missing")).thenReturn("")
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.missing")).thenReturn("Failure [DELETE_FAILED_INTERNAL_ERROR]")
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.notinstalled")).thenReturn("Failure [not installed for 0]")
        org.mockito.Mockito.`when`(operations.shell("pm path com.example.notinstalled")).thenReturn("")
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.unknown")).thenReturn("Failure [Unknown package: com.example.unknown]")
        org.mockito.Mockito.`when`(operations.shell("pm path com.example.unknown")).thenReturn("")
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.installed")).thenReturn("Success")
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.installed")).thenReturn("Success")

        val testLogger = Logger.getInstance("StandaloneRuntimeTest")
        val environment = StandaloneDeployEnvironment(
            deviceManager,
            org.mockito.Mockito.mock(CompileContextManager::class.java),
            testLogger,
            "adb",
        )

        environment.clearAppData(device, "com.example.missing", testLogger)
        environment.uninstall(device, "com.example.missing", testLogger)
        environment.uninstall(device, "com.example.notinstalled", testLogger)
        environment.uninstall(device, "com.example.unknown", testLogger)
        environment.clearAppData(device, "com.example.installed", testLogger)
        environment.uninstall(device, "com.example.installed", testLogger)

        org.mockito.Mockito.verify(operations, org.mockito.Mockito.never()).shell("pm path com.example.installed")
    }

    @Test
    fun `standalone deploy environment throws on real errors during clearAppData and uninstall`() {
        val device = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.api.IDevice::class.java)
        val operations = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager.StandaloneDeviceOperations::class.java)
        val deviceManager = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java)
        org.mockito.Mockito.`when`(deviceManager.deviceOperations(device)).thenReturn(operations)
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.installed")).thenReturn("Failed")
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.installed")).thenReturn("Failure [DELETE_FAILED_INTERNAL_ERROR]")
        org.mockito.Mockito.`when`(operations.shell("pm path com.example.installed")).thenReturn("package:/data/app/com.example.installed/base.apk")
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.denied")).thenReturn("SecurityException: Permission Denial")
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.restricted")).thenReturn("Failure [DELETE_FAILED_USER_RESTRICTED]")
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.empty")).thenReturn("")
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.pmbroken")).thenReturn("Failed")
        org.mockito.Mockito.`when`(operations.shell("pm path com.example.pmbroken")).thenReturn("Error: Could not access the Package Manager.")
        org.mockito.Mockito.`when`(operations.shell("pm clear com.example.offline")).thenAnswer { throw java.io.IOException("device offline") }
        org.mockito.Mockito.`when`(operations.shell("pm uninstall com.example.offline")).thenAnswer { throw java.io.IOException("device offline") }

        val testLogger = Logger.getInstance("StandaloneRuntimeTest")
        val environment = StandaloneDeployEnvironment(
            deviceManager,
            org.mockito.Mockito.mock(CompileContextManager::class.java),
            testLogger,
            "adb",
        )

        assertFailsWith<IllegalStateException> { environment.clearAppData(device, "com.example.installed", testLogger) }
        assertFailsWith<IllegalStateException> { environment.uninstall(device, "com.example.installed", testLogger) }
        assertFailsWith<IllegalStateException> { environment.clearAppData(device, "com.example.denied", testLogger) }
        assertFailsWith<IllegalStateException> { environment.uninstall(device, "com.example.restricted", testLogger) }
        assertFailsWith<IllegalStateException> { environment.clearAppData(device, "com.example.empty", testLogger) }
        assertFailsWith<IllegalStateException> { environment.clearAppData(device, "com.example.pmbroken", testLogger) }
        assertFailsWith<java.io.IOException> { environment.clearAppData(device, "com.example.offline", testLogger) }
        assertFailsWith<java.io.IOException> { environment.uninstall(device, "com.example.offline", testLogger) }
    }

    @Test
    fun `standalone deploy environment launches instrumentation tests and reports pass or failure`() {
        val projectDir = temporaryFolder.newFolder("instrument-launch-project")
        val device = Mockito.mock(com.sickworm.intellij.jugg.deploy.api.IDevice::class.java)
        Mockito.`when`(device.serialNumber).thenReturn("emulator-5554")
        var statusCode = 0
        val operations = Mockito.mock(
            com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager.StandaloneDeviceOperations::class.java,
        ) { call ->
            when (call.method.name) {
                "getSerial" -> "emulator-5554"
                "getDisplayName" -> "Pixel_9"
                "getApi" -> 35
                "isOnline" -> true
                "shell" -> ""
                "shellStreaming" -> {
                    val cmd = call.getArgument<String>(0)
                    @Suppress("UNCHECKED_CAST")
                    val consumer = call.getArgument<(String) -> Unit>(1)
                    if (cmd.startsWith("am instrument")) {
                        consumer("INSTRUMENTATION_STATUS: class=com.example.FooTest")
                        consumer("INSTRUMENTATION_STATUS: test=testBar")
                        consumer("INSTRUMENTATION_STATUS_CODE: 1")
                        consumer("INSTRUMENTATION_STATUS: class=com.example.FooTest")
                        consumer("INSTRUMENTATION_STATUS: test=testBar")
                        if (statusCode != 0) {
                            consumer("INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: boom")
                        }
                        consumer("INSTRUMENTATION_STATUS_CODE: $statusCode")
                        consumer("INSTRUMENTATION_CODE: 1")
                    }
                    null
                }
                else -> org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        val deviceManager = Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java)
        Mockito.`when`(deviceManager.deviceOperations(device)).thenReturn(operations)
        val compileContextManager = Mockito.mock(CompileContextManager::class.java)
        Mockito.`when`(compileContextManager.getProjectInfo()).thenReturn(JuggProjectInfo(emptyMap(), agpR8Classpath = null))

        val infoLogs = mutableListOf<String>()
        val recordingLogger = object : DefaultLogger("StandaloneRuntimeTest") {
            override fun info(message: String?) {
                if (message != null) infoLogs.add(message)
            }
        }
        val options = CliRunConfigurationGenerator.generateForModuleIdentity("app", "app", "debug", "app.apk")
            .toCompileOptions(JuggPathManager(projectDir))
        val uiHandler = StandaloneCompileUiHandler(
            options, isSkipDeploy = false, isAlwaysRestartApp = false, isRpcMode = true,
            targetDeviceSerial = null, isForceGradleCompile = false, logger = recordingLogger,
        )
        val testApk = ApkInfo(
            files = listOf(ApkFileUnit("com.example.app.test", "", true, projectDir.resolve("test.apk"))),
            applicationId = "com.example.app.test",
            instrumentationTargetPackage = "com.example.app",
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner",
        )
        val data = JuggDeployData.forInstall(listOf(testApk))
        val request = JuggDeployRunTaskRequest(
            device = device,
            data = data,
            compileUiHandler = uiHandler,
            androidTestRunSpec = AndroidTestRunSpec("com.example.FooTest", "testBar"),
        )
        val environment = StandaloneDeployEnvironment(deviceManager, compileContextManager, recordingLogger, "adb")

        val passResult = environment.launchAndroidTest(request, data, LaunchResult(true, 0, null, emptyMap()))
        assertNull(passResult)
        assertTrue(infoLogs.any { it.contains("1 passed, 0 failed, 0 ignored") }, "Expected pass summary in logs: $infoLogs")

        infoLogs.clear()
        statusCode = -2
        val failResult = environment.launchAndroidTest(request, data, LaunchResult(true, 0, null, emptyMap()))
        assertNotNull(failResult)
        assertFalse(failResult.success)
        assertEquals("Instrumentation test run reported failures.", failResult.consoleError)
        assertTrue(infoLogs.any { it.contains("AssertionError: boom") }, "Expected failure stack in logs: $infoLogs")
        assertTrue(infoLogs.any { it.contains("0 passed, 1 failed, 0 ignored") }, "Expected fail summary in logs: $infoLogs")
    }

    @Test
    fun `standalone deploy environment suppresses warnings on expected streaming stop and avoids duplicate deploy logs`() {
        val projectDir = temporaryFolder.newFolder("streaming-stop-project")
        val device = Mockito.mock(com.sickworm.intellij.jugg.deploy.api.IDevice::class.java)
        val streamingErrors = mapOf(
            "logcat-interrupted" to java.io.InterruptedIOException("interrupted"),
            "logcat-canceled" to java.io.IOException("receiver closed"),
            "logcat-offline" to java.io.IOException("device offline"),
        )
        val operations = Mockito.mock(
            com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager.StandaloneDeviceOperations::class.java,
        ) { call ->
            if (call.method.name == "shellStreaming") {
                throw streamingErrors.getValue(call.getArgument<String>(0))
            }
            org.mockito.Answers.RETURNS_DEFAULTS.answer(call)
        }
        val deviceManager = Mockito.mock(com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java)
        Mockito.`when`(deviceManager.deviceOperations(device)).thenReturn(operations)
        val compileContextManager = Mockito.mock(CompileContextManager::class.java)

        val infoLogs = mutableListOf<String>()
        val debugLogs = mutableListOf<String>()
        val warnLogs = mutableListOf<String>()
        val recordingLogger = object : DefaultLogger("StandaloneRuntimeTest") {
            override fun info(message: String?) {
                if (message != null) infoLogs.add(message)
            }
            override fun debug(message: String?, t: Throwable?) {
                if (message != null) debugLogs.add(message)
            }
            override fun warn(message: String?, t: Throwable?) {
                if (message != null) warnLogs.add(message)
            }
        }
        val environment = StandaloneDeployEnvironment(deviceManager, compileContextManager, recordingLogger, "adb")
        val options = CliRunConfigurationGenerator.generateForModuleIdentity("app", "app", "debug", "app.apk")
            .toCompileOptions(JuggPathManager(projectDir))
        val uiHandler = StandaloneCompileUiHandler(
            options, isSkipDeploy = false, isAlwaysRestartApp = false, isRpcMode = true,
            targetDeviceSerial = null, isForceGradleCompile = false, logger = recordingLogger,
        )

        environment.onDeployMessage("Applying changes...", uiHandler)
        assertEquals(listOf("Applying changes..."), infoLogs)
        assertEquals("Applying changes...", uiHandler.indicatorText)

        val adb = environment.createDeviceAdb(device, recordingLogger)

        assertEquals(-1, adb.execAdbShellCmdStreaming("logcat-interrupted", {}) { false })
        assertTrue(warnLogs.isEmpty(), "InterruptedIOException must not log warn: $warnLogs")
        assertTrue(debugLogs.any { it.contains("adb streaming stopped: logcat-interrupted") })

        assertEquals(-1, adb.execAdbShellCmdStreaming("logcat-canceled", {}) { true })
        assertTrue(warnLogs.isEmpty(), "Canceled streaming stop must not log warn: $warnLogs")
        assertTrue(debugLogs.any { it.contains("adb streaming stopped: logcat-canceled") })

        assertEquals(-1, adb.execAdbShellCmdStreaming("logcat-offline", {}) { false })
        assertTrue(warnLogs.any { it.contains("adb streaming failed: logcat-offline") })
    }

    @Test
    fun `runStandaloneDaemon logs startup failure restores stdio and releases lease`() {
        val projectDir = temporaryFolder.newFolder("broken-startup-project")
        val canonicalProjectDir = projectDir.canonicalFile
        val runtimeLockFile = JuggPathManager(canonicalProjectDir).runtimeLockFile
        assertTrue(runtimeLockFile.mkdirs())

        val originalOut = System.out
        val originalErr = System.err
        val outAfterRun: java.io.PrintStream
        val errAfterRun: java.io.PrintStream
        val failure = try {
            runCatching {
                runStandaloneDaemon(arrayOf("--project-dir", projectDir.absolutePath))
            }.exceptionOrNull()
        } finally {
            outAfterRun = System.out
            errAfterRun = System.err
            System.setOut(originalOut)
            System.setErr(originalErr)
        }

        assertTrue(failure != null, "Expected standalone daemon startup to fail when runtime.lock is a directory")
        assertTrue(outAfterRun === originalOut, "System.out must be restored after daemon exit")
        assertTrue(errAfterRun === originalErr, "System.err must be restored after daemon exit")

        val startupLogFile = JuggPathManager(canonicalProjectDir).standaloneCliLogDir.resolve("standalone_startup.0.log")
        assertTrue(startupLogFile.isFile, "Expected startup log file at $startupLogFile")
        val startupLogText = startupLogFile.readText()
        assertTrue(
            startupLogText.contains(failure.javaClass.simpleName),
            "Startup log must record uncaught startup exception before disposal, got: $startupLogText",
        )
        assertFalse(
            ProcessHandle.current().pid() in com.sickworm.intellij.jugg.project.runtime.JuggProcessLease.liveProcesses(
                "standalone",
                com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager.rootDir,
            ),
            "Standalone process lease must be released when startup fails",
        )
    }

    @Test
    fun `daemon idle timeout stops server releases lease and does not self-interrupt registry close`() {
        val projectDir = temporaryFolder.newFolder("idle-exit-project")
        val logKey = projectDir.canonicalFile.absolutePath
        val closeLogObserved = AtomicBoolean(false)
        val interruptedDuringRegistryClose = AtomicBoolean(true)
        val listener = onProjectCloseLog {
            closeLogObserved.set(true)
            interruptedDuringRegistryClose.set(Thread.currentThread().isInterrupted)
        }
        val daemon = JuggDaemon(idleTimeoutMillis = 100, idleRecheckMillis = 150)
        val currentPid = ProcessHandle.current().pid()
        var awaitThread: Thread? = null

        try {
            daemon.start(listOf(projectDir))
            JuggLogger.listenProjectLog(logKey, listener)
            assertTrue(McpLocalServer.isRunning())
            assertTrue(currentPid in JuggProcessLease.liveProcesses("standalone", JuggGlobalPathManager.rootDir))

            awaitThread = thread(isDaemon = true, name = "test-daemon-idle-await") {
                daemon.awaitTermination()
            }
            awaitThread.join(3_000)

            assertFalse(awaitThread.isAlive, "daemon.awaitTermination() should return after idle shutdown")
            assertTrue(closeLogObserved.get(), "registry.close() should run during idle shutdown")
            assertFalse(
                interruptedDuringRegistryClose.get(),
                "idle shutdown must not self-interrupt the timer thread before registry.close()",
            )
            assertFalse(McpLocalServer.isRunning())
            assertFalse(currentPid in JuggProcessLease.liveProcesses("standalone", JuggGlobalPathManager.rootDir))
        } finally {
            awaitThread?.interrupt()
            runCatching { JuggLogger.stopListenProjectLog(logKey, listener) }
            runCatching { daemon.close() }
        }
    }

    @Test
    fun `daemon close releases lease and unblocks awaitTermination when registry close throws`() {
        val projectDir = temporaryFolder.newFolder("direct-close-failure-project")
        val logKey = projectDir.canonicalFile.absolutePath
        val failingListener = onProjectCloseLog {
            throw IllegalStateException("Simulated project close failure")
        }
        val daemon = JuggDaemon()
        val currentPid = ProcessHandle.current().pid()
        var awaitThread: Thread? = null

        try {
            daemon.start(listOf(projectDir))
            JuggLogger.listenProjectLog(logKey, failingListener)
            assertTrue(McpLocalServer.isRunning())
            assertTrue(currentPid in JuggProcessLease.liveProcesses("standalone", JuggGlobalPathManager.rootDir))

            val error = assertFailsWith<IllegalStateException> {
                daemon.close()
            }
            assertEquals("Simulated project close failure", error.message)
            assertFalse(McpLocalServer.isRunning())
            assertFalse(
                currentPid in JuggProcessLease.liveProcesses("standalone", JuggGlobalPathManager.rootDir),
                "processLease must still be released when registry.close() throws",
            )

            awaitThread = thread(isDaemon = true, name = "test-daemon-direct-close-await") {
                daemon.awaitTermination()
            }
            awaitThread.join(1_000)
            assertFalse(
                awaitThread.isAlive,
                "stoppedLatch must still count down when registry.close() throws",
            )
        } finally {
            awaitThread?.interrupt()
            runCatching { JuggLogger.stopListenProjectLog(logKey, failingListener) }
            runCatching { daemon.close() }
        }
    }

    @Test
    fun `daemon idle shutdown releases lease and unblocks awaitTermination when registry close throws`() {
        val projectDir = temporaryFolder.newFolder("idle-close-failure-project")
        val logKey = projectDir.canonicalFile.absolutePath
        val failingListener = onProjectCloseLog {
            throw IllegalStateException("Simulated idle project close failure")
        }
        val daemon = JuggDaemon(idleTimeoutMillis = 100, idleRecheckMillis = 150)
        val currentPid = ProcessHandle.current().pid()
        var awaitThread: Thread? = null

        try {
            daemon.start(listOf(projectDir))
            JuggLogger.listenProjectLog(logKey, failingListener)
            assertTrue(McpLocalServer.isRunning())
            assertTrue(currentPid in JuggProcessLease.liveProcesses("standalone", JuggGlobalPathManager.rootDir))

            awaitThread = thread(isDaemon = true, name = "test-daemon-idle-failure-await") {
                daemon.awaitTermination()
            }
            awaitThread.join(3_000)

            assertFalse(
                awaitThread.isAlive,
                "daemon.awaitTermination() must not hang when idle shutdown hits a registry.close() failure",
            )
            assertFalse(McpLocalServer.isRunning())
            assertFalse(
                currentPid in JuggProcessLease.liveProcesses("standalone", JuggGlobalPathManager.rootDir),
                "processLease must be released even if idle shutdown hits a registry.close() failure",
            )
        } finally {
            awaitThread?.interrupt()
            runCatching { JuggLogger.stopListenProjectLog(logKey, failingListener) }
            runCatching { daemon.close() }
        }
    }

    @Test
    fun `standalone project services share one apply changes executor with deploy environment`() {
        val projectDir = temporaryFolder.newFolder("shared-executor-project")
        val sdkDir = temporaryFolder.newFolder("fake-android-sdk")
        val platformToolsDir = File(sdkDir, "platform-tools").apply { mkdirs() }
        File(platformToolsDir, "adb").createNewFile()
        File(platformToolsDir, "adb.exe").createNewFile()
        File(projectDir, "local.properties").writeText("sdk.dir=${sdkDir.absolutePath.replace("\\", "\\\\")}\n")

        org.mockito.Mockito.mockConstruction(
            com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceManager::class.java,
        ) { deviceManager, _ ->
            org.mockito.Mockito.`when`(deviceManager.adbExecutablePath).thenReturn("adb")
        }.use {
            org.mockito.Mockito.mockConstruction(
                com.sickworm.intellij.jugg.deploy.run.StandaloneApplyChangesExecutor::class.java,
            ).use { executors ->
                val services = StandaloneProjectServices(
                    projectDir = projectDir,
                    runtimeInfo = RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
                    activity = StandaloneDaemonActivity(),
                    resources = StandaloneProjectResources(),
                )
                try {
                    val environment = services.deployEnvironment()
                    assertEquals(1, executors.constructed().size)
                    kotlin.test.assertSame(executors.constructed().single(), environment.applyChangesExecutor)
                } finally {
                    services.close()
                }
            }
        }
    }

    @Test
    fun `initAfterFullBuild backs up local classpath when isEnableBackupClasspath is enabled`() {
        val logger = Logger.getInstance("StandaloneRuntimeTest")
        RsyncCompatibleHelper.init(logger)
        Assume.assumeTrue("rsync backup classpath requires POSIX rsync", !isWindows && RsyncCompatibleHelper.isCompatible)

        val (projectDir, app, apkFile) = createFullBuildProjectFixture("backup-classpath-project")
        val compiledClass = projectDir.resolve("app/build/intermediates/javac/debug/classes/com/example/App.class").apply {
            parentFile.mkdirs()
            writeText("compiled-class-bytes")
        }
        JuggSettingsEditor().set("isEnableBackupClasspath", "true", confirm = true)

        val services = StandaloneProjectServices(
            projectDir,
            RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
            StandaloneDaemonActivity(),
            StandaloneProjectResources(),
        )
        try {
            services.deployTargetManager.setApks(listOf(ApkInfo(apkFile, "com.example.app")))
            val options = CliRunConfigurationGenerator.generateForModule(app).toCompileOptions(services.pathManager)

            services.initAfterFullBuild(System.currentTimeMillis(), options)

            val backupRoot = services.pathManager.localClasspathStoragePathManager.classpathDir.resolve(projectDir.name)
            val backedUpClass = backupRoot.resolve("app/build/intermediates/javac/debug/classes/com/example/App.class")
            assertTrue(compiledClass.isFile)
            assertTrue(backedUpClass.isFile, "Expected local classpath backup file at $backedUpClass")
            assertEquals("compiled-class-bytes", backedUpClass.readText())
            val persisted = CompileContextDb(
                services.pathManager.juggRootDir,
                services.pathManager.compileContextDbDir,
                logger,
            ).getCompileBuildPathInfoFromDb()
            assertEquals(
                backupRoot.canonicalPath,
                persisted?.moduleBuildPathInfos?.get("app")?.projectRootDir?.canonicalPath,
            )
            assertNotNull(services.compilerHelper.juggCompiler)
        } finally {
            services.close()
        }
    }

    @Test
    fun `initAfterFullBuild waits for remote init fetches classpath and copies generated sources locally`() {
        val logger = Logger.getInstance("StandaloneRuntimeTest")
        val (projectDir, app, apkFile) = createFullBuildProjectFixture("remote-full-build-project")
        val remoteClasspathRoot = temporaryFolder.newFolder("remote-classpath-root")
        val remoteGeneratedFile = remoteClasspathRoot
            .resolve("app/build/generated/source/buildConfig/debug/BuildConfig.java")
            .apply {
                parentFile.mkdirs()
                writeText("public final class BuildConfig {}")
            }
        val localGeneratedFile = projectDir.resolve("app/build/generated/source/buildConfig/debug/BuildConfig.java")
        assertFalse(localGeneratedFile.exists())

        Mockito.mockConstruction(GradleProjectInfoLocalFetchManager::class.java) { mock, _ ->
            Mockito.`when`(mock.waitForRemoteInitUpdate()).thenReturn(true)
        }.use { fetchManagers ->
            Mockito.mockConstruction(RemoteGradleCompileClient::class.java) { mock, _ ->
                Mockito.`when`(mock.fetchClasspathResult(Mockito.anyList())).thenReturn(remoteClasspathRoot)
            }.use { remoteClients ->
                val services = StandaloneProjectServices(
                    projectDir,
                    RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
                    StandaloneDaemonActivity(),
                    StandaloneProjectResources(),
                )
                try {
                    services.deployTargetManager.setApks(listOf(ApkInfo(apkFile, "com.example.app")))
                    val remoteOptions = CliRunConfigurationGenerator.generateForModule(app).copy(
                        isRemoteCompile = true,
                        remoteSshUser = "tester",
                        remoteSshIp = "127.0.0.1",
                        remoteSshPort = 1,
                        syncMode = SyncMode.RSYNC_SIMPLE.modeName,
                    ).toCompileOptions(services.pathManager)

                    services.initAfterFullBuild(System.currentTimeMillis(), remoteOptions)

                    assertEquals(1, remoteClients.constructed().size, "Expected remote client to fetch classpath")
                    val order = Mockito.inOrder(fetchManagers.constructed().single(), remoteClients.constructed().single())
                    order.verify(fetchManagers.constructed().single()).waitForRemoteInitUpdate()
                    order.verify(remoteClients.constructed().single()).fetchClasspathResult(Mockito.anyList())
                    assertTrue(remoteGeneratedFile.isFile)
                    assertTrue(localGeneratedFile.isFile, "Expected remote generated source copied locally to $localGeneratedFile")
                    assertEquals("public final class BuildConfig {}", localGeneratedFile.readText())
                    val persisted = CompileContextDb(
                        services.pathManager.juggRootDir,
                        services.pathManager.compileContextDbDir,
                        logger,
                    ).getCompileBuildPathInfoFromDb()
                    assertEquals(
                        remoteClasspathRoot.canonicalPath,
                        persisted?.moduleBuildPathInfos?.get("app")?.projectRootDir?.canonicalPath,
                    )
                    assertNotNull(services.compilerHelper.juggCompiler)
                } finally {
                    services.close()
                }
            }
        }
    }

    @Test
    fun `initAfterFullBuild does not commit local baseline when remote init wait or classpath fetch fails`() {
        val logger = Logger.getInstance("StandaloneRuntimeTest")

        // Case 1: remote init wait cancelled/closed
        run {
            val (projectDir, app, apkFile) = createFullBuildProjectFixture("remote-wait-closed-project")
            Mockito.mockConstruction(GradleProjectInfoLocalFetchManager::class.java) { mock, _ ->
                Mockito.`when`(mock.waitForRemoteInitUpdate()).thenReturn(false)
            }.use { fetchManagers ->
                Mockito.mockConstruction(RemoteGradleCompileClient::class.java).use { remoteClients ->
                    val services = StandaloneProjectServices(
                        projectDir,
                        RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
                        StandaloneDaemonActivity(),
                        StandaloneProjectResources(),
                    )
                    try {
                        val sentinel = services.pathManager.compileRootDir.resolve("incremental/keep.txt").apply {
                            parentFile.mkdirs()
                            writeText("keep")
                        }
                        services.deployTargetManager.setApks(listOf(ApkInfo(apkFile, "com.example.app")))
                        val remoteOptions = CliRunConfigurationGenerator.generateForModule(app).copy(
                            isRemoteCompile = true,
                            remoteSshUser = "tester",
                            remoteSshIp = "127.0.0.1",
                            remoteSshPort = 1,
                            syncMode = SyncMode.RSYNC_SIMPLE.modeName,
                        ).toCompileOptions(services.pathManager)

                        services.initAfterFullBuild(System.currentTimeMillis(), remoteOptions)

                        Mockito.verify(fetchManagers.constructed().single()).waitForRemoteInitUpdate()
                        assertEquals(0, remoteClients.constructed().size)
                        assertNull(services.compilerHelper.juggCompiler)
                        assertNull(
                            CompileContextDb(
                                services.pathManager.juggRootDir,
                                services.pathManager.compileContextDbDir,
                                logger,
                            ).getCompileBuildPathInfoFromDb()
                        )
                        assertTrue(sentinel.isFile, "Previous compile root should be preserved when remote init wait aborts")
                    } finally {
                        services.close()
                    }
                }
            }
        }

        // Case 2: remote classpath fetch fails (returns null)
        run {
            val (projectDir, app, apkFile) = createFullBuildProjectFixture("remote-fetch-failed-project")
            Mockito.mockConstruction(GradleProjectInfoLocalFetchManager::class.java) { mock, _ ->
                Mockito.`when`(mock.waitForRemoteInitUpdate()).thenReturn(true)
            }.use { fetchManagers ->
                Mockito.mockConstruction(RemoteGradleCompileClient::class.java) { mock, _ ->
                    Mockito.`when`(mock.fetchClasspathResult(Mockito.anyList())).thenReturn(null)
                }.use { remoteClients ->
                    val services = StandaloneProjectServices(
                        projectDir,
                        RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
                        StandaloneDaemonActivity(),
                        StandaloneProjectResources(),
                    )
                    try {
                        val sentinel = services.pathManager.compileRootDir.resolve("incremental/keep.txt").apply {
                            parentFile.mkdirs()
                            writeText("keep")
                        }
                        services.deployTargetManager.setApks(listOf(ApkInfo(apkFile, "com.example.app")))
                        val remoteOptions = CliRunConfigurationGenerator.generateForModule(app).copy(
                            isRemoteCompile = true,
                            remoteSshUser = "tester",
                            remoteSshIp = "127.0.0.1",
                            remoteSshPort = 1,
                            syncMode = SyncMode.RSYNC_SIMPLE.modeName,
                        ).toCompileOptions(services.pathManager)

                        services.initAfterFullBuild(System.currentTimeMillis(), remoteOptions)

                        Mockito.verify(fetchManagers.constructed().single()).waitForRemoteInitUpdate()
                        assertEquals(1, remoteClients.constructed().size)
                        Mockito.verify(remoteClients.constructed().single()).fetchClasspathResult(Mockito.anyList())
                        assertNull(services.compilerHelper.juggCompiler)
                        assertNull(
                            CompileContextDb(
                                services.pathManager.juggRootDir,
                                services.pathManager.compileContextDbDir,
                                logger,
                            ).getCompileBuildPathInfoFromDb()
                        )
                        assertTrue(sentinel.isFile, "Previous compile root should be preserved when remote classpath fetch fails")
                    } finally {
                        services.close()
                    }
                }
            }
        }

        // Case 3: remote classpath fetch throws (e.g. unlogged-in remote client after session drop)
        run {
            val (projectDir, app, apkFile) = createFullBuildProjectFixture("remote-fetch-throws-project")
            val services = StandaloneProjectServices(
                projectDir,
                RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
                StandaloneDaemonActivity(),
                StandaloneProjectResources(),
            )
            try {
                val sentinel = services.pathManager.compileRootDir.resolve("incremental/keep.txt").apply {
                    parentFile.mkdirs()
                    writeText("keep")
                }
                services.deployTargetManager.setApks(listOf(ApkInfo(apkFile, "com.example.app")))
                val remoteOptions = CliRunConfigurationGenerator.generateForModule(app).copy(
                    isRemoteCompile = true,
                    remoteSshUser = "tester",
                    remoteSshIp = "127.0.0.1",
                    remoteSshPort = 1,
                    syncMode = SyncMode.RSYNC_SIMPLE.modeName,
                ).toCompileOptions(services.pathManager)

                services.initAfterFullBuild(System.currentTimeMillis(), remoteOptions)

                assertNull(services.compilerHelper.juggCompiler)
                assertNull(
                    CompileContextDb(
                        services.pathManager.juggRootDir,
                        services.pathManager.compileContextDbDir,
                        logger,
                    ).getCompileBuildPathInfoFromDb()
                )
                assertTrue(sentinel.isFile, "Previous compile root should be preserved when remote classpath fetch throws")
            } finally {
                services.close()
            }
        }
    }

    @Test
    fun `standalone project services merge project switch flag and reset hasRun on build finish`() {
        val projectDir = temporaryFolder.newFolder("status-project")
        val services = StandaloneProjectServices(
            projectDir.canonicalFile,
            RuntimeInfo("standalone", "4.0", "java-17", "build-1"),
            StandaloneDaemonActivity(),
            StandaloneProjectResources(),
        )
        try {
            val options = CliRunConfigurationGenerator.generateForModuleIdentity("app", "app", "debug", "app.apk")
                .toCompileOptions(services.pathManager)
            val handler = StandaloneCompileUiHandler(
                options, isSkipDeploy = false, isAlwaysRestartApp = false, isRpcMode = true,
                targetDeviceSerial = null, isForceGradleCompile = false, logger = services.logger,
            )

            services.runningTaskStatusManager.setHasRun("device-1")
            assertFalse(services.runningTaskStatusManager.isFirstTimeRun("device-1"))

            services.onBuildStarted(isProjectSwitched = true)
            assertTrue(services.runningTaskStatusManager.isProjectSwitchedThisRun)

            // Subsequent false signal (for example when runtime owner change already marked switch) must not clear it.
            services.onBuildStarted(isProjectSwitched = false)
            assertTrue(services.runningTaskStatusManager.isProjectSwitchedThisRun)

            services.onBuildFinished(
                com.sickworm.intellij.jugg.compiler.ui.RunResult(
                    isGradleCompile = true,
                    isCompileSuccess = true,
                    isDeploySuccess = false,
                    isCancel = false,
                    isNeedResetHasRun = true,
                ),
                handler,
            )

            assertFalse(services.runningTaskStatusManager.isProjectSwitchedThisRun)
            assertTrue(services.runningTaskStatusManager.isFirstTimeRun("device-1"))
        } finally {
            services.close()
        }
    }

    private fun createFullBuildProjectFixture(name: String): Triple<File, ModuleInfo, File> {
        val projectDir = temporaryFolder.newFolder(name).canonicalFile
        val sdkDir = temporaryFolder.newFolder("$name-sdk").canonicalFile
        projectDir.resolve("local.properties").writeText("sdk.dir=${sdkDir.absolutePath.replace("\\", "\\\\")}\n")
        val pathManager = JuggPathManager(projectDir)
        val moduleDir = projectDir.resolve("app").apply { mkdirs() }
        val app = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, "debug", buildDirRelativePath = ""),
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, Logger.getInstance("StandaloneRuntimeTest"))
            .save(JuggProjectInfo(linkedMapOf("app" to app), agpR8Classpath = null))
        val apkFile = projectDir.resolve("app/build/outputs/apk/debug/app-debug.apk").apply {
            parentFile.mkdirs()
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(byteArrayOf(0))
                zip.closeEntry()
            }
        }
        return Triple(projectDir, app, apkFile)
    }

    private fun initGitRepositoryForCacheCopy(name: String): File {
        val repository = temporaryFolder.newFolder(name)
        runGitCommand(repository, "init")
        runGitCommand(repository, "config", "user.email", "test@jugg.dev")
        runGitCommand(repository, "config", "user.name", "Jugg Test")
        File(repository, "README.md").writeText("cache copy test\n")
        runGitCommand(repository, "add", ".")
        runGitCommand(repository, "commit", "-m", "initial")
        return repository
    }

    private fun addGitWorktreeForCacheCopy(mainRepo: File, name: String, branch: String): File {
        val worktree = File(temporaryFolder.root, name)
        runGitCommand(mainRepo, "worktree", "add", "-b", branch, worktree.absolutePath)
        return worktree
    }

    private fun runGitCommand(workingDir: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(workingDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")} failed: $output")
    }

    private fun onProjectCloseLog(action: () -> Unit): Logger {
        return object : DefaultLogger("StandaloneRuntimeTest") {
            override fun info(message: String?) {
                if (message.orEmpty().startsWith("Close Jugg standalone project")) {
                    action()
                }
            }
        }
    }

    private fun call(toolName: String, arguments: Map<String, Any?> = emptyMap()): McpToolCallResult {
        val response = registry!!.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 1,
                params = mapOf("name" to toolName, "arguments" to arguments),
            )
        )
        assertFalse(response.result == null)
        return response.result as McpToolCallResult
    }

    private fun waitUntilBlocked(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (thread.state !in blockedThreadStates && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(thread.state in blockedThreadStates)
    }

    private fun holdProjectLock(
        projectDir: File,
        executor: java.util.concurrent.ExecutorService,
        lockHeld: CountDownLatch,
        releaseLock: CountDownLatch,
    ): Future<*> {
        val lockFile = JuggPathManager(projectDir).runtimeLockFile
        lockFile.parentFile.mkdirs()
        return executor.submit {
            RandomAccessFile(lockFile, "rw").channel.use { channel ->
                channel.lock().use {
                    lockHeld.countDown()
                    releaseLock.await()
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun McpToolCallResult.data(): Map<String, Any?> {
        return structuredContent["data"] as Map<String, Any?>
    }

    private companion object {
        val blockedThreadStates = setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
    }
}
