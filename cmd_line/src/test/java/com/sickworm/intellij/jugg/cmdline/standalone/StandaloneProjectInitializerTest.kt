package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.cmdline.SettingsFileRule
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpc
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest
import com.sickworm.intellij.jugg.ai.mcp.McpToolCallResult
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.Variant
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.server.protocols.RunConfigurationTemplate
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneProjectInitializerTest {
    @get:Rule
    val settingsFileRule = SettingsFileRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val logger = Logger.getInstance("StandaloneProjectInitializerTest")

    @Test
    fun `initialize fetches flavored project info with help dry-run instead of assembleDebug`() {
        val projectDir = temporaryFolder.newFolder("flavored-project")
        val pathManager = JuggPathManager(projectDir)
        val fixtureJson = writeFlavoredProjectInfoFixture(projectDir, variant = "freeDebug")
        val argsFile = projectDir.resolve("invoked-args.txt")
        installFlavoredWrapperStubs(projectDir, fixtureJson, pathManager.gradleProjectInfoFile, argsFile)

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess, "Expected initialization to succeed on flavored project, got: ${result.message}")
        val args = argsFile.readLines()
        assertFalse("assembleDebug" in args, "Must not invoke hardcoded assembleDebug, got args: $args")
        assertTrue("help" in args, "Expected flavor-agnostic help task, got args: $args")
        assertTrue("--dry-run" in args, "Expected --dry-run, got args: $args")
        assertTrue("--no-daemon" in args, "Expected --no-daemon, got args: $args")
        assertTrue("--no-configure-on-demand" in args, "Expected --no-configure-on-demand, got args: $args")
        val initScriptIndex = args.indexOf("-I")
        assertTrue(initScriptIndex >= 0 && initScriptIndex + 1 < args.size, "Expected -I init script, got args: $args")
        assertEquals(
            pathManager.initGradleFilePath.path.replace('\\', '/'),
            args[initScriptIndex + 1].replace('\\', '/'),
        )

        val configuration = CliRunConfigurationStore(pathManager).loadCurrent()
        assertEquals("app", configuration?.moduleName)
        assertEquals("freeDebug", configuration?.variant)
        assertEquals("./gradlew :app:assembleFreeDebug", configuration?.compileCommand)
        assertEquals("app/build/outputs/apk/free/debug/*.apk", configuration?.outputApkName)
    }

    @Test
    fun `initialize inherits global defaultCompileSettings remote template`() {
        val projectDir = temporaryFolder.newFolder("default-remote-init")
        val pathManager = JuggPathManager(projectDir)
        JuggSettings.defaultCompileSettings = RunConfigurationTemplate.default.copy(
            isRemoteCompile = true,
            syncMode = SyncMode.RSYNC_SIMPLE.modeName,
            remoteSshIp = "10.10.10.10",
            remoteSshPort = 2222,
            remoteSshUser = "builder",
            remoteSshPassword = "secret",
        )
        val fixtureJson = writeFlavoredProjectInfoFixture(projectDir, variant = "debug")
        pathManager.gradleProjectInfoFile.parentFile.mkdirs()
        fixtureJson.copyTo(pathManager.gradleProjectInfoFile, overwrite = true)

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess)
        val configuration = CliRunConfigurationStore(pathManager).loadCurrent()!!
        assertTrue(configuration.isRemoteCompile)
        assertEquals("10.10.10.10", configuration.remoteSshIp)
        assertEquals(2222, configuration.remoteSshPort)
        assertEquals("builder", configuration.remoteSshUser)
        assertEquals("secret", configuration.remoteSshPassword)
    }

    @Test
    fun `standalone run-config MCP updates executionType and supports create select delete`() {
        val projectDir = temporaryFolder.newFolder("standalone-run-config-mcp").canonicalFile
        val pathManager = JuggPathManager(projectDir)
        val fixtureJson = writeFlavoredProjectInfoFixture(projectDir, variant = "debug")
        pathManager.gradleProjectInfoFile.parentFile.mkdirs()
        fixtureJson.copyTo(pathManager.gradleProjectInfoFile, overwrite = true)

        val registry = StandaloneProjectRegistry(RuntimeInfo("standalone", "test", "java-11", "test"))
        try {
            val listResp = callMcp(registry, "run-config", mapOf("projectDir" to projectDir.path, "action" to "list"))
            assertEquals("OK", listResp["status"])
            @Suppress("UNCHECKED_CAST")
            val listData = listResp["data"] as Map<String, Any?>
            val initialId = listData["currentId"] as String

            val setResp = callMcp(
                registry,
                "run-config",
                mapOf(
                    "projectDir" to projectDir.path,
                    "action" to "set",
                    "config" to mapOf(
                        "isRemoteCompile" to true,
                        "remoteSshIp" to "10.2.3.4",
                        "remoteSshPort" to 22,
                        "remoteSshUser" to "dev",
                        "remoteSshPassword" to "pw123",
                    ),
                ),
            )
            assertEquals("OK", setResp["status"])
            @Suppress("UNCHECKED_CAST")
            val setConfig = (setResp["data"] as Map<String, Any?>)["config"] as Map<String, Any?>
            assertEquals("<redacted>", setConfig["remoteSshPassword"])

            val statusResp = callMcp(registry, "status", mapOf("projectDir" to projectDir.path))
            assertEquals("OK", statusResp["status"])
            @Suppress("UNCHECKED_CAST")
            val statusData = statusResp["data"] as Map<String, Any?>
            assertEquals("remote", statusData["executionType"])

            val createResp = callMcp(
                registry,
                "run-config",
                mapOf(
                    "projectDir" to projectDir.path,
                    "action" to "create",
                    "name" to "app local",
                    "from" to initialId,
                    "select" to true,
                    "config" to mapOf("isRemoteCompile" to false),
                ),
            )
            assertEquals("OK", createResp["status"])
            val statusAfterSelect = callMcp(registry, "status", mapOf("projectDir" to projectDir.path))
            @Suppress("UNCHECKED_CAST")
            assertEquals("local", (statusAfterSelect["data"] as Map<String, Any?>)["executionType"])

            val deleteResp = callMcp(
                registry,
                "run-config",
                mapOf("projectDir" to projectDir.path, "action" to "delete", "target" to "app local"),
            )
            assertEquals("OK", deleteResp["status"])
            @Suppress("UNCHECKED_CAST")
            assertEquals(initialId, (deleteResp["data"] as Map<String, Any?>)["newCurrentId"])
        } finally {
            registry.close()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun callMcp(
        registry: StandaloneProjectRegistry,
        toolName: String,
        arguments: Map<String, Any?>,
    ): Map<String, Any?> {
        val response = registry.invokeMcp(
            McpJsonRpcRequest(
                method = McpJsonRpc.Method.ToolsCall,
                id = 1,
                params = mapOf("name" to toolName, "arguments" to arguments),
            ),
        )
        return (response.result as McpToolCallResult).structuredContent
    }

    @Test
    fun `initialize repairs CRLF and non-executable gradlew when wrapper properties exist`() {
        assumeTrue(!isWindowsHost())
        val projectDir = temporaryFolder.newFolder("crlf-wrapper-project")
        val pathManager = JuggPathManager(projectDir)
        val fixtureJson = writeFlavoredProjectInfoFixture(projectDir, variant = "freeDebug")
        val argsFile = projectDir.resolve("invoked-args.txt")
        writeWrapperProperties(projectDir)
        projectDir.resolve("gradle/wrapper/gradle-wrapper.jar").writeBytes(byteArrayOf(1, 2, 3))
        installFlavoredWrapperStubs(
            projectDir,
            fixtureJson,
            pathManager.gradleProjectInfoFile,
            argsFile,
            useCrlfForUnixWrapper = true,
            unixExecutable = false,
        )
        val gradlew = projectDir.resolve("gradlew")
        assertFalse(gradlew.canExecute())
        assertTrue(gradlew.readBytes().contains('\r'.code.toByte()))

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess, "Expected initialization to succeed after repairing gradlew, got: ${result.message}")
        assertTrue(gradlew.canExecute(), "Expected gradlew to be marked executable")
        assertFalse(gradlew.readBytes().contains('\r'.code.toByte()), "Expected CRLF line endings in gradlew to be normalized to LF")
        assertEquals("./gradlew :app:assembleFreeDebug", CliRunConfigurationStore(pathManager).loadCurrent()?.compileCommand)
    }

    @Test
    fun `initialize fills missing wrapper launch files when wrapper properties exist`() {
        val projectDir = temporaryFolder.newFolder("missing-wrapper-project")
        val gradleUserHome = temporaryFolder.newFolder("gradle-user-home")
        val missingDist = temporaryFolder.root.resolve("nonexistent-gradle-dist.zip")
        val pathManager = JuggPathManager(projectDir)
        writeWrapperProperties(projectDir, distributionUrl = missingDist.toURI().toString().replace(":", "\\:"))
        assertFalse(projectDir.resolve("gradlew").exists())
        assertFalse(projectDir.resolve("gradlew.bat").exists())
        assertFalse(projectDir.resolve("gradle/wrapper/gradle-wrapper.jar").exists())

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir, System.getenv() + ("GRADLE_USER_HOME" to gradleUserHome.absolutePath)),
            logger,
        ).initialize()

        assertFalse(result.isSuccess)
        assertTrue(projectDir.resolve("gradlew").isFile, "Expected missing gradlew to be repaired")
        if (!isWindowsHost()) {
            assertTrue(projectDir.resolve("gradlew").canExecute(), "Expected repaired gradlew to be executable")
        }
        assertTrue(projectDir.resolve("gradlew.bat").isFile, "Expected missing gradlew.bat to be repaired")
        assertTrue(
            projectDir.resolve("gradle/wrapper/gradle-wrapper.jar").isFile,
            "Expected missing gradle-wrapper.jar to be repaired",
        )
    }

    @Test
    fun `initialize migrates run configurations from main worktree without invoking gradle dry-run`() {
        val mainRepo = initGitRepo("standalone-wt-main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val androidTestConfig = com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "app androidTest",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = com.sickworm.intellij.jugg.compiler.BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
            isRemoteCompile = false,
        )
        mainStore.save(androidTestConfig)
        mainStore.select(androidTestConfig.id)

        JuggSettings.defaultCompileSettings = RunConfigurationTemplate.default.copy(
            isRemoteCompile = true,
            remoteSshIp = "10.9.9.9",
        )

        val worktreeDir = addWorktree(mainRepo, "standalone-wt-feature", "feat/standalone-migrate")
        // Intentionally provide no gradlew or gradle_project_infos.json; migration must succeed without Gradle.
        val pathManager = JuggPathManager(worktreeDir)
        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(worktreeDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess, "Expected worktree migration to succeed without Gradle, got: ${result.message}")
        assertTrue(result.migrationSummary.orEmpty().contains("Android test enabled"))
        val current = CliRunConfigurationStore(pathManager).loadCurrent()!!
        assertEquals(androidTestConfig.id, current.id)
        assertEquals(com.sickworm.intellij.jugg.compiler.BuildTarget.ANDROID_TEST, current.buildTarget)
        assertFalse(current.isRemoteCompile)
    }

    @Test
    fun `initialize repairs missing current pointer without migrating from sibling worktree`() {
        val mainRepo = initGitRepo("standalone-repair-main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val mainConfig = com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "main test",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = com.sickworm.intellij.jugg.compiler.BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        mainStore.save(mainConfig)
        mainStore.select(mainConfig.id)

        val worktreeDir = addWorktree(mainRepo, "standalone-repair-wt", "feat/repair")
        val wtPath = JuggPathManager(worktreeDir)
        val wtStore = CliRunConfigurationStore(wtPath)
        val localConfig = com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "local only",
            generatedBy = "cli",
            generatedAt = 200L,
            moduleName = "app",
            variant = "debug",
            buildTarget = com.sickworm.intellij.jugg.compiler.BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        wtStore.save(localConfig)
        // Pointer file intentionally missing.

        val result = StandaloneProjectInitializer(
            wtPath,
            StandaloneCompileEnvironmentSource(worktreeDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess)
        assertEquals(localConfig.id, wtStore.loadCurrent()?.id)
        assertEquals(1, wtStore.loadAll().size)
        assertEquals(com.sickworm.intellij.jugg.compiler.BuildTarget.APP, wtStore.loadCurrent()?.buildTarget)
    }

    @Test
    fun `unbuilt auto-default upgrades from sibling when available, unless marked user-owned`() {
        val mainRepo = initGitRepo("standalone-upgrade-main")
        val wtDir = addWorktree(mainRepo, "standalone-upgrade-wt", "feat/upgrade-auto")
        val wtPath = JuggPathManager(wtDir)
        val wtStore = CliRunConfigurationStore(wtPath)

        // Seed gradle_project_infos.json in wtDir while mainRepo has no run config yet -> creates auto-default.
        val fixture = writeFlavoredProjectInfoFixture(wtDir, "freeDebug")
        wtPath.gradleProjectInfoFile.parentFile.mkdirs()
        fixture.copyTo(wtPath.gradleProjectInfoFile, overwrite = true)
        val initial = StandaloneProjectInitializer(
            wtPath,
            StandaloneCompileEnvironmentSource(wtDir),
            logger,
        ).initialize()
        assertTrue(initial.isSuccess)
        val autoDefault = wtStore.loadCurrent()!!
        assertEquals("gradle-project-info", autoDefault.generatedBy)
        assertTrue(
            com.sickworm.intellij.jugg.project.runtime.WorktreeRunConfigurationMigrator(wtPath, wtStore, logger)
                .readInitState()?.autoDefaultOnly == true,
        )

        // Now mainRepo acquires a configured ANDROID_TEST run config -> next initialize upgrades the unbuilt auto-default.
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val mainConfig = com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "main androidTest",
            generatedBy = "idea",
            generatedAt = 200L,
            moduleName = "app",
            variant = "freeDebug",
            buildTarget = com.sickworm.intellij.jugg.compiler.BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleFreeDebug",
            outputApkName = "app/build/outputs/apk/free/debug/*.apk",
        )
        mainStore.save(mainConfig)
        mainStore.select(mainConfig.id)

        val upgraded = StandaloneProjectInitializer(
            wtPath,
            StandaloneCompileEnvironmentSource(wtDir),
            logger,
        ).initialize()
        assertTrue(upgraded.isSuccess)
        assertEquals(mainConfig.id, wtStore.loadCurrent()?.id)
        assertEquals(com.sickworm.intellij.jugg.compiler.BuildTarget.ANDROID_TEST, wtStore.loadCurrent()?.buildTarget)
    }

    private fun initGitRepo(name: String): File {
        val dir = temporaryFolder.newFolder(name)
        runGit(dir, "init")
        runGit(dir, "config", "user.email", "test@example.com")
        runGit(dir, "config", "user.name", "Test")
        File(dir, "README.md").writeText("init\n")
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-m", "initial")
        return dir
    }

    private fun addWorktree(mainRepo: File, dirName: String, branchName: String): File {
        val wtDir = File(temporaryFolder.root, dirName)
        runGit(mainRepo, "worktree", "add", "-b", branchName, wtDir.absolutePath)
        return wtDir
    }

    private fun runGit(workingDir: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(workingDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")} failed: $output")
    }

    private fun writeFlavoredProjectInfoFixture(projectDir: File, variant: String): File {
        val moduleDir = projectDir.resolve("app")
        val app = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = variant,
            variants = listOf(
                Variant(name = "freeDebug", signingConfigName = "debug"),
                Variant(name = "freeRelease", signingConfigName = null),
                Variant(name = "paidDebug", signingConfigName = "debug"),
                Variant(name = "paidRelease", signingConfigName = null),
            ),
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, variant, buildDirRelativePath = "app/build"),
        )
        val fixture = temporaryFolder.newFile("fixture-${projectDir.name}-project-info.json")
        ProjectInfoSerializer(fixture, logger)
            .save(JuggProjectInfo(linkedMapOf("app" to app), agpR8Classpath = null))
        return fixture
    }

    private fun writeWrapperProperties(
        projectDir: File,
        distributionUrl: String = "https\\://services.gradle.org/distributions/gradle-8.5-bin.zip",
    ) {
        val wrapperDir = projectDir.resolve("gradle/wrapper")
        wrapperDir.mkdirs()
        wrapperDir.resolve("gradle-wrapper.properties").writeText(
            """
            distributionBase=GRADLE_USER_HOME
            distributionPath=wrapper/dists
            distributionUrl=$distributionUrl
            zipStoreBase=GRADLE_USER_HOME
            zipStorePath=wrapper/dists
            """.trimIndent() + "\n",
        )
    }

    private fun installFlavoredWrapperStubs(
        projectDir: File,
        fixtureJson: File,
        targetJson: File,
        argsFile: File,
        useCrlfForUnixWrapper: Boolean = false,
        unixExecutable: Boolean = true,
    ) {
        val lineEnding = if (useCrlfForUnixWrapper) "\r\n" else "\n"
        val unixScript = listOf(
            "#!/bin/sh",
            "printf '%s\\n' \"\$@\" > '${argsFile.absolutePath}'",
            "for arg in \"\$@\"; do",
            "  if [ \"\$arg\" = \"assembleDebug\" ]; then",
            "    echo \"Task 'assembleDebug' not found in root project.\" >&2",
            "    exit 1",
            "  fi",
            "done",
            "mkdir -p '${targetJson.parentFile.absolutePath}'",
            "cp '${fixtureJson.absolutePath}' '${targetJson.absolutePath}'",
            "exit 0",
        ).joinToString(lineEnding) + lineEnding
        projectDir.resolve("gradlew").apply {
            writeBytes(unixScript.toByteArray(Charsets.UTF_8))
            assertTrue(setExecutable(unixExecutable))
        }

        val batScript = listOf(
            "@echo off",
            "setlocal enabledelayedexpansion",
            "break > \"${argsFile.absolutePath}\"",
            ":loop",
            "if \"%~1\"==\"\" goto done",
            "echo %~1>>\"${argsFile.absolutePath}\"",
            "if \"%~1\"==\"assembleDebug\" (",
            "  echo Task 'assembleDebug' not found in root project. 1>&2",
            "  exit /b 1",
            ")",
            "shift",
            "goto loop",
            ":done",
            "if not exist \"${targetJson.parentFile.absolutePath}\" mkdir \"${targetJson.parentFile.absolutePath}\"",
            "copy /Y \"${fixtureJson.absolutePath}\" \"${targetJson.absolutePath}\" >NUL",
            "exit /b 0",
        ).joinToString("\r\n") + "\r\n"
        projectDir.resolve("gradlew.bat").writeText(batScript)
    }

    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
}
